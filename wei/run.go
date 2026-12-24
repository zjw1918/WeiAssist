package main

import (
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"os/signal"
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
	cmd.Env = append(cleanEnv(), "WEI_PANE="+pane)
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
					rep.set(st)
				}
			})
		}
		if err != nil {
			break
		}
	}
	err = cmd.Wait()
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

// cleanEnv is the environment without what belongs to tmux or to a WeiAssist session: closing the app ends every process
// that carries a session's mark, and these must live on.
func cleanEnv() (env []string) {
	for _, kv := range os.Environ() {
		if !strings.HasPrefix(kv, "TMUX") && !strings.HasPrefix(kv, "WEIASSIST_") && !strings.HasPrefix(kv, "WEI_PANE=") {
			env = append(env, kv)
		}
	}
	return
}

// reporter keeps a connection to the server and sends the agent's status. When the server is replaced, it connects to
// the new one and says the current status again.
type reporter struct {
	mu   sync.Mutex
	cur  Status
	wake chan struct{}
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

func (r *reporter) set(s Status) {
	r.mu.Lock()
	r.cur = s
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
		s := r.cur
		r.mu.Unlock()
		if send(c, Request{Op: "report", Pane: pane, Status: &s}) != nil {
			return
		}
		select {
		case <-r.wake:
		case <-gone:
			return
		}
	}
}
