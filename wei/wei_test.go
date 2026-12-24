package main

import (
	"bufio"
	"bytes"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"reflect"
	"strings"
	"syscall"
	"testing"
	"time"
)

// The test binary is also wei itself and a fake agent, by its first argument.
func TestMain(m *testing.M) {
	if len(os.Args) > 1 {
		switch os.Args[1] {
		case "serve", "run", "settle":
			main()
			return
		case "fake-agent":
			fakeAgent()
			return
		}
	}
	os.Exit(m.Run())
}

// fakeAgent asks whether the terminal knows the protocol, as Claude Code does, and reports only then. Then every line it
// is given is a state to report; "exit N" ends it.
func fakeAgent() {
	stty := exec.Command("stty", "-echo", "-icanon")
	stty.Stdin = os.Stdin
	_ = stty.Run()
	in := bufio.NewReader(os.Stdin)
	fmt.Print("\x1b]7501;?\x1b\\")
	got, _ := in.ReadString('\\')
	if !strings.Contains(got, "states=") {
		fmt.Println("no answer")
		return
	}
	fmt.Print("\x1b]7501;state=idle\x1b\\ready\r\n")
	for {
		l, err := in.ReadString('\n')
		if err != nil {
			return
		}
		l = strings.TrimSpace(l)
		if l == "stubborn" { // as agy: the end of its terminal means nothing to it
			signal.Ignore(syscall.SIGHUP, syscall.SIGTERM)
			fmt.Printf("\x1b]7501;state=working:msg=%s\x07", base64.StdEncoding.EncodeToString([]byte(fmt.Sprint(os.Getpid()))))
			select {}
		}
		if c, ok := strings.CutPrefix(l, "exit "); ok {
			var n int
			fmt.Sscan(c, &n)
			fmt.Printf("bye %d\r\n", n)
			os.Exit(n)
		}
		fmt.Printf("\x1b]7501;state=%s\x07now %s\r\n", l, l)
	}
}

func TestScannerFindsSequencesSplitAnywhere(t *testing.T) {
	in := []byte("héllo\x1b[31m\x1b]0;title\x07a\x1b]7501;?\x1b\\b\x1b]7501;state=working\x07\x1b]broken\x1b]7501;state=done\x1b\\")
	want := []string{"0;title", "7501;?", "7501;state=working", "7501;state=done"}
	for size := 1; size <= len(in); size++ {
		var s oscScanner
		var got []string
		for i := 0; i < len(in); i += size {
			s.feed(in[i:min(i+size, len(in))], func(o string) { got = append(got, o) })
		}
		if !reflect.DeepEqual(got, want) {
			t.Fatalf("in pieces of %d: %q", size, got)
		}
	}
}

func TestScannerGivesUpOnEndlessSequences(t *testing.T) {
	var s oscScanner
	n := 0
	s.feed([]byte("\x1b]52;"+strings.Repeat("a", 3*maxOsc)+"\x07\x1b]7501;state=done\x07"), func(o string) { n++ })
	if n != 1 || len(s.buf) > maxOsc {
		t.Fatal(n, len(s.buf))
	}
}

func TestParseStatus(t *testing.T) {
	b64 := func(s string) string { return base64.StdEncoding.EncodeToString([]byte(s)) }
	for in, want := range map[string]Status{
		"7501;state=working": {State: "working"},
		"7501;state=blocked:app=claude-code:kind=permission:msg=" + b64("approve\nBash"): {"blocked", "permission", "approve Bash"},
		"7501;state=working:kind=permission":                                             {State: "working"},
		"7501;state=blocked:kind=other":                                                  {State: "blocked"},
		"7501;state=done:msg=" + b64("\x1b[2Jred\u202e"):                                 {State: "done", Msg: "[2Jred"},
		"7501;state=done:msg=***":                                                        {State: "done"},
		"7501;state=clear":                                                               {},
	} {
		if got, ok := parseStatus(in); !ok || got != want {
			t.Errorf("%s: %+v %v", in, got, ok)
		}
	}
	for _, in := range []string{"7501;?", "7501;state=flying", "7501;kind=auth", "0;title", "7501;?:states=idle"} {
		if got, ok := parseStatus(in); ok {
			t.Errorf("%s: %+v", in, got)
		}
	}
}

// ---- with a real tmux ----

type fixture struct {
	t *testing.T
	a Answer
}

func begin(t *testing.T) *fixture {
	if _, err := exec.LookPath("tmux"); err != nil {
		t.Skip("no tmux")
	}
	dir, err := os.MkdirTemp("/tmp", "wei") // short: a socket's path has a limit
	if err != nil {
		t.Fatal(err)
	}
	t.Setenv("WEI_HOME", dir)
	t.Setenv("WEIASSIST_SESSION", "s1") // must not reach the panes
	t.Cleanup(func() {
		_, _ = call(Request{Op: "stop"})
		_ = os.RemoveAll(dir)
	})
	a, err := start()
	if err != nil {
		t.Fatal(err)
	}
	return &fixture{t, a}
}

func (f *fixture) agent(name string) string {
	f.t.Helper()
	self, _ := os.Executable()
	a, err := call(Request{Op: "new", Type: "fake", Name: name, Dir: "/tmp", Cmd: []string{self, "fake-agent"}})
	if err != nil {
		f.t.Fatal(err)
	}
	f.wait(a.Pane, "idle")
	return a.Pane
}

func (f *fixture) pane(id string) *Pane {
	a, err := call(Request{Op: "ls"})
	if err != nil {
		f.t.Fatal(err)
	}
	for _, p := range a.Panes {
		if p.ID == id {
			return &p
		}
	}
	return nil
}

func (f *fixture) until(what string, ok func() bool) {
	f.t.Helper()
	for end := time.Now().Add(6 * time.Second); time.Now().Before(end); time.Sleep(20 * time.Millisecond) {
		if ok() {
			return
		}
	}
	b, _ := os.ReadFile(filepath.Join(home(), "serve.log"))
	f.t.Fatalf("never: %s\n%s", what, b)
}

func (f *fixture) wait(id, state string) {
	f.t.Helper()
	f.until(state, func() bool { p := f.pane(id); return p != nil && p.State == state })
}

func (f *fixture) typed(id, text string) {
	f.t.Helper()
	if _, err := tmux("send-keys", "-t", "=wei:="+id, text, "Enter"); err != nil {
		f.t.Fatal(err)
	}
}

type view struct {
	c    net.Conn
	out  bytes.Buffer
	got  chan []byte
	kind chan byte
}

// watch attaches over TCP, as the app does.
func (f *fixture) watch(id string, cols, rows int) *view {
	f.t.Helper()
	c, err := net.Dial("tcp", fmt.Sprintf("127.0.0.1:%d", f.a.Port))
	if err != nil {
		f.t.Fatal(err)
	}
	f.t.Cleanup(func() { c.Close() })
	_ = send(c, Request{Token: f.a.Token, Op: "attach", Pane: id, Cols: cols, Rows: rows})
	r := bufio.NewReader(c)
	line, _ := r.ReadBytes('\n')
	var a Answer
	if json.Unmarshal(line, &a) != nil || a.Error != "" {
		f.t.Fatalf("attach: %s", line)
	}
	v := &view{c: c, got: make(chan []byte, 1000), kind: make(chan byte, 1)}
	go func() {
		defer close(v.got)
		for {
			k, d, err := readFrame(r)
			if err != nil {
				return
			}
			if k == frameEnd {
				v.kind <- k
				return
			}
			v.got <- d
		}
	}()
	return v
}

func (v *view) sees(t *testing.T, text string) {
	t.Helper()
	end := time.After(6 * time.Second)
	for !strings.Contains(v.out.String(), text) {
		select {
		case d, ok := <-v.got:
			if !ok {
				t.Fatalf("closed before %q; got %q", text, v.out.String())
			}
			v.out.Write(d)
		case <-end:
			t.Fatalf("never saw %q; got %q", text, v.out.String())
		}
	}
	v.out.Reset()
}

func TestStatesReachTheList(t *testing.T) {
	f := begin(t)
	id := f.agent("one")
	f.typed(id, "working")
	f.wait(id, "working")
	if p := f.pane(id); p.Seen {
		t.Error("nobody has looked at it")
	}
	f.typed(id, "blocked:kind=permission")
	f.wait(id, "blocked")
	if p := f.pane(id); p.Kind != "permission" {
		t.Errorf("%+v", p)
	}
	f.watch(id, 80, 24).sees(t, "now blocked")
	if p := f.pane(id); !p.Seen {
		t.Error("the user has it open")
	}
	if two := f.agent("one"); f.pane(two).Name != "one-2" {
		t.Error("two panes with one name")
	}
}

func TestViewersComeAndGoAndTheAgentStays(t *testing.T) {
	f := begin(t)
	a, b := f.agent("a"), f.agent("b")
	va, vb := f.watch(a, 90, 30), f.watch(b, 40, 20)
	va.sees(t, "ready")
	vb.sees(t, "ready")
	// Typing goes to the pane it is meant for.
	_ = writeFrame(va.c, frameData, []byte("working\r"))
	va.sees(t, "now working")
	if f.pane(b).State != "idle" {
		t.Error("it reached the other pane")
	}
	size := func(id, want string) {
		t.Helper()
		f.until(id+" is "+want, func() bool {
			got, _ := tmux("display", "-p", "-t", "=wei:="+id, "#{window_width}x#{window_height}")
			return got == want
		})
	}
	size(a, "90x30")
	size(b, "40x20")
	_ = writeFrame(va.c, frameResize, []byte{0, 50, 0, 25})
	size(a, "50x25")
	size(b, "40x20")
	va.c.Close()
	f.typed(a, "done")
	f.wait(a, "done")
	f.watch(a, 50, 25).sees(t, "now done") // it is all there again
	f.until("the closed view is gone", func() bool {
		s, _ := tmux("list-sessions", "-F", "#{session_name}")
		return strings.Count(s, "view-") == 2
	})
}

func TestEndings(t *testing.T) {
	f := begin(t)
	well, badly, closed := f.agent("well"), f.agent("badly"), f.agent("closed")
	other := f.agent("other")
	vw, vb, vc := f.watch(well, 80, 24), f.watch(badly, 80, 24), f.watch(closed, 80, 24)
	vw.sees(t, "ready")
	vb.sees(t, "ready")
	vc.sees(t, "ready")
	f.typed(well, "exit 0")
	f.typed(badly, "exit 3")
	if _, err := call(Request{Op: "close", Pane: closed}); err != nil {
		t.Fatal(err)
	}
	for _, v := range []*view{vw, vc} {
		select {
		case <-v.kind:
		case <-time.After(6 * time.Second):
			t.Fatal("the viewer wasn't told")
		}
	}
	f.until("well is over", func() bool { return f.pane(well) == nil })
	f.until("badly says so", func() bool { p := f.pane(badly); return p != nil && p.Exited && p.Code == 3 })
	vb.sees(t, "bye 3")
	if f.pane(closed) != nil || f.pane(other).State != "idle" {
		t.Error("wrong panes ended")
	}
	if a, _ := call(Request{Op: "new", Type: "fake", Cmd: []string{"/no/such/program"}}); a.Pane == "" {
		t.Error("no pane to say what is wrong")
	} else {
		f.until("it says 127", func() bool { p := f.pane(a.Pane); return p != nil && p.Exited && p.Code == 127 })
	}
}

func TestClosingEndsAnAgentThatIgnoresIt(t *testing.T) {
	f := begin(t)
	id := f.agent("one")
	f.typed(id, "stubborn")
	f.wait(id, "working")
	var pid int
	fmt.Sscan(f.pane(id).Msg, &pid)
	if syscall.Kill(pid, 0) != nil {
		t.Fatal("not running", pid)
	}
	if _, err := call(Request{Op: "close", Pane: id}); err != nil {
		t.Fatal(err)
	}
	f.until("it has ended", func() bool { return syscall.Kill(pid, 0) != nil })
}

func TestANewServerFindsThePanes(t *testing.T) {
	f := begin(t)
	id := f.agent("one")
	f.typed(id, "blocked:kind=question")
	f.wait(id, "blocked")
	if _, err := call(Request{Op: "quit"}); err != nil {
		t.Fatal(err)
	}
	f.until("it is gone", func() bool { _, err := call(Request{Op: "hello"}); return err != nil })
	a, err := start()
	if err != nil || a.Port != f.a.Port || a.Token != f.a.Token {
		t.Fatalf("%+v %v", a, err)
	}
	f.wait(id, "blocked") // the agent's runner says it again
	f.typed(id, "working")
	f.wait(id, "working")
}

func TestScrolledBackTypingStillArrives(t *testing.T) {
	f := begin(t)
	id := f.agent("one")
	v := f.watch(id, 80, 24)
	v.sees(t, "ready")
	if _, err := tmux("copy-mode", "-t", "=wei:="+id); err != nil {
		t.Fatal(err)
	}
	_ = writeFrame(v.c, frameData, []byte("done\r"))
	f.wait(id, "done")
}

func TestWhoMayAsk(t *testing.T) {
	f := begin(t)
	ask := func(token string) Answer {
		c, err := net.Dial("tcp", fmt.Sprintf("127.0.0.1:%d", f.a.Port))
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
		_ = send(c, Request{Token: token, Op: "ls"})
		var a Answer
		_ = json.NewDecoder(c).Decode(&a)
		return a
	}
	if a := ask(""); a.Error == "" {
		t.Error("no token was good enough")
	}
	if a := ask(f.a.Token + "x"); a.Error == "" {
		t.Error("a wrong token was good enough")
	}
	if a := ask(f.a.Token); a.Error != "" || a.Revision != apiRevision {
		t.Errorf("%+v", a)
	}
	for _, name := range []string{"state.json", "wei.sock"} {
		if i, err := os.Stat(filepath.Join(home(), name)); err != nil || i.Mode().Perm() != 0o600 {
			t.Errorf("%s: %v %v", name, i.Mode(), err)
		}
	}
}

func TestSessionMarksDontReachPanes(t *testing.T) {
	f := begin(t)
	a, err := call(Request{Op: "new", Type: "x", Cmd: []string{"/bin/sh", "-c", "env; exec cat"}})
	if err != nil {
		t.Fatal(err)
	}
	f.until("the environment is there", func() bool {
		s, _ := tmux("capture-pane", "-p", "-S", "-", "-t", "=wei:="+a.Pane)
		return strings.Contains(s, "WEI_PANE="+a.Pane)
	})
	s, _ := tmux("capture-pane", "-p", "-S", "-", "-t", "=wei:="+a.Pane)
	if strings.Contains(s, "WEIASSIST_") || strings.Contains(s, "TMUX") {
		t.Error(s)
	}
}
