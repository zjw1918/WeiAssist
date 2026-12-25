package main

import (
	"errors"
	"fmt"
	"log"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"time"
)

// An agent that has finished needs no memory: its conversation is on disk. So after a while at rest its program is ended
// and the pane sleeps, with its name, its place and its last words. Whoever opens the pane or writes to it wakes it: the
// program starts again in the same conversation.

// sleepAfter is how long an agent rests before it sleeps; 0: never.
var sleepAfter = time.Duration(seconds(os.Getenv("WEI_SLEEP_SECONDS"), 60)) * time.Second

const (
	screenKept = 500 // lines of a sleeping pane's screen, for wei read
	leaveTime  = 6 * time.Second
)

func screenPath(id string) string { return filepath.Join(home(), "asleep", id) }

func (s *server) sleeper() {
	if sleepAfter <= 0 {
		return
	}
	for {
		select {
		case <-s.quit:
			return
		case <-time.After(min(sleepAfter/4+time.Millisecond, 10*time.Second)):
		}
		s.mu.Lock()
		now := time.Now()
		for _, p := range slices.Clone(s.panes) {
			if !s.resting(p) {
				p.rests = time.Time{}
			} else if p.rests.IsZero() {
				p.rests = now
			} else if now.Sub(p.rests) >= sleepAfter {
				if left := p.leftRunning(); left != "" {
					log.Printf("%s stays awake: %s", p.Name, left)
					p.rests = now // looked at again after the same time
				} else {
					s.sleep(p)
				}
			}
		}
		s.mu.Unlock()
	}
}

// resting: it has finished, nobody looks at it, and nothing is on its way to it.
func (s *server) resting(p *Pane) bool { // locked
	return p.agent() && !p.gone() && !p.Asleep && !p.KeepAwake && (p.State == "done" || p.State == "idle") && len(p.Resume) > 0 &&
		!p.delivering && p.draft == 0 && !p.inMenu() && !s.watched(p.ID) &&
		!slices.ContainsFunc(s.messages, func(m *Message) bool {
			open := m.State == "queued" || m.State == "delivered" && m.Kind == "ask"
			return open && (m.To == p.ID || m.From == p.ID)
		})
}

// leftRunning is something the agent started and left, like a development server: that would end with it. Empty: nothing.
func (p *Pane) leftRunning() string {
	if p.Fresh { // it has done nothing yet
		return ""
	}
	if len(p.Own) == 0 {
		return "what it started isn't known" // by an older wei
	}
	return strings.Join(strangers(p.Own, family(p.ID)), "; ")
}

func strangers(own, now []string) (more []string) {
	for _, c := range now {
		// Its helpers come and go: what lies beside the agent's own program is one.
		if !slices.ContainsFunc(own, func(o string) bool { return o == c || beside(o, c) }) {
			more = append(more, c)
		}
	}
	return
}

// beside: both programs are in one folder, and not in one for everybody's.
func beside(a, b string) bool {
	a, _, _ = strings.Cut(a, " ")
	b, _, _ = strings.Cut(b, " ")
	d := filepath.Dir(a)
	return filepath.IsAbs(a) && d == filepath.Dir(b) && !slices.Contains([]string{"/bin", "/usr/bin", "/usr/local/bin", "/system/bin", filepath.Join(os.Getenv("PREFIX"), "bin")}, d)
}

// family is what runs in a pane, wherever it has gone since: everything inherits the pane's mark.
func family(id string) []string {
	envs, _ := filepath.Glob("/proc/[0-9]*/environ")
	if len(envs) == 0 {
		return []string{"?"} // no /proc
	}
	var all []string
	for _, f := range envs {
		b, err := os.ReadFile(f)
		if err != nil || !slices.Contains(strings.Split(string(b), "\x00"), "WEI_PANE="+id) {
			continue
		}
		c, _ := os.ReadFile(filepath.Join(filepath.Dir(f), "cmdline"))
		if l := strings.TrimSpace(strings.ReplaceAll(string(c), "\x00", " ")); l != "" { // empty: it has just ended
			all = append(all, l[:min(len(l), 200)])
		}
	}
	return all
}

// sleep ends the pane's program and keeps the pane.
func (s *server) sleep(p *Pane) { // locked
	if text, err := tmuxRead(p.ID, screenKept); err == nil {
		_ = os.MkdirAll(filepath.Dir(screenPath(p.ID)), 0o700)
		_ = os.WriteFile(screenPath(p.ID), []byte(text), 0o600)
	}
	for v := range s.viewers {
		if v.pane == p.ID {
			v.end()
		}
	}
	p.Asleep, p.Waking, p.rests = true, false, time.Time{}
	tmuxClose(p.ID)
	log.Printf("%s sleeps", p.Name)
	s.changed()
	s.lockIfIdle()
}

// sleepNow is the user's word, or that of the agent that started it.
func (s *server) sleepNow(q Request) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	p := s.lookup(q.Pane, q.From)
	switch from := s.find(q.From); {
	case p == nil:
		return errNoPane
	case !p.agent():
		return fmt.Errorf("%s is a shell: what runs in it can't be continued later", p.Name)
	case from != nil && from.agent() && p.Parent != q.From:
		return fmt.Errorf("you didn't start %s, so only the user can put it to sleep", p.Name)
	case p.Asleep:
		return nil
	case p.gone():
		return fmt.Errorf("%s has ended", p.Name)
	case p.State == "working" || p.State == "blocked" || p.delivering:
		return fmt.Errorf("%s is busy", p.Name)
	case len(p.Resume) == 0:
		return fmt.Errorf("%s has no conversation yet that it could go on with", p.Name)
	}
	s.sleep(p)
	return nil
}

func (s *server) keepAwake(name string, on bool) error {
	if err := s.withPane("", name, func(p *Pane) error { p.KeepAwake = on; s.changed(); return nil }); err != nil || !on {
		return err
	}
	return s.wake(name, 0, 0)
}

// wake starts a sleeping pane's program again. The old one may still be leaving: two must not write to one conversation.
func (s *server) wake(name string, cols, rows int) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	for end := time.Now().Add(leaveTime); ; {
		p := s.lookup(name, "")
		if p == nil {
			return errNoPane
		}
		if !p.Asleep { // or somebody else woke it
			return nil
		}
		if s.runs[p.ID] == 0 || time.Now().After(end) {
			if err := s.launch(p, cols, rows); err != nil {
				return err
			}
			p.Waking = true
			_ = os.Remove(screenPath(p.ID))
			s.changed()
			go syncLock()
			return nil
		}
		s.mu.Unlock()
		time.Sleep(50 * time.Millisecond)
		s.mu.Lock()
	}
}

// wakeFor wakes a pane that has a message. If it can't start, whoever wrote is told.
func (s *server) wakeFor(id string) {
	if err := s.wake(id, 0, 0); err != nil {
		log.Printf("waking %s: %v", id, err)
		s.mu.Lock()
		defer s.mu.Unlock()
		if p := s.find(id); p != nil && p.Asleep {
			s.orphaned(p)
			s.changed()
		}
	}
}

// wakeForMessages is for those that got one just before the server was replaced.
func (s *server) wakeForMessages() {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, p := range s.panes {
		if p.Asleep && slices.ContainsFunc(s.messages, func(m *Message) bool { return m.To == p.ID && m.State == "queued" }) {
			go s.wakeFor(p.ID)
		}
	}
}

// screen is the end of what a pane shows, or showed when it fell asleep.
func (s *server) screen(p *Pane, lines int) (string, error) { // locked
	if !p.Asleep {
		return tmuxRead(p.ID, lines)
	}
	b, err := os.ReadFile(screenPath(p.ID))
	if err != nil {
		return "", errors.New("it is asleep; its last screen is not there any more")
	}
	l := strings.Split(string(b), "\n")
	return strings.Join(l[max(0, len(l)-lines):], "\n"), nil
}
