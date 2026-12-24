// wei runs coding agents side by side in Termux and says what each is doing (docs/AGENT_OS.md). One program, three jobs:
// `wei run` wraps an agent, `wei serve` keeps the panes, and the other commands talk to it.
package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"syscall"
	"text/tabwriter"
	"time"
)

// version is set by the build (-X main.version=…).
var version = "dev"

const usage = `usage: wei <command>

  ls [--json]                      the panes and what they are doing
  new [shell|agy] [name] [folder]  open a pane
  rename <pane> <name>
  close <pane>                     end a pane and what runs in it
  start                            start the server if it isn't running, and print how to reach it
  stop                             end every pane, and the server
  version
`

func main() {
	args := os.Args[1:]
	if len(args) == 0 {
		fmt.Print(usage)
		os.Exit(2)
	}
	arg := func(i int) string {
		if i < len(args) {
			return args[i]
		}
		return ""
	}
	var err error
	switch args[0] {
	case "run": // wei run PANE -- program…; started by the server
		if len(args) < 4 || args[2] != "--" {
			fmt.Print(usage)
			os.Exit(2)
		}
		os.Exit(run(args[1], args[3:]))
	case "serve":
		err = serve()
	case "start":
		var a Answer
		if a, err = start(); err == nil {
			err = json.NewEncoder(os.Stdout).Encode(a)
		}
	case "ls":
		var a Answer
		if a, err = call(Request{Op: "ls"}); err != nil {
			break
		}
		if arg(1) == "--json" {
			err = json.NewEncoder(os.Stdout).Encode(a)
			break
		}
		w := tabwriter.NewWriter(os.Stdout, 0, 4, 2, ' ', 0)
		for _, p := range a.Panes {
			state := p.State
			if p.Kind != "" {
				state += " (" + p.Kind + ")"
			}
			if p.Exited {
				state = fmt.Sprintf("exited (%d)", p.Code)
			}
			if state == "" {
				state = "-"
			}
			fmt.Fprintf(w, "%s\t%s\t%s\t%s\t%s\n", p.ID, p.Name, p.Type, state, p.Msg)
		}
		_ = w.Flush()
	case "new":
		kind := arg(1)
		if kind == "" {
			kind = "shell"
		}
		dir := arg(3)
		if dir == "" {
			dir, _ = os.Getwd()
		}
		var a Answer
		if _, err = start(); err == nil {
			if a, err = call(Request{Op: "new", Type: kind, Name: arg(2), Dir: dir}); err == nil {
				fmt.Println(a.Pane)
			}
		}
	case "rename":
		_, err = call(Request{Op: "rename", Pane: arg(1), Name: arg(2)})
	case "close":
		_, err = call(Request{Op: "close", Pane: arg(1)})
	case "stop":
		_, err = call(Request{Op: "stop"})
	case "settle": // tmux: a program ended
		_, err = call(Request{Op: "settle"})
	case "version":
		fmt.Println(version)
	default:
		fmt.Print(usage)
		os.Exit(2)
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, "wei:", err)
		os.Exit(1)
	}
}

// profile is how to start a kind of pane.
func profile(kind string) ([]string, error) {
	switch kind {
	case "shell":
		sh := "/bin/sh"
		if p := os.Getenv("PREFIX"); p != "" {
			sh = p + "/bin/bash"
		} else if e := os.Getenv("SHELL"); e != "" {
			sh = e
		}
		return []string{sh, "-l"}, nil
	case "agy":
		p := filepath.Join(os.Getenv("HOME"), ".local/bin/agy")
		if !fileExists(p) {
			return nil, errors.New("Antigravity is not installed")
		}
		return []string{p}, nil
	}
	return nil, fmt.Errorf("unknown kind of pane: %s", plain(kind))
}

// start makes sure a server of this version runs, and says how to reach it. A server of another version is replaced; the
// panes go on meanwhile.
func start() (Answer, error) {
	a, err := call(Request{Op: "hello"})
	if err == nil && a.Version == version {
		return a, nil
	}
	if err == nil {
		_, _ = call(Request{Op: "quit"})
	}
	self, err := os.Executable()
	if err != nil {
		return a, err
	}
	if err := os.MkdirAll(home(), 0o700); err != nil {
		return a, err
	}
	logf, err := os.OpenFile(filepath.Join(home(), "serve.log"), os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o600)
	if err != nil {
		return a, err
	}
	defer logf.Close()
	for i := 0; i < 50; i++ {
		// Again and again: the old one may still be leaving.
		if i%10 == 0 {
			c := exec.Command(self, "serve")
			c.Env, c.Dir = cleanEnv(), os.Getenv("HOME")
			c.Stdout, c.Stderr = logf, logf
			c.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
			if err := c.Start(); err != nil {
				return a, err
			}
			go c.Wait()
		}
		time.Sleep(100 * time.Millisecond)
		if a, err = call(Request{Op: "hello"}); err == nil && a.Version == version {
			return a, nil
		}
	}
	b, _ := os.ReadFile(filepath.Join(home(), "serve.log"))
	return a, fmt.Errorf("the server did not start: %s", b)
}
