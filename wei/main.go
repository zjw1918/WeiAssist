// wei runs coding agents side by side in Termux and says what each is doing (docs/AGENT_OS.md). One program, three jobs:
// `wei run` wraps an agent, `wei serve` keeps the panes, and the other commands talk to it.
package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"syscall"
	"text/tabwriter"
	"time"
)

// version is set by the build (-X main.version=…).
var version = "dev"

const usage = `usage: wei <command>

  ls [--json]                         the panes and what they are doing
  ask NAME "text" [--timeout SECONDS] ask another agent, and wait for its answer
  send NAME "text"                    tell another agent something
  reply "text"                        answer what you were just asked
  spawn KIND [NAME] ["task"] [--beside NAME] [--dir FOLDER]
                                      open a pane: claude, codex, agy, pi, shell, ubuntu
  type NAME "command"                 type a command into a shell
  read NAME [--lines N]               the end of what a pane shows
  wait NAME [--until STATE,…] [--timeout SECONDS]
  rename NAME NEWNAME
  close NAME                          end a pane and what runs in it
  sleep NAME                          free an agent's memory; opening it or a message wakes it, in the same conversation
  awake NAME [on|off]                 keep an agent from falling asleep when it has finished
  start                               start the server if it isn't running, and print how to reach it
  stop                                end every pane, and the server
  guide                               how agents work together here
  version

"-" as the text reads it from standard input. NAME is a pane's name or id.
`

// options takes --name value pairs out of args.
func options(args []string, names ...string) (rest []string, opt map[string]string, err error) {
	opt = map[string]string{}
	for i := 0; i < len(args); i++ {
		name, value, joined := strings.Cut(args[i], "=")
		if !slices.Contains(names, strings.TrimPrefix(name, "--")) || !strings.HasPrefix(name, "--") {
			rest = append(rest, args[i])
			continue
		}
		if !joined {
			if i++; i == len(args) {
				return nil, nil, fmt.Errorf("%s needs a value", name)
			}
			value = args[i]
		}
		opt[name[2:]] = value
	}
	return
}

// text is an argument, or standard input for "-".
func text(args []string) (string, error) {
	if len(args) == 1 && args[0] == "-" {
		b, err := io.ReadAll(io.LimitReader(os.Stdin, maxText+1))
		return string(b), err
	}
	return strings.Join(args, " "), nil
}

func seconds(s string, or int) int {
	if n, err := strconv.Atoi(strings.TrimSuffix(s, "s")); err == nil && n >= 0 {
		return n
	}
	return or
}

// me is the pane this runs in, or empty for the user's own shell elsewhere. A shell pane is the user's too.
func me() string { return os.Getenv("WEI_PANE") }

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
	case "keep": // started by the app, and stays
		err = keep()
	case "start":
		var a Answer
		if a, err = start(arg(1) == "--kept"); err == nil {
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
		for _, ws := range a.Workspaces {
			fmt.Fprintf(w, "%s (%s)\n", ws.Name, ws.Dir)
			for _, p := range a.Panes {
				if p.Workspace != ws.ID {
					continue
				}
				state := p.State
				if p.Kind != "" {
					state += " (" + p.Kind + ")"
				}
				switch {
				case p.Exited:
					state = fmt.Sprintf("failed (%d)", p.Code)
				case p.Stopped:
					state = "stopped"
				case p.Asleep:
					state = "asleep"
				case p.Waking:
					state = "waking up"
				case state == "":
					state = "-"
				}
				you := ""
				if p.ID == me() {
					you = " (you)"
				}
				fmt.Fprintf(w, "  %s%s\t%s\t%s\t%s\t%s\n", p.Name, you, p.Type, state, p.ID, p.Msg)
			}
		}
		if a.Phone {
			fmt.Fprintln(w, "phone\tthe phone's apps: use your native_ tools; without them, ask it as you would ask an agent")
		}
		_ = w.Flush()
	case "spawn", "new":
		rest, opt, e := options(args[1:], "beside", "dir")
		if e != nil || len(rest) == 0 {
			err = errors.Join(e, errors.New("which kind? "+strings.Join(kinds, ", ")))
			break
		}
		q := Request{Op: "new", Type: rest[0], Tab: opt["beside"], Dir: opt["dir"], From: me()}
		if len(rest) > 1 {
			q.Name = rest[1]
		}
		if q.From == "" {
			if _, err = start(false); err != nil {
				break
			}
			if q.Dir == "" {
				q.Dir, _ = os.Getwd()
			}
		}
		var a Answer
		if a, err = call(q); err != nil {
			break
		}
		fmt.Println(a.Pane)
		if len(rest) > 2 {
			var t string
			if t, err = text(rest[2:]); err != nil {
				break
			}
			if a, err = call(Request{Op: "ask", From: me(), Pane: a.Pane, Text: t}); err == nil && me() != "" {
				fmt.Println("It is starting, and gets the task as soon as it is ready. Its answer will come to you as a message: go on, or finish your turn.")
			}
		}
	case "ask", "send":
		rest, opt, e := options(args[1:], "timeout")
		if e != nil || len(rest) < 2 {
			err = errors.Join(e, errors.New(`who, and what? wei `+args[0]+` NAME "text"`))
			break
		}
		var t string
		if t, err = text(rest[1:]); err != nil {
			break
		}
		q := Request{Op: args[0], From: me(), Pane: rest[0], Text: t}
		if q.Op == "ask" {
			q.Wait = seconds(opt["timeout"], 90) // shorter than the agents' own limits for a command
		}
		err = print(call(q))
	case "reply":
		var t string
		if t, err = text(args[1:]); err != nil {
			break
		}
		if me() == "" {
			err = errors.New("only an agent in a pane can answer")
			break
		}
		_, err = call(Request{Op: "reply", From: me(), Text: t})
	case "type":
		var t string
		if len(args) < 3 {
			err = errors.New(`where, and what? wei type NAME "command"`)
		} else if t, err = text(args[2:]); err == nil {
			_, err = call(Request{Op: "type", From: me(), Pane: args[1], Text: t})
		}
	case "read":
		rest, opt, e := options(args[1:], "lines")
		if e != nil || len(rest) != 1 {
			err = errors.Join(e, errors.New("which pane?"))
			break
		}
		err = print(call(Request{Op: "read", From: me(), Pane: rest[0], Lines: seconds(opt["lines"], 40)}))
	case "wait":
		rest, opt, e := options(args[1:], "until", "timeout")
		if e != nil || len(rest) != 1 {
			err = errors.Join(e, errors.New("which pane?"))
			break
		}
		until := strings.Split(opt["until"], ",")
		if opt["until"] == "" {
			until = []string{"done", "idle", "blocked", "error"}
		}
		err = print(call(Request{Op: "wait", From: me(), Pane: rest[0], Until: until, Wait: seconds(opt["timeout"], 90)}))
	case "rename":
		_, err = call(Request{Op: "rename", Pane: arg(1), Name: arg(2)})
	case "close":
		_, err = call(Request{Op: "close", From: me(), Pane: arg(1)})
	case "sleep":
		_, err = call(Request{Op: "sleep", From: me(), Pane: arg(1)})
	case "awake":
		_, err = call(Request{Op: "awake", Pane: arg(1), On: arg(2) != "off"})
	case "mcp": // wei mcp PANE; started by the agent in it (agent.sh)
		err = serveMCP(arg(1))
	case "guide":
		_, err = os.Stdout.Write(guide)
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

var kinds = []string{"claude", "codex", "agy", "pi", "shell", "ubuntu"}

func print(a Answer, err error) error {
	if err == nil {
		fmt.Println(a.Text)
	}
	return err
}

// start makes sure a server of this version runs, and says how to reach it. A server of another version is replaced; the
// panes go on meanwhile. kept: a [keep] was started just before and brings the server up; without one it is started here.
func start(kept bool) (Answer, error) {
	a, err := call(Request{Op: "hello"})
	if err == nil && a.Version == version {
		return a, nil
	}
	if kept {
		for i := 0; i < 50; i++ {
			time.Sleep(100 * time.Millisecond)
			if a, err = call(Request{Op: "hello"}); err == nil && a.Version == version {
				return a, nil
			}
		}
	}
	return launch()
}

// launch starts a server of this version, in place of one that runs.
func launch() (a Answer, err error) {
	if _, err := call(Request{Op: "hello"}); err == nil {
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
			_ = c.Process.Release() // keep waits for every child itself; start ends before the server does
		}
		time.Sleep(100 * time.Millisecond)
		if a, err = call(Request{Op: "hello"}); err == nil && a.Version == version {
			return a, nil
		}
	}
	b, _ := os.ReadFile(filepath.Join(home(), "serve.log"))
	return a, fmt.Errorf("the server did not start: %s", b)
}

// keep starts the server and stays as long as anything of it runs: the server, tmux, what agents left running. All of
// these detach, and would belong to init. ColorOS ends such processes when an app is opened and memory is short ("kill
// orphan process" in its log); keep takes them in, and is itself a child of Termux, which started it. After an update
// the new server has a keep of its own, and the old one stays for the terminals that are still open.
func keep() error {
	if a, err := call(Request{Op: "hello"}); err == nil && a.Version == version {
		return nil
	}
	if err := adoptOrphans(); err != nil {
		return err // start does it without
	}
	if _, err := launch(); err != nil {
		return err
	}
	for {
		if _, err := syscall.Wait4(-1, nil, 0, nil); err != nil && err != syscall.EINTR {
			return nil // nothing left
		}
	}
}
