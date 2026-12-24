package main

import (
	"fmt"
	"log"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
)

// tmux keeps the terminals: one window per pane, named after the pane's id, all in session "wei". The server is wei's
// own (its socket and its settings), so the user's tmux isn't touched.
const tmuxConf = `# Written by wei; changes are lost.
set -g default-terminal tmux-256color
set -as terminal-features ',*:RGB'
set -g status off
set -g mouse on
set -g window-size latest
set -g history-limit 10000
set -g escape-time 10
set -g focus-events on
set -g set-clipboard on
set -g remain-on-exit on
set -g remain-on-exit-format ''
set -g allow-rename off
set -g automatic-rename off
# Every key belongs to the program in the pane.
set -g prefix None
set -g prefix2 None
unbind -a -T prefix
unbind -T root MouseDown3Pane
unbind -T root M-MouseDown3Pane
unbind -T root DoubleClick1Pane
unbind -T root TripleClick1Pane
# Scrolling back shows no counter over the text; -e: scrolled to the end, it is live again.
bind -T root WheelUpPane if -F '#{||:#{alternate_on},#{||:#{pane_in_mode},#{mouse_any_flag}}}' 'send -M' 'copy-mode -eH'
# Scrolled back: typing returns to the end, and the key still arrives.
bind -T copy-mode Any send -X cancel \; send-keys
bind -T copy-mode-vi Any send -X cancel \; send-keys
`

func tmuxSocket() string { return filepath.Join(home(), "tmux.sock") }

func tmuxCmd(args ...string) *exec.Cmd {
	c := exec.Command("tmux", append([]string{"-u", "-S", tmuxSocket(), "-f", filepath.Join(home(), "tmux.conf")}, args...)...)
	c.Env = append(cleanEnv(), "TERM=xterm-256color")
	return c
}

func tmux(args ...string) (string, error) {
	out, err := tmuxCmd(args...).CombinedOutput()
	s := strings.TrimSpace(string(out))
	if err != nil {
		return s, fmt.Errorf("tmux %s: %s", args[0], s)
	}
	return s, nil
}

// tmuxOpen starts args in a new window.
func tmuxOpen(id, dir string, cols, rows int, args []string) error {
	// The hook tells the server at once that a program ended, without asking tmux again and again.
	hook := fmt.Sprintf("set-hook -g pane-died 'run-shell -b \"%s settle\"'\n", args[0])
	if err := os.WriteFile(filepath.Join(home(), "tmux.conf"), []byte(tmuxConf+hook), 0o600); err != nil {
		return err
	}
	// One argument per word: with more than one, tmux runs them as they are, without a shell.
	if _, err := tmux("has-session", "-t", "=wei"); err != nil {
		_, err = tmux(append([]string{"new-session", "-d", "-s", "wei", "-n", id, "-c", dir, "-x", strconv.Itoa(cols), "-y", strconv.Itoa(rows), "--"}, args...)...)
		return err
	}
	_, err := tmux(append([]string{"new-window", "-d", "-t", "=wei:", "-n", id, "-c", dir, "--"}, args...)...)
	return err
}

type window struct {
	dead bool
	code int
}

// tmuxWindows lists the panes tmux has. No server running means none; ok is false when tmux couldn't say.
func tmuxWindows() (m map[string]window, ok bool) {
	m = map[string]window{}
	out, err := tmux("list-windows", "-t", "=wei", "-F", "#{window_name}:#{pane_dead}:#{pane_dead_status}:#{pane_dead_signal}:")
	if err != nil {
		for _, none := range []string{"no server running", "error connecting", "can't find session"} {
			if strings.Contains(out, none) {
				return m, true
			}
		}
		log.Print(err)
		return m, false
	}
	for _, l := range strings.Split(out, "\n") {
		if f := strings.Split(l, ":"); len(f) == 5 {
			w := window{dead: f[1] == "1"}
			w.code, _ = strconv.Atoi(f[2])
			if sig, _ := strconv.Atoi(f[3]); sig > 0 {
				w.code = 128 + sig
			}
			m[f[0]] = w
		}
	}
	return m, true
}

// tmuxPaste types text in one go. -p: marked as a paste for a program that knows the difference, so its line breaks
// don't send it early.
func tmuxPaste(id, text string) error {
	buf := "wei-" + id
	c := tmuxCmd("load-buffer", "-b", buf, "-")
	c.Stdin = strings.NewReader(text)
	if out, err := c.CombinedOutput(); err != nil {
		return fmt.Errorf("load-buffer: %s", out)
	}
	_, _ = tmux("send-keys", "-t", "=wei:="+id, "-X", "cancel") // the user may have scrolled back
	_, err := tmux("paste-buffer", "-p", "-d", "-b", buf, "-t", "=wei:="+id)
	return err
}

// tmuxRead is the end of what a pane shows, without the empty lines.
func tmuxRead(id string, lines int) (string, error) {
	out, err := tmux("capture-pane", "-p", "-J", "-S", strconv.Itoa(-max(lines, 0)), "-t", "=wei:="+id)
	if err != nil {
		return "", err
	}
	var keep []string
	for _, l := range strings.Split(out, "\n") {
		if l = strings.TrimRight(l, " "); l != "" {
			keep = append(keep, l)
		}
	}
	return strings.Join(keep[max(0, len(keep)-lines):], "\n"), nil
}

func tmuxClose(id string) { _, _ = tmux("kill-window", "-t", "=wei:="+id) }

// tmuxView is a client that shows one pane: a session of its own that shares wei's windows, so that viewers don't change
// what the others see. It goes when its client does.
func tmuxView(view, id string) *exec.Cmd {
	return tmuxCmd("new-session", "-t", "=wei", "-s", view, ";", "set", "destroy-unattached", "on", ";", "select-window", "-t", "="+view+":="+id)
}
