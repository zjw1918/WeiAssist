package main

import (
	"bufio"
	"crypto/rand"
	"crypto/subtle"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/creack/pty"
)

// server owns the list of panes; it is the only one that changes it. tmux owns the terminals, so when the server is
// replaced (an update), the panes go on and the next server finds them.
type server struct {
	mu      sync.Mutex
	token   string
	port    int
	panes   []*Pane
	viewers map[*viewer]bool
	subs    map[chan struct{}]bool
	quit    chan struct{}
	once    sync.Once
}

type saved struct {
	Token string  `json:"token"`
	Port  int     `json:"port"`
	Panes []*Pane `json:"panes"`
}

func statePath() string { return filepath.Join(home(), "state.json") }

func randomHex(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func serve() error {
	if err := os.MkdirAll(home(), 0o700); err != nil {
		return err
	}
	_ = os.Chmod(home(), 0o700) // the token is in there
	lock, err := os.OpenFile(filepath.Join(home(), "serve.lock"), os.O_CREATE|os.O_RDWR, 0o600)
	if err != nil {
		return err
	}
	defer lock.Close()
	if syscall.Flock(int(lock.Fd()), syscall.LOCK_EX|syscall.LOCK_NB) != nil {
		return errors.New("already running")
	}
	s := &server{viewers: map[*viewer]bool{}, subs: map[chan struct{}]bool{}, quit: make(chan struct{})}
	var old saved
	if b, err := os.ReadFile(statePath()); err == nil {
		if err := json.Unmarshal(b, &old); err != nil {
			// Not overwritten: it says which panes there were.
			log.Printf("state.json can't be read (%v); kept as state.json.bad", err)
			_ = os.Rename(statePath(), statePath()+".bad")
		}
	}
	s.token, s.panes = old.Token, old.Panes
	if s.token == "" {
		s.token = randomHex(24)
	}
	// The same port as before when it is free: a client that reconnects finds the new server.
	tcp, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", old.Port))
	if err != nil {
		if tcp, err = net.Listen("tcp", "127.0.0.1:0"); err != nil {
			return err
		}
	}
	defer tcp.Close()
	s.port = tcp.Addr().(*net.TCPAddr).Port
	_ = os.Remove(socketPath()) // ours: the lock says no other server runs
	unix, err := net.Listen("unix", socketPath())
	if err != nil {
		return err
	}
	defer unix.Close()
	_ = os.Chmod(socketPath(), 0o600)
	s.mu.Lock()
	s.reconcile()
	s.changed()
	s.mu.Unlock()
	go s.accept(tcp, true)
	go s.accept(unix, false)
	log.Printf("wei %s serves port %d, %d panes", version, s.port, len(s.panes))
	<-s.quit
	return nil
}

func (s *server) accept(l net.Listener, needToken bool) {
	for {
		c, err := l.Accept()
		if err != nil {
			select {
			case <-s.quit:
				return
			case <-time.After(100 * time.Millisecond):
				continue
			}
		}
		go func() {
			defer c.Close()
			s.handle(c, needToken)
		}()
	}
}

func (s *server) handle(c net.Conn, needToken bool) {
	_ = c.SetReadDeadline(time.Now().Add(10 * time.Second))
	r := bufio.NewReaderSize(c, 64<<10)
	line, err := r.ReadSlice('\n')
	if err != nil {
		return
	}
	var q Request
	if json.Unmarshal(line, &q) != nil {
		_ = send(c, Answer{Error: "not a request"})
		return
	}
	if needToken && subtle.ConstantTimeCompare([]byte(q.Token), []byte(s.token)) != 1 {
		_ = send(c, Answer{Error: "wrong token"})
		return
	}
	_ = c.SetReadDeadline(time.Time{})
	switch q.Op {
	case "hello":
		_ = send(c, Answer{Revision: apiRevision, Version: version, Port: s.port, Token: s.token})
	case "ls":
		s.mu.Lock()
		a := s.snapshot()
		s.mu.Unlock()
		_ = send(c, a)
	case "events":
		s.events(c)
	case "new":
		id, err := s.open(q)
		s.reply(c, Answer{Pane: id}, err)
	case "rename":
		s.reply(c, Answer{Pane: q.Pane}, s.rename(q.Pane, q.Name))
	case "close":
		s.reply(c, Answer{Pane: q.Pane}, s.close(q.Pane))
	case "attach":
		s.attach(c, r, q)
	case "report":
		s.report(r, q)
	case "settle":
		s.mu.Lock()
		s.reconcile()
		s.mu.Unlock()
		_ = send(c, Answer{})
	case "stop":
		s.stop()
		_ = send(c, Answer{})
		s.once.Do(func() { close(s.quit) })
	case "quit":
		_ = send(c, Answer{})
		s.once.Do(func() { close(s.quit) })
	default:
		_ = send(c, Answer{Error: "unknown request: " + plain(q.Op), Revision: apiRevision})
	}
}

func (s *server) reply(c net.Conn, a Answer, err error) {
	if err != nil {
		a = Answer{Error: err.Error()}
	}
	_ = send(c, a)
}

// Below, "locked" functions are called with s.mu held.

func (s *server) find(id string) *Pane { // locked
	for _, p := range s.panes {
		if p.ID == id {
			return p
		}
	}
	return nil
}

func (s *server) snapshot() Answer { // locked
	a := Answer{Revision: apiRevision, Panes: []Pane{}}
	for _, p := range s.panes {
		a.Panes = append(a.Panes, *p)
	}
	return a
}

// changed saves the list and tells whoever follows it.
func (s *server) changed() { // locked
	b, _ := json.MarshalIndent(saved{s.token, s.port, s.panes}, "", "\t")
	tmp := statePath() + ".new"
	if err := os.WriteFile(tmp, b, 0o600); err != nil {
		log.Print(err)
	} else if err := os.Rename(tmp, statePath()); err != nil {
		log.Print(err)
	}
	s.tell()
}

func (s *server) tell() { // locked
	for ch := range s.subs {
		select {
		case ch <- struct{}{}:
		default:
		}
	}
}

// syncLock lets the app's rule decide whether the phone may sleep: it wrote this script (see Workspaces.kt).
func syncLock() {
	if f := filepath.Join(home(), "sync-lock"); fileExists(f) {
		if out, err := exec.Command("bash", f).CombinedOutput(); err != nil {
			log.Printf("sync-lock: %v %s", err, out)
		}
	}
}

func fileExists(p string) bool { _, err := os.Stat(p); return err == nil }

// reconcile compares the list with what tmux has: a pane whose program ended well is over; one that failed stays, with
// what it printed, until the user closes it.
func (s *server) reconcile() { // locked
	have, ok := tmuxWindows()
	if !ok {
		return
	}
	before := len(s.panes)
	changed := false
	for _, p := range slices.Clone(s.panes) {
		w, there := have[p.ID]
		switch {
		case !there || w.dead && w.code == 0:
			s.drop(p)
			changed = true
		case w.dead && !p.Exited:
			p.Exited, p.Code, p.Status, p.Since, p.Seen = true, w.code, Status{}, time.Now().Unix(), s.watched(p.ID)
			changed = true
		}
	}
	if changed {
		s.changed()
	}
	if before > 0 && len(s.panes) == 0 {
		go syncLock()
	}
}

// drop ends a pane: first its viewers, since tmux would show them another window when theirs goes.
func (s *server) drop(p *Pane) { // locked
	for v := range s.viewers {
		if v.pane == p.ID {
			v.end()
		}
	}
	tmuxClose(p.ID)
	s.panes = slices.DeleteFunc(s.panes, func(o *Pane) bool { return o == p })
}

func (s *server) watched(id string) bool { // locked
	for v := range s.viewers {
		if v.pane == id {
			return true
		}
	}
	return false
}

func (s *server) open(q Request) (string, error) {
	args := q.Cmd
	if len(args) == 0 {
		var err error
		if args, err = profile(q.Type); err != nil {
			return "", err
		}
	}
	if q.Type == "" {
		q.Type = "command"
	}
	h := os.Getenv("HOME")
	dir := q.Dir
	switch {
	case dir == "" || dir == "~":
		dir = h
	case strings.HasPrefix(dir, "~/"):
		dir = filepath.Join(h, dir[2:])
	case !filepath.IsAbs(dir):
		return "", errors.New("the folder must begin with / or ~/")
	}
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return "", err
	}
	self, err := os.Executable()
	if err != nil {
		return "", err
	}
	cols, rows := q.Cols, q.Rows
	if cols < 2 || rows < 2 || cols > 1000 || rows > 1000 {
		cols, rows = 80, 24
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	p := &Pane{ID: "p" + randomHex(4), Type: q.Type, Dir: dir, Cmd: q.Cmd, Created: time.Now().Unix(), Since: time.Now().Unix(), Seen: true}
	p.Name = s.freeName(q.Name, q.Type)
	if err := tmuxOpen(p.ID, dir, cols, rows, append([]string{self, "run", p.ID, "--"}, args...)); err != nil {
		return "", err
	}
	s.panes = append(s.panes, p)
	s.changed()
	if len(s.panes) == 1 {
		go syncLock()
	}
	return p.ID, nil
}

func (s *server) freeName(name, kind string) string { // locked
	if name = plain(name); name == "" {
		name = kind
	}
	taken := func(n string) bool {
		return slices.ContainsFunc(s.panes, func(p *Pane) bool { return p.Name == n })
	}
	n := name
	for i := 2; taken(n); i++ {
		n = fmt.Sprintf("%s-%d", name, i)
	}
	return n
}

var errNoPane = errors.New("there is no such pane")

func (s *server) rename(id, name string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	p := s.find(id)
	if p == nil {
		return errNoPane
	}
	if name = plain(name); name == "" {
		return errors.New("a pane needs a name")
	}
	if name != p.Name {
		p.Name = s.freeName(name, p.Type)
		s.changed()
	}
	return nil
}

func (s *server) close(id string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	p := s.find(id)
	if p == nil {
		return errNoPane
	}
	s.drop(p)
	s.changed()
	if len(s.panes) == 0 {
		go syncLock()
	}
	return nil
}

func (s *server) stop() {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, p := range slices.Clone(s.panes) {
		s.drop(p)
	}
	_, _ = tmux("kill-server")
	s.changed()
	syncLock()
}

// events sends the whole list, now and after every change.
func (s *server) events(c net.Conn) {
	ch := make(chan struct{}, 1)
	s.mu.Lock()
	s.subs[ch] = true
	s.mu.Unlock()
	defer func() { s.mu.Lock(); delete(s.subs, ch); s.mu.Unlock() }()
	gone := make(chan struct{})
	go func() { _, _ = io.Copy(io.Discard, c); close(gone) }()
	for {
		s.mu.Lock()
		a := s.snapshot()
		s.mu.Unlock()
		if send(c, a) != nil {
			return
		}
		select {
		case <-ch:
		case <-gone:
			return
		case <-s.quit:
			return
		}
	}
}

// report takes a pane's status for as long as its `wei run` lives.
func (s *server) report(r *bufio.Reader, q Request) {
	for {
		if q.Status != nil {
			s.mu.Lock()
			// A dead pane says nothing: this can only be a late word from before.
			if p := s.find(q.Pane); p != nil && !p.Exited && p.Status != *q.Status {
				if p.State != q.Status.State {
					p.Since, p.Seen = time.Now().Unix(), s.watched(p.ID)
				}
				p.Status = *q.Status
				s.tell()
			}
			s.mu.Unlock()
		}
		line, err := r.ReadSlice('\n')
		if err != nil {
			break
		}
		next := Request{}
		if json.Unmarshal(line, &next) != nil {
			break
		}
		q.Status = next.Status
	}
	// It ended. tmux tells it too (the hook in tmuxOpen), unless the window was killed from outside.
	select {
	case <-s.quit:
	case <-time.After(time.Second):
		s.mu.Lock()
		s.reconcile()
		s.mu.Unlock()
	}
}

// viewer is one client looking at one pane, through a tmux client of its own.
type viewer struct {
	pane string
	mu   sync.Mutex
	c    net.Conn
}

func (v *viewer) write(kind byte, d []byte) error {
	v.mu.Lock()
	defer v.mu.Unlock()
	return writeFrame(v.c, kind, d)
}

func (v *viewer) end() {
	_ = v.c.SetWriteDeadline(time.Now().Add(time.Second)) // also frees a write that a sleeping client holds up
	_ = v.write(frameEnd, nil)
	_ = v.c.Close()
}

func (s *server) attach(c net.Conn, r *bufio.Reader, q Request) {
	v := &viewer{pane: q.Pane, c: c}
	s.mu.Lock()
	p := s.find(q.Pane)
	if p == nil {
		s.mu.Unlock()
		_ = send(c, Answer{Error: errNoPane.Error()})
		return
	}
	if send(c, Answer{Pane: p.ID, Revision: apiRevision}) != nil {
		s.mu.Unlock()
		return
	}
	s.viewers[v] = true
	if !p.Seen {
		p.Seen = true
		s.tell()
	}
	s.mu.Unlock()
	defer func() { s.mu.Lock(); delete(s.viewers, v); s.mu.Unlock() }()

	size := &pty.Winsize{Cols: 80, Rows: 24}
	if q.Cols > 1 && q.Rows > 1 && q.Cols <= 1000 && q.Rows <= 1000 {
		size.Cols, size.Rows = uint16(q.Cols), uint16(q.Rows)
	}
	cmd := tmuxView("view-"+randomHex(4), q.Pane)
	f, err := pty.StartWithSize(cmd, size)
	if err != nil {
		_ = v.write(frameData, []byte(err.Error()+"\r\n"))
		return
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		buf := make([]byte, 32<<10)
		for {
			n, err := f.Read(buf)
			if n > 0 && v.write(frameData, buf[:n]) != nil {
				return
			}
			if err != nil {
				_ = c.Close()
				return
			}
		}
	}()
	for {
		kind, d, err := readFrame(r)
		if err != nil {
			break
		}
		switch {
		case kind == frameData:
			_, _ = f.Write(d) // if tmux is gone, the loop above closes c
		case kind == frameResize && len(d) == 4:
			cols, rows := binary.BigEndian.Uint16(d), binary.BigEndian.Uint16(d[2:])
			if cols > 1 && rows > 1 && cols <= 1000 && rows <= 1000 {
				_ = pty.Setsize(f, &pty.Winsize{Cols: cols, Rows: rows})
			}
		}
	}
	_ = cmd.Process.Signal(syscall.SIGHUP) // the tmux client leaves; the pane goes on
	_ = cmd.Wait()
	_ = f.Close()
	<-done
}
