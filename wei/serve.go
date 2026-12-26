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

	workspaces  []*Workspace
	messages    []*Message
	lastMessage int
	phones      int               // apps connected that take what agents ask the phone
	phoneLink   *phoneLink        // the app's connection for the phone's tools (phone.go)
	phoneTools  json.RawMessage   // those tools, as the app last gave them
	runs        map[string]int    // the `wei run` connections of each pane
	between     map[[2]string]int // messages between two panes since the user last typed to one of them
}

type saved struct {
	Token      string       `json:"token"`
	Port       int          `json:"port"`
	Workspaces []*Workspace `json:"workspaces"`
	Panes      []*Pane      `json:"panes"`
	Messages   []*Message   `json:"messages"`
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
	s := &server{viewers: map[*viewer]bool{}, subs: map[chan struct{}]bool{}, between: map[[2]string]int{}, runs: map[string]int{}, quit: make(chan struct{})}
	var old saved
	if b, err := os.ReadFile(statePath()); err == nil {
		if err := json.Unmarshal(b, &old); err != nil {
			// Not overwritten: it says which panes there were.
			log.Printf("state.json can't be read (%v); kept as state.json.bad", err)
			_ = os.Rename(statePath(), statePath()+".bad")
		}
	}
	s.token, s.workspaces, s.panes, s.messages = old.Token, old.Workspaces, old.Panes, old.Messages
	for _, p := range s.panes {
		if p.Queued, p.Typing, p.Waking = 0, false, false; !p.Asleep {
			p.Status, p.Since = Status{}, 0
		}
		if s.workspace(p.Workspace) == nil {
			p.Workspace = s.workspaceFor(p.Dir).ID
		}
		if p.Tab == "" {
			p.Tab = "t" + randomHex(4)
		}
	}
	for _, m := range s.messages {
		s.lastMessage = max(s.lastMessage, m.ID)
		// Whoever waited for these is gone with the old server; an answer still finds its way as a message.
		if p := s.find(m.To); p != nil && m.Kind == "ask" && m.State == "delivered" {
			p.asked = m
		}
	}
	if err := writeFiles(); err != nil {
		return err
	}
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
	go s.sleeper()
	go emptyTrash()
	s.wakeForMessages()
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
		s.events(c, q.Phone)
	case "new":
		id, err := s.open(q)
		s.say(c, Answer{Pane: id}, err)
	case "rename":
		s.say(c, Answer{Pane: q.Pane}, s.rename(q.Pane, q.Name))
	case "close":
		s.say(c, Answer{Pane: q.Pane}, s.close(q))
	case "again":
		s.say(c, Answer{Pane: q.Pane}, s.again(q.Pane))
	case "sleep":
		s.say(c, Answer{Pane: q.Pane}, s.sleepNow(q))
	case "awake":
		s.say(c, Answer{Pane: q.Pane}, s.keepAwake(q.Pane, q.On))
	case "move":
		s.say(c, Answer{Pane: q.Pane}, s.move(q.Pane, q.Tab))
	case "workspace":
		id, err := s.setWorkspace(q)
		s.say(c, Answer{Workspace: id}, err)
	case "workspace-close":
		s.say(c, Answer{Workspace: q.Workspace}, s.closeWorkspace(q))
	case "ask", "send":
		s.ask(c, r, q)
	case "phone-serve":
		s.phoneServe(c, r, q)
	case "phone-tools":
		s.phoneToolList(c, r, q)
	case "phone-call":
		s.phoneDo(c, r, q)
	case "phone-take", "phone-answer":
		s.say(c, Answer{}, s.phoneDid(q))
	case "reply":
		s.say(c, Answer{}, s.withPane(q.From, q.From, func(p *Pane) error { return s.reply(p, q.Text) }))
	case "type":
		s.say(c, Answer{}, s.withPane(q.From, q.Pane, func(p *Pane) error {
			if p.agent() {
				return fmt.Errorf("%s is an agent: use wei ask or wei send", p.Name)
			}
			if err := tmuxPaste(p.ID, clean(q.Text)); err != nil {
				return err
			}
			_, err := tmux("send-keys", "-t", "=wei:="+p.ID, "Enter")
			return err
		}))
	case "read":
		text := ""
		err := s.withPane(q.From, q.Pane, func(p *Pane) (err error) {
			text, err = s.screen(p, min(max(q.Lines, 1), 2000))
			return
		})
		s.say(c, Answer{Text: text}, err)
	case "wait":
		s.wait(c, r, q)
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

func (s *server) say(c net.Conn, a Answer, err error) {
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
	for _, w := range s.workspaces {
		o := *w
		o.Keeps = s.keeps(w)
		a.Workspaces = append(a.Workspaces, o)
	}
	for _, p := range s.panes {
		p.Queued = 0
		for _, m := range s.messages {
			if m.To == p.ID && m.State == "queued" {
				p.Queued++
			}
		}
		p.Typing, p.Menu = p.draft > 0, p.inMenu()
		a.Panes = append(a.Panes, *p)
	}
	for _, m := range s.messages {
		a.Messages = append(a.Messages, m.short())
	}
	a.Agents, a.Phone = installed(), s.phones > 0
	return a
}

// changed saves the list and tells whoever follows it.
func (s *server) changed() { // locked
	b, _ := json.MarshalIndent(saved{s.token, s.port, s.workspaces, s.panes, s.messages}, "", "\t")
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

// reconcile compares the list with what tmux has. A pane whose program ended well is over; one that failed stays, with
// what it printed, until the user closes it; one that vanished with tmux (Android ended Termux) can be started again.
func (s *server) reconcile() { // locked
	have, ok := tmuxWindows()
	if !ok {
		return
	}
	changed := false
	for _, p := range slices.Clone(s.panes) {
		w, there := have[p.ID]
		switch {
		case p.Stopped || p.Asleep:
		case !there:
			s.orphaned(p)
			p.Stopped, p.Exited, p.Status, p.Since, p.Seen, p.draft = true, false, Status{}, time.Now().Unix(), true, 0
			changed = true
		case w.dead && w.code == 0:
			s.drop(p)
			changed = true
		case w.dead && !p.Exited:
			s.orphaned(p)
			p.Exited, p.Code, p.Status, p.Since, p.Seen, p.draft = true, w.code, Status{}, time.Now().Unix(), s.watched(p.ID), 0
			changed = true
		}
	}
	if changed {
		s.changed()
		s.lockIfIdle()
	}
}

// lockIfIdle lets the phone sleep again once no pane is left.
func (s *server) lockIfIdle() { // locked
	if !slices.ContainsFunc(s.panes, func(p *Pane) bool { return p.alive() }) {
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
	s.orphaned(p)
	if !p.Stopped {
		tmuxClose(p.ID)
	}
	_ = os.Remove(screenPath(p.ID))
	_ = os.RemoveAll(filepath.Join(home(), "agy", p.ID)) // agent.sh wrote these for it
	_ = os.Remove(filepath.Join(home(), "pi-phone-"+p.ID+".js"))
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

const (
	maxAgents = 4  // alive at once, when an agent starts them; the user may start more
	maxPanes  = 24 // of any kind, also alive
	maxListed = 400
)

func (s *server) open(q Request) (string, error) {
	h := os.Getenv("HOME")
	s.mu.Lock()
	defer s.mu.Unlock()
	p := &Pane{ID: "p" + randomHex(4), Type: q.Type, Cmd: q.Cmd, Tab: q.Tab, Created: time.Now().Unix()}
	if p.Type == "" {
		p.Type = "command"
	}
	from := s.lookup(q.From, "")
	if q.From != "" {
		if from == nil {
			return "", errNoPane
		}
		if from.agent() { // a shell is the user's
			p.Parent = from.ID
		}
		if q.Workspace == "" {
			q.Workspace = from.Workspace
		}
		if q.Dir == "" {
			q.Dir = from.Dir
		}
	}
	alive := 0
	for _, o := range s.panes {
		if o.alive() {
			alive++
		}
	}
	if alive >= maxPanes || len(s.panes) >= maxListed {
		return "", errors.New("too many panes are open; close some first")
	}
	if p.Parent != "" && p.agent() {
		if from.Parent != "" {
			return "", errors.New("you were started by an agent yourself, so you can't start another; ask the one that started you")
		}
		n := 0
		for _, o := range s.panes {
			if o.agent() && o.alive() {
				n++
			}
		}
		if n >= maxAgents {
			return "", fmt.Errorf("%d agents are running already, which is the limit on this phone; use one of them, or close one", n)
		}
	}
	w := s.workspace(q.Workspace)
	if w == nil && q.Workspace != "" {
		return "", errors.New("there is no such workspace")
	}
	dir := q.Dir
	if dir == "" && w != nil {
		dir = w.Dir
	}
	dir, err := expand(dir, h)
	if err != nil {
		return "", err
	}
	if w == nil && holdsHome(dir) {
		return "", errHome
	}
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return "", err
	}
	if w == nil {
		w = s.workspaceFor(dir)
	}
	p.Dir, p.Workspace = dir, w.ID
	if t := s.lookup(p.Tab, ""); t != nil { // a pane named: beside it
		p.Tab = t.Tab
	}
	if !slices.ContainsFunc(s.panes, func(o *Pane) bool { return o.Tab == p.Tab && o.Workspace == p.Workspace }) {
		p.Tab = "t" + randomHex(4)
	}
	p.Name = s.freeName(q.Name, p.Type)
	if err := s.launch(p, q.Cols, q.Rows); err != nil {
		return "", err
	}
	s.panes = append(s.panes, p)
	s.changed()
	if alive == 0 {
		go syncLock()
	}
	return p.ID, nil
}

func expand(dir, h string) (string, error) {
	switch {
	case dir == "" || dir == "~":
		return h, nil
	case strings.HasPrefix(dir, "~/"):
		return filepath.Join(h, dir[2:]), nil
	case !filepath.IsAbs(dir):
		return "", errors.New("the folder must begin with / or ~/")
	}
	return filepath.Clean(dir), nil
}

// launch starts a pane's program, in a new tmux window.
func (s *server) launch(p *Pane, cols, rows int) error { // locked
	args := p.Cmd
	if len(args) == 0 {
		var err error
		if args, err = profile(p.Type, p.Resume); err != nil {
			return err
		}
	}
	self, err := os.Executable()
	if err != nil {
		return err
	}
	if cols < 2 || rows < 2 || cols > 1000 || rows > 1000 {
		cols, rows = 80, 24
	}
	p.Stopped, p.Exited, p.Code, p.Status, p.Since, p.Seen = false, false, 0, Status{}, time.Now().Unix(), true
	p.Asleep, p.Fresh, p.Own, p.rests, p.draft, p.menu = false, true, nil, time.Time{}, 0, time.Time{}
	return tmuxOpen(p.ID, p.Dir, cols, rows, append([]string{self, "run", p.ID, "--"}, args...))
}

// again starts a pane that ended, where it was: the agent continues its conversation when it said how.
func (s *server) again(id string) error {
	if err := s.wake(id, 0, 0); err != nil {
		return err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	p := s.find(id)
	if p == nil {
		return errNoPane
	}
	if p.Waking {
		return nil
	}
	if !p.gone() {
		return errors.New("it is still running")
	}
	if p.Exited {
		// The failed one's window goes; whoever looks at it connects again, to the new one.
		for v := range s.viewers {
			if v.pane == p.ID {
				_ = v.c.Close()
			}
		}
		tmuxClose(p.ID)
	}
	if err := s.launch(p, 0, 0); err != nil {
		return err
	}
	s.changed()
	go syncLock()
	return nil
}

// move shows a pane together with those of another tab, or, with none given, in a tab of its own.
func (s *server) move(id, tab string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	p := s.find(id)
	if p == nil {
		return errNoPane
	}
	if tab == "" {
		tab = "t" + randomHex(4)
	} else if !slices.ContainsFunc(s.panes, func(o *Pane) bool { return o.Tab == tab && o.Workspace == p.Workspace }) {
		return errors.New("there is no such tab")
	}
	p.Tab = tab
	s.changed()
	return nil
}

func (s *server) workspace(id string) *Workspace { // locked
	for _, w := range s.workspaces {
		if w.ID == id {
			return w
		}
	}
	return nil
}

// workspaceFor is the workspace whose folder dir is in, the closest one; a new one if there is none.
func (s *server) workspaceFor(dir string) *Workspace { // locked
	var best *Workspace
	for _, w := range s.workspaces {
		// Everything is in the home folder: a project there is one of its own.
		inside := w.Dir != os.Getenv("HOME") && strings.HasPrefix(dir, strings.TrimSuffix(w.Dir, "/")+"/")
		if (dir == w.Dir || inside) && (best == nil || len(w.Dir) > len(best.Dir)) {
			best = w
		}
	}
	if best == nil {
		name := filepath.Base(dir)
		if dir == os.Getenv("HOME") {
			name = "Home"
		}
		best = &Workspace{ID: "w" + randomHex(4), Name: name, Dir: dir}
		s.workspaces = append(s.workspaces, best)
	}
	return best
}

// setWorkspace makes a workspace, or renames the one given.
func (s *server) setWorkspace(q Request) (string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	name := plain(q.Name)
	if q.Workspace != "" {
		w := s.workspace(q.Workspace)
		if w == nil {
			return "", errors.New("there is no such workspace")
		}
		if name != "" {
			w.Name = name
			s.changed()
		}
		return w.ID, nil
	}
	dir, err := expand(q.Dir, os.Getenv("HOME"))
	if err != nil {
		return "", err
	}
	if holdsHome(dir) {
		return "", errHome
	}
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return "", err
	}
	if name == "" {
		name = filepath.Base(dir)
	}
	w := &Workspace{ID: "w" + randomHex(4), Name: name, Dir: dir}
	s.workspaces = append(s.workspaces, w)
	s.changed()
	return w.ID, nil
}

// lookup finds a pane by id, or by name: in the workspace of pane from first.
func (s *server) lookup(name, from string) *Pane { // locked
	if name == "" {
		return nil
	}
	if p := s.find(name); p != nil {
		return p
	}
	f := s.find(from)
	var other *Pane
	for _, p := range s.panes {
		if strings.EqualFold(p.Name, name) {
			if f == nil || f.Workspace == p.Workspace {
				return p
			}
			other = p
		}
	}
	return other
}

func (s *server) withPane(from, name string, do func(*Pane) error) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	p := s.lookup(name, from)
	if p == nil {
		return errNoPane
	}
	return do(p)
}

// ask delivers a message. For a question it stays on the line for the answer, q.Wait seconds long; an answer that comes
// later is delivered as a message.
func (s *server) ask(c net.Conn, r *bufio.Reader, q Request) {
	s.mu.Lock()
	to, from := s.lookup(q.Pane, q.From), s.find(q.From)
	if to == nil && q.Pane == phone.ID {
		if to = phone; from == nil || s.phones == 0 {
			s.mu.Unlock()
			s.say(c, Answer{}, errors.New("the phone's apps can't be used now: the user can allow it in WeiAssist → Settings → Agent workspaces, and WeiAssist has to be open"))
			return
		}
	}
	if to == nil || q.From != "" && from == nil {
		s.mu.Unlock()
		s.say(c, Answer{}, errNoPane)
		return
	}
	m, err := s.post(q.Op, from, to, q.Text)
	if err != nil || q.Op == "send" || q.Wait <= 0 {
		a := Answer{Text: "sent"}
		if err == nil && m.State == "queued" {
			a.Text = s.whyQueued(to)
		}
		if q.Op == "send" && from != nil {
			a.Text += fmt.Sprintf("\n%s was told that you expect no answer. If you need one, ask with wei ask.", to.Name)
		}
		s.mu.Unlock()
		s.say(c, a, err)
		return
	}
	waiter := make(chan string, 1)
	m.waiter = waiter
	s.mu.Unlock()
	gone := make(chan struct{})
	go func() { _, _ = io.Copy(io.Discard, r); close(gone) }()
	select {
	case a := <-waiter:
		_ = send(c, Answer{Text: a})
		return
	case <-gone:
	case <-time.After(time.Duration(min(q.Wait, 3600)) * time.Second):
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	select {
	case a := <-waiter: // just now
		_ = send(c, Answer{Text: a})
	default:
		m.waiter = nil
		text := fmt.Sprintf("%s has not answered yet. Its answer will come to you as a message: go on, or finish your turn.", to.Name)
		if m.State == "queued" {
			text = s.whyQueued(to) + " Its answer will come to you as a message: go on, or finish your turn."
		} else if to.State == "blocked" {
			text = fmt.Sprintf("%s is waiting for the user (%s). Its answer will come to you as a message: go on, or finish your turn.", to.Name, to.Kind)
		}
		_ = send(c, Answer{Text: text})
	}
}

func (s *server) whyQueued(to *Pane) string { // locked
	switch {
	case to.Asleep || to.Waking:
		return fmt.Sprintf("%s was asleep and is waking up; your message is delivered in a moment.", to.Name)
	case to == phone:
		return "The phone's assistant gets it in a moment."
	case to.draft > 0:
		return fmt.Sprintf("The user is typing to %s; your message is delivered after that.", to.Name)
	case to.inMenu():
		return fmt.Sprintf("The user is in a menu of %s; your message is delivered after that.", to.Name)
	case to.State == "blocked":
		return fmt.Sprintf("%s is waiting for the user; your message is delivered after that.", to.Name)
	case to.State == "working":
		return fmt.Sprintf("%s is working; your message is delivered when it is done.", to.Name)
	}
	return fmt.Sprintf("%s is not ready yet; your message is delivered when it is.", to.Name)
}

// wait answers when the pane is in one of the states, or has ended.
func (s *server) wait(c net.Conn, r *bufio.Reader, q Request) {
	ch := make(chan struct{}, 1)
	s.mu.Lock()
	s.subs[ch] = true
	p := s.lookup(q.Pane, q.From)
	s.mu.Unlock()
	defer func() { s.mu.Lock(); delete(s.subs, ch); s.mu.Unlock() }()
	if p == nil {
		s.say(c, Answer{}, errNoPane)
		return
	}
	gone := make(chan struct{})
	go func() { _, _ = io.Copy(io.Discard, r); close(gone) }()
	late := time.After(time.Duration(min(max(q.Wait, 1), 3600)) * time.Second)
	for {
		s.mu.Lock()
		state := p.State
		if s.find(p.ID) == nil || p.gone() {
			state = "ended"
		}
		answers := s.takeAnswers(p.ID, q.From)
		s.mu.Unlock()
		if answers != "" {
			_ = send(c, Answer{Text: answers})
			return
		}
		if state == "ended" || slices.Contains(q.Until, state) {
			_ = send(c, Answer{Text: state})
			return
		}
		select {
		case <-ch:
		case <-gone:
			return
		case <-late:
			if state == "" {
				state = "unknown"
			}
			_ = send(c, Answer{Text: "still " + state})
			return
		}
	}
}

func (s *server) freeName(name, kind string) string { // locked
	if name = plain(name); name == "" {
		name = kind
	}
	taken := func(n string) bool {
		return n == phone.Name || slices.ContainsFunc(s.panes, func(p *Pane) bool { return p.Name == n })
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
	p := s.lookup(id, "")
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

// close ends a pane. An agent may only end what it started.
func (s *server) close(q Request) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	p := s.lookup(q.Pane, q.From)
	if p == nil {
		return errNoPane
	}
	if from := s.find(q.From); from != nil && from.agent() && p.Parent != q.From {
		return fmt.Errorf("you didn't start %s, so only the user can close it", p.Name)
	}
	s.drop(p)
	s.changed()
	s.lockIfIdle()
	return nil
}

// stop ends every pane. The workspaces stay in the list.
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
func (s *server) events(c net.Conn, phone bool) {
	ch := make(chan struct{}, 1)
	s.mu.Lock()
	s.subs[ch] = true
	s.mu.Unlock()
	defer func() { s.mu.Lock(); delete(s.subs, ch); s.mu.Unlock() }()
	if phone {
		s.mu.Lock()
		s.phones++
		s.tell()
		s.mu.Unlock()
		defer func() { s.mu.Lock(); s.phones--; s.tell(); s.mu.Unlock() }()
	}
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
	s.mu.Lock()
	s.runs[q.Pane]++
	s.mu.Unlock()
	for {
		if q.Status != nil {
			s.mu.Lock()
			// A dead pane says nothing: this can only be a late word from before.
			if p := s.find(q.Pane); p != nil && p.alive() {
				if args := resumeArgs(p.Type, q.Resume); len(q.Resume) > 0 && !slices.Equal(p.Resume, args) {
					p.Resume = args
					s.changed()
				}
				if before := p.State; p.Status != *q.Status {
					p.Status = *q.Status
					if p.State != before {
						// What it says first after waking up is no news.
						p.Since, p.Seen, p.Waking = time.Now().Unix(), s.watched(p.ID) || p.Waking, false
						s.turned(p, before)
					}
					s.tell()
				}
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
		q.Status, q.Resume = next.Status, next.Resume
	}
	s.mu.Lock()
	if s.runs[q.Pane]--; s.runs[q.Pane] <= 0 {
		delete(s.runs, q.Pane)
	}
	s.mu.Unlock()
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
	if err := s.wake(q.Pane, q.Cols, q.Rows); err != nil {
		_ = send(c, Answer{Error: err.Error()})
		return
	}
	v := &viewer{pane: q.Pane, c: c}
	s.mu.Lock()
	p := s.find(q.Pane)
	if p == nil || p.Stopped || p.Asleep {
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
			s.typed(q.Pane, d)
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
