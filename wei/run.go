package main

import (
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/creack/pty"
	"golang.org/x/term"
)

// run starts an agent on a terminal of its own inside a tmux window. Everything passes through unchanged. tmux doesn't
// know the status protocol, so run answers for it and tells the server what the agent says.
func run(pane string, args []string) int {
	path, err := exec.LookPath(args[0])
	if err != nil {
		fmt.Printf("%s can't be started: %v\r\n", args[0], err)
		return 127
	}
	cmd := exec.Command(path, args[1:]...)
	token := randomHex(16)
	var reported int64 // when the last resume command taken was made
	cmd.Env = append(cleanEnv(), "WEI_PANE="+pane, "WEI_HOME="+home(), "OSC7577_TOKEN="+token)
	f, err := pty.Start(cmd)
	if err != nil {
		fmt.Printf("%s can't be started: %v\r\n", args[0], err)
		return 126
	}
	_ = pty.InheritSize(os.Stdin, f)
	resized := make(chan os.Signal, 1)
	signal.Notify(resized, syscall.SIGWINCH)
	go func() {
		for range resized {
			_ = pty.InheritSize(os.Stdin, f)
		}
	}()
	// The pane is being closed. Some agents (agy) ignore the end of their terminal and would run on unseen.
	ended := make(chan struct{})
	hup := make(chan os.Signal, 1)
	signal.Notify(hup, syscall.SIGHUP, syscall.SIGTERM)
	go func() {
		<-hup
		endFamily(cmd.Process.Pid, ended)
		os.Exit(129)
	}()
	if old, err := term.MakeRaw(0); err == nil {
		defer term.Restore(0, old)
	}
	go func() { _, _ = io.Copy(f, os.Stdin) }()

	rep := newReporter(pane)
	var scan oscScanner
	buf := make([]byte, 32<<10)
	for {
		n, err := f.Read(buf)
		if n > 0 {
			_, _ = os.Stdout.Write(buf[:n])
			scan.feed(buf[:n], func(osc string) {
				if osc == statusQuery {
					_, _ = io.WriteString(f, statusReply)
				} else if st, ok := parseStatus(osc); ok {
					var resume []string
					if st.State == "done" && reported == 0 {
						resume = openConversation(cmd.Process.Pid)
					}
					rep.set(st, resume)
				} else if argv, at, ok := parseResume(osc, token, time.Now()); ok && at >= reported {
					reported = at
					rep.set(rep.now(), argv)
				}
			})
		}
		if err != nil {
			break
		}
	}
	err = cmd.Wait()
	close(ended)
	var exit *exec.ExitError
	switch {
	case err == nil:
		return 0
	case errors.As(err, &exit):
		if ws, ok := exit.Sys().(syscall.WaitStatus); ok && ws.Signaled() {
			return 128 + int(ws.Signal())
		}
		return exit.ExitCode()
	}
	return 1
}

const grace = 3 * time.Second

// endFamily ends what runs in a pane: it asks everything in the terminal's session, and after a while makes it.
func endFamily(leader int, ended <-chan struct{}) {
	for _, sig := range []syscall.Signal{syscall.SIGHUP, syscall.SIGTERM} {
		signalSession(leader, sig)
	}
	select {
	case <-ended:
		// The leader is gone; what it left behind gets a moment too.
		time.Sleep(200 * time.Millisecond)
	case <-time.After(grace):
	}
	signalSession(leader, syscall.SIGKILL)
}

// signalSession reaches every process of the session leader started: a shell's jobs have process groups of their own.
func signalSession(leader int, sig syscall.Signal) {
	_ = syscall.Kill(-leader, sig)
	for _, pid := range session(leader) {
		_ = syscall.Kill(pid, sig)
	}
}

// session is every process of the session leader started (none where there is no /proc).
func session(leader int) (pids []int) {
	stats, _ := filepath.Glob("/proc/[0-9]*/stat")
	for _, f := range stats {
		b, err := os.ReadFile(f)
		if err != nil {
			continue
		}
		// pid (name) state ppid pgrp session …; the name can hold anything, also spaces and brackets.
		s := string(b)
		rest := strings.Fields(s[strings.LastIndexByte(s, ')')+1:])
		if pid, _ := strconv.Atoi(strings.Fields(s)[0]); len(rest) > 3 && rest[3] == strconv.Itoa(leader) && pid > 1 {
			pids = append(pids, pid)
		}
	}
	return
}

const uuid = `([0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})`

// Agents that don't say how to continue, but keep their conversation's file open, and what to give them to go on with it.
var openConversations = []struct {
	file *regexp.Regexp
	argv []string
}{
	{regexp.MustCompile(`/sessions/.*/rollout-.*-` + uuid + `\.jsonl$`), []string{"codex", "resume"}},
	{regexp.MustCompile(`/antigravity-cli/conversations/` + uuid + `\.db$`), []string{"agy", "--conversation"}},
}

func conversationOf(file string) []string {
	for _, c := range openConversations {
		if m := c.file.FindStringSubmatch(file); m != nil {
			return append(slices.Clone(c.argv), m[1])
		}
	}
	return nil
}

// openConversation is how to continue the agent in this pane, by the files it has open. With several (its helpers can have
// some too), Codex's oldest is the user's: its ids are in order of time.
func openConversation(leader int) (oldest []string) {
	for _, pid := range session(leader) {
		fds, _ := filepath.Glob(fmt.Sprintf("/proc/%d/fd/*", pid))
		for _, fd := range fds {
			if file, err := os.Readlink(fd); err == nil {
				if c := conversationOf(file); c != nil && (oldest == nil || c[2] < oldest[2]) {
					oldest = c
				}
			}
		}
	}
	return
}

// cleanEnv is the environment without what belongs to tmux or to a WeiAssist session: closing the app ends every process
// that carries a session's mark, and these must live on.
func cleanEnv() (env []string) {
	for _, kv := range os.Environ() {
		if !strings.HasPrefix(kv, "TMUX") && !strings.HasPrefix(kv, "WEIASSIST_") && !strings.HasPrefix(kv, "WEI_PANE=") && !strings.HasPrefix(kv, "OSC7577_") {
			env = append(env, kv)
		}
	}
	return
}

// reporter keeps a connection to the server and sends the agent's status. When the server is replaced, it connects to
// the new one and says the current status again.
type reporter struct {
	mu     sync.Mutex
	cur    Status
	resume []string
	wake   chan struct{}
}

func newReporter(pane string) *reporter {
	r := &reporter{wake: make(chan struct{}, 1)}
	go func() {
		for {
			r.session(pane)
			time.Sleep(time.Second)
		}
	}()
	return r
}

func (r *reporter) now() Status { r.mu.Lock(); defer r.mu.Unlock(); return r.cur }

// set is the agent's new status, and, unless nil, the command that continues its conversation.
func (r *reporter) set(s Status, resume []string) {
	r.mu.Lock()
	r.cur = s
	if resume != nil {
		r.resume = resume
	}
	r.mu.Unlock()
	select {
	case r.wake <- struct{}{}:
	default:
	}
}

func (r *reporter) session(pane string) {
	c, err := dial()
	if err != nil {
		return
	}
	defer c.Close()
	gone := make(chan struct{})
	go func() { _, _ = io.Copy(io.Discard, c); close(gone) }()
	for {
		r.mu.Lock()
		s, resume := r.cur, r.resume
		r.mu.Unlock()
		if send(c, Request{Op: "report", Pane: pane, Status: &s, Resume: resume}) != nil {
			return
		}
		select {
		case <-r.wake:
		case <-gone:
			return
		}
	}
}
