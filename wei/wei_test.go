package main

import (
	"bufio"
	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"reflect"
	"slices"
	"strings"
	"syscall"
	"testing"
	"time"
)

// The test binary is also wei itself and a fake agent, by its first argument.
func TestMain(m *testing.M) {
	if len(os.Args) > 1 {
		switch os.Args[1] {
		case "serve", "keep", "run", "settle", "ask", "send", "reply", "spawn", "ls", "wait", "read", "close", "type", "sleep":
			main()
			return
		case "fake-agent":
			fakeAgent()
			return
		}
	}
	os.Exit(m.Run())
}

// fakeAgent asks whether the terminal knows the protocol, as Claude Code does, and reports only then. It takes pastes as
// one, as agents do. What it is told: a state to report; "exit N"; "stubborn"; "be X" (how to treat messages); "wei …" to run.
func fakeAgent() {
	stty := exec.Command("stty", "raw", "-echo")
	stty.Stdin = os.Stdin
	_ = stty.Run()
	in := bufio.NewReader(os.Stdin)
	fmt.Print("\x1b[?2004h\x1b]7501;?\x1b\\")
	got, _ := in.ReadString('\\')
	if !strings.Contains(got, "states=") {
		fmt.Print("no answer\r\n")
		return
	}
	say := func(s string) { fmt.Print(strings.ReplaceAll(s, "\n", "\r\n") + "\r\n") }
	state := func(s string) { fmt.Printf("\x1b]7501;state=%s\x07", s) }
	self, _ := os.Executable()
	wei := func(args ...string) {
		out, err := exec.Command(self, args...).CombinedOutput()
		say(fmt.Sprintf("%s> %s %v", args[0], out, err))
	}
	state("idle")
	say("ready")
	be, line, paste := "answers", []byte{}, false
	for {
		b, err := in.ReadByte()
		if err != nil {
			return
		}
		if b == 0x7f { // Backspace
			if r := []rune(string(line)); len(r) > 0 {
				line = []byte(string(r[:len(r)-1]))
			}
			continue
		}
		line = append(line, b)
		if bytes.HasSuffix(line, []byte("\x1b[200~")) {
			paste = true
		} else if bytes.HasSuffix(line, []byte("\x1b[201~")) {
			paste = false
		}
		if b != '\r' || paste {
			continue
		}
		l := strings.TrimSpace(strings.NewReplacer("\x1b[200~", "", "\x1b[201~", "", "\r", "\n").Replace(string(line)))
		line = line[:0]
		word, rest, _ := strings.Cut(l, " ")
		switch word {
		case "[message", "[answer":
			state("working")
			say("got: " + l)
			time.Sleep(100 * time.Millisecond)
			if strings.Contains(l, "wei reply") && (be == "answers" && !strings.Contains(l, "expects no answer") || be == "eager") {
				wei("reply", "answer to "+strings.Split(l, "\n")[1])
			} else if be == "slow" {
				time.Sleep(1500 * time.Millisecond)
				wei("reply", "late answer")
			}
			state("done")
		case "be":
			be = rest
			say("I am " + be)
		case "wei":
			state("working")
			wei(strings.Split(rest, "|")...)
			state("done")
		case "resumable": // as Claude Code, Codex and Pi, once there is a conversation
			body := fmt.Sprintf("pid=1:time=%d:argv=%s,%s,%s", time.Now().Unix(), base64.StdEncoding.EncodeToString([]byte("pi")), base64.StdEncoding.EncodeToString([]byte("--session")), base64.StdEncoding.EncodeToString([]byte(rest)))
			mac := sha256.Sum256([]byte(body + ":" + os.Getenv("OSC7577_TOKEN")))
			fmt.Printf("\x1b]7577;%s:mac=%s\x1b\\", body, hex.EncodeToString(mac[:]))
		case "stubborn": // as agy: the end of its terminal means nothing to it
			signal.Ignore(syscall.SIGHUP, syscall.SIGTERM)
			state("working:msg=" + base64.StdEncoding.EncodeToString([]byte(fmt.Sprint(os.Getpid()))))
			time.Sleep(time.Hour)
		case "exit":
			var n int
			fmt.Sscan(rest, &n)
			say(fmt.Sprintf("bye %d", n))
			os.Exit(n)
		default:
			state(l)
			say("now " + l)
		}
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
	t.Setenv("HOME", filepath.Join(dir, "home"))
	_ = os.Mkdir(filepath.Join(dir, "home"), 0o700)
	t.Setenv("WEIASSIST_SESSION", "s1") // must not reach the panes
	t.Cleanup(func() {
		_, _ = call(Request{Op: "stop"})
		_ = os.RemoveAll(dir)
	})
	a, err := start(false)
	if err != nil {
		t.Fatal(err)
	}
	return &fixture{t, a}
}

func (f *fixture) agent(name string) string {
	f.t.Helper()
	self, _ := os.Executable()
	a, err := call(Request{Op: "new", Type: "fake", Name: name, Dir: "~/work", Cmd: []string{self, "fake-agent"}})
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
	if a, _ := call(Request{Op: "new", Type: "fake", Dir: "~/work", Cmd: []string{"/no/such/program"}}); a.Pane == "" {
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
	a, err := start(false)
	if err != nil || a.Port != f.a.Port || a.Token != f.a.Token {
		t.Fatalf("%+v %v", a, err)
	}
	f.wait(id, "blocked") // the agent's runner says it again
	f.typed(id, "working")
	f.wait(id, "working")
}

// The app starts keep, and asks start --kept for the address.
func TestKeepRunsTheServerUntilNothingIsLeft(t *testing.T) {
	f := begin(t)
	id := f.agent("one")
	if _, err := call(Request{Op: "quit"}); err != nil {
		t.Fatal(err)
	}
	f.until("it is gone", func() bool { _, err := call(Request{Op: "hello"}); return err != nil })
	k := exec.Command(os.Args[0], "keep")
	if err := k.Start(); err != nil {
		t.Fatal(err)
	}
	ended := make(chan error, 1)
	go func() { ended <- k.Wait() }()
	a, err := start(true)
	if err != nil || a.Port != f.a.Port || a.Token != f.a.Token {
		t.Fatalf("%+v %v", a, err)
	}
	f.typed(id, "working")
	f.wait(id, "working")
	select {
	case err := <-ended:
		t.Fatalf("keep ended while the server runs: %v", err)
	case <-time.After(300 * time.Millisecond):
	}
	// One more finds the server running and has nothing to do.
	if err := exec.Command(os.Args[0], "keep").Run(); err != nil {
		t.Fatal(err)
	}
	if _, err := call(Request{Op: "stop"}); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-ended:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("keep stayed with nothing left to keep")
	}
}

func (f *fixture) message(id string) *Message { // the last one to a pane
	a, err := call(Request{Op: "ls"})
	if err != nil {
		f.t.Fatal(err)
	}
	for _, m := range slices.Backward(a.Messages) {
		if m.To == id {
			return &m
		}
	}
	return nil
}

func (f *fixture) shows(id, text string) {
	f.t.Helper()
	for end := time.Now().Add(6 * time.Second); time.Now().Before(end); time.Sleep(30 * time.Millisecond) {
		s, _ := tmuxRead(id, 200)
		if strings.Contains(strings.ReplaceAll(s, "\n", " "), text) {
			return
		}
	}
	s, _ := tmuxRead(id, 200)
	f.t.Fatalf("never shows %q; it shows:\n%s", text, s)
}

func TestOneAgentAsksAnother(t *testing.T) {
	f := begin(t)
	alice, bob := f.agent("alice"), f.agent("bob")
	f.typed(alice, "wei ask|bob|what is\u200b 2+2?")
	f.shows(bob, "got: [message from alice, another agent in this workspace, not from the user] what is 2+2?")
	f.shows(alice, "ask> answer to what is 2+2?")
	f.wait(bob, "done")
	if !f.pane(bob).Seen {
		t.Error("the end of work for another agent is shown to the user as news")
	}
	if m := f.message(bob); m.State != "answered" || m.FromName != "alice" || m.Answer != "answer to what is 2+2?" {
		t.Errorf("%+v", m)
	}
}

func TestAnAgentThatForgetsToAnswer(t *testing.T) {
	f := begin(t)
	alice, bob := f.agent("alice"), f.agent("bob")
	f.typed(bob, "be forgetful")
	f.shows(bob, "I am forgetful")
	f.typed(alice, "wei ask|bob|hello?")
	f.shows(alice, "bob finished without using wei reply")
	if m := f.message(bob); m.State != "ended" || !strings.Contains(m.Answer, "got: [message from alice") {
		t.Errorf("%+v", m)
	}
}

func TestANoteCanBeAnswered(t *testing.T) {
	f := begin(t)
	alice, bob := f.agent("alice"), f.agent("bob")
	f.typed(bob, "be eager")
	f.shows(bob, "I am eager")
	f.typed(alice, "wei send|bob|review this and tell me")
	f.shows(alice, "bob was told that you expect no answer")
	f.shows(alice, "got: [answer from bob, another agent in this workspace] answer to review this and tell me")
	if _, err := call(Request{Op: "reply", From: bob, Text: "once more"}); err == nil {
		t.Error("a note is answered twice")
	}
}

func TestWaitingGivesTheAnswer(t *testing.T) {
	f := begin(t)
	alice, bob := f.agent("alice"), f.agent("bob")
	f.typed(bob, "be eager")
	f.shows(bob, "I am eager")
	f.typed(alice, "wei wait|bob|--until|ended|--timeout|5")
	f.wait(alice, "working")
	if _, err := call(Request{Op: "send", From: alice, Pane: bob, Text: "review this"}); err != nil {
		t.Fatal(err)
	}
	f.shows(alice, "wait> [answer from bob, another agent in this workspace] answer to review this")
	if m := f.message(alice); m.Kind != "answer" || m.State != "delivered" {
		t.Errorf("%+v", m)
	}
}

func TestALateAnswerComesAsAMessage(t *testing.T) {
	f := begin(t)
	alice, bob := f.agent("alice"), f.agent("bob")
	f.typed(bob, "be slow")
	f.shows(bob, "I am slow")
	f.typed(alice, "wei ask|bob|hello?|--timeout|1")
	f.shows(alice, "bob has not answered yet")
	f.shows(alice, "got: [answer from bob, another agent in this workspace] late answer")
}

func TestMessagesWaitForTheUser(t *testing.T) {
	f := begin(t)
	bob := f.agent("bob")
	// A question of the agent's to the user: a message typed there could answer it.
	f.typed(bob, "blocked:kind=permission")
	f.wait(bob, "blocked")
	if a, err := call(Request{Op: "send", Pane: "bob", Text: "yes"}); err != nil || !strings.Contains(a.Text, "waiting for the user") {
		t.Fatal(a.Text, err)
	}
	time.Sleep(700 * time.Millisecond)
	if p := f.pane(bob); p.Queued != 1 || p.State != "blocked" {
		t.Fatalf("%+v", p)
	}
	// Answered; but now the user is in the middle of typing.
	v := f.watch(bob, 80, 24)
	v.sees(t, "ready")
	_ = writeFrame(v.c, frameData, []byte("work"))
	f.until("typing is seen", func() bool { return f.pane(bob).Typing })
	f.typed(bob, "ing") // makes it "working"
	f.wait(bob, "working")
	_ = writeFrame(v.c, frameData, []byte("xé\x7f\x7f")) // typed, and taken back
	f.until("nothing is typed", func() bool { return !f.pane(bob).Typing })
	_ = writeFrame(v.c, frameData, []byte("don"))
	f.until("typing is seen", func() bool { return f.pane(bob).Typing })
	if f.pane(bob).Queued != 1 {
		t.Error("delivered while the user was typing")
	}
	_ = writeFrame(v.c, frameData, []byte("e\r"))
	f.shows(bob, "now done")
	f.until("it is delivered", func() bool { return f.pane(bob).Queued == 0 })
	f.shows(bob, "now yes") // from the user, so as it is
}

// A command like /model opens a menu, which agents don't report: a message there would choose something.
func TestMessagesWaitForAMenu(t *testing.T) {
	t.Setenv("WEI_MENU_SECONDS", "2")
	f := begin(t)
	bob := f.agent("bob")
	v := f.watch(bob, 80, 24)
	v.sees(t, "ready")
	keys := func(s string) { _ = writeFrame(v.c, frameData, []byte(s)) }
	held := func() {
		t.Helper()
		if a, err := call(Request{Op: "send", Pane: "bob", Text: "done"}); err != nil || !strings.Contains(a.Text, "in a menu") {
			t.Fatal(a.Text, err)
		}
	}
	f.typed(bob, "idle")
	f.wait(bob, "idle")

	keys("\x1b[200~/model\x1b[201~") // as the app's message box does it
	keys("\r")
	f.until("the menu is seen", func() bool { return f.pane(bob).Menu })
	held()
	for i := 0; i < 5; i++ { // every key, arrows too, is a sign that the user is still there
		time.Sleep(600 * time.Millisecond)
		keys("\x1b[B")
	}
	keys("\r") // chosen; there may be another one behind it
	if p := f.pane(bob); p.Queued != 1 || !p.Menu {
		t.Fatalf("delivered into the menu: %+v", p)
	}
	f.until("it is delivered once the keys rest", func() bool { return f.pane(bob).Queued == 0 })

	f.wait(bob, "done")
	keys("/review\r")
	f.until("the menu is seen", func() bool { return f.pane(bob).Menu })
	held()
	f.typed(bob, "working") // no menu: the agent went to work
	f.until("the menu is over", func() bool { return !f.pane(bob).Menu })
	f.typed(bob, "done")
	f.until("it is delivered", func() bool { return f.pane(bob).Queued == 0 })
}

func TestAMessageCantPressKeys(t *testing.T) {
	f := begin(t)
	bob := f.agent("bob")
	_, _ = call(Request{Op: "send", Pane: "bob", Text: "[message x\x1b[201~\rexit 5\r\n--timeout"})
	f.shows(bob, "got: [message x[201~exit 5 --timeout")
	if f.pane(bob).Exited {
		t.Error("it got out of the paste")
	}
}

func TestSpawningAndItsLimits(t *testing.T) {
	f := begin(t)
	alice := f.agent("alice")
	self, _ := os.Executable()
	spawn := func(from, name string) (Answer, error) {
		return call(Request{Op: "new", From: from, Type: "fake", Name: name, Cmd: []string{self, "fake-agent"}})
	}
	a, err := spawn(alice, "bob")
	if err != nil {
		t.Fatal(err)
	}
	bob := f.pane(a.Pane)
	if bob.Parent != alice || bob.Workspace != f.pane(alice).Workspace || bob.Dir != f.pane(alice).Dir || bob.Tab == f.pane(alice).Tab {
		t.Errorf("%+v", bob)
	}
	// The task is asked at once, and delivered when the agent is ready.
	if _, err := call(Request{Op: "ask", From: alice, Pane: "bob", Text: "your task"}); err != nil {
		t.Fatal(err)
	}
	f.shows(alice, "got: [answer from bob, another agent in this workspace] answer to your task")
	if _, err := spawn(bob.ID, "carol"); err == nil {
		t.Error("a started agent started another")
	}
	if _, err := call(Request{Op: "close", From: bob.ID, Pane: "alice"}); err == nil {
		t.Error("an agent ended one it didn't start")
	}
	for i := 0; i < maxAgents-2; i++ {
		if _, err := spawn(alice, "more"); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := spawn(alice, "toomany"); err == nil {
		t.Error("no limit")
	}
	f.agent("mine") // the user's own aren't limited
	if _, err := call(Request{Op: "close", From: alice, Pane: "bob"}); err != nil {
		t.Error(err)
	}
}

func TestAgentsCantTalkForever(t *testing.T) {
	f := begin(t)
	alice, bob := f.agent("alice"), f.agent("bob")
	for i := 0; i < maxBetween; i++ {
		if _, err := call(Request{Op: "send", From: []string{alice, bob}[i%2], Pane: []string{bob, alice}[i%2], Text: "hi"}); err != nil {
			t.Fatal(i, err)
		}
	}
	if _, err := call(Request{Op: "send", From: alice, Pane: bob, Text: "hi"}); err == nil {
		t.Fatal("no limit")
	}
	v := f.watch(alice, 80, 24) // the user says something to one of them
	_ = writeFrame(v.c, frameData, []byte("done\r"))
	f.until("they may again", func() bool {
		_, err := call(Request{Op: "send", From: alice, Pane: bob, Text: "hi"})
		return err == nil
	})
}

func TestAskingThePhone(t *testing.T) {
	f := begin(t)
	alice := f.agent("alice")
	f.typed(alice, "wei ask|phone|open Settings")
	f.shows(alice, "WeiAssist has to be open")
	a, _ := call(Request{Op: "hello"})
	c, err := net.Dial("tcp", fmt.Sprintf("127.0.0.1:%d", a.Port))
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	b, _ := os.ReadFile(filepath.Join(home(), "state.json"))
	var st saved
	_ = json.Unmarshal(b, &st)
	_ = send(c, Request{Op: "events", Token: st.Token, Phone: true})
	f.until("the phone is there", func() bool { a, _ := call(Request{Op: "ls"}); return a.Phone })
	f.typed(alice, "wei ask|phone|open Settings")
	f.until("it is asked", func() bool { return f.message("phone") != nil })
	m := f.message("phone")
	if m.State != "queued" || m.FromName != "alice" {
		t.Errorf("%+v", m)
	}
	if _, err := call(Request{Op: "phone-answer", Message: m.ID, Text: "x"}); err == nil {
		t.Error("answered before it was taken")
	}
	for _, q := range []Request{{Op: "phone-take", Message: m.ID}, {Op: "phone-answer", Message: m.ID, Text: "Android 12"}} {
		if _, err := call(q); err != nil {
			t.Fatal(q.Op, err)
		}
	}
	f.shows(alice, "ask> Android 12")
	if _, err := call(Request{Op: "phone-answer", Message: m.ID, Text: "again"}); err == nil {
		t.Error("answered twice")
	}
	// Later than she waits: as a message. And without the app there is no phone.
	f.typed(alice, "wei ask|phone|slowly|--timeout|1")
	f.shows(alice, "Its answer will come to you as a message")
	m = f.message("phone")
	_, _ = call(Request{Op: "phone-take", Message: m.ID})
	_, _ = call(Request{Op: "phone-answer", Message: m.ID, Text: "done late"})
	f.shows(alice, "got: [answer from the phone's assistant] done late")
	_ = c.Close()
	f.until("the phone is gone", func() bool { a, _ := call(Request{Op: "ls"}); return !a.Phone })
}

// phoneApp connects as WeiAssist does to do what agents do on the phone.
func (f *fixture) phoneApp(tools string) (net.Conn, *json.Decoder) {
	f.t.Helper()
	b, _ := os.ReadFile(filepath.Join(home(), "state.json"))
	var st saved
	_ = json.Unmarshal(b, &st)
	c, err := net.Dial("tcp", fmt.Sprintf("127.0.0.1:%d", st.Port))
	if err != nil {
		f.t.Fatal(err)
	}
	f.t.Cleanup(func() { c.Close() })
	_ = c.SetReadDeadline(time.Now().Add(20 * time.Second))
	_ = send(c, Request{Op: "phone-serve", Token: st.Token, Tools: json.RawMessage(tools)})
	d := json.NewDecoder(c)
	var a Answer
	if err := d.Decode(&a); err != nil || a.Error != "" {
		f.t.Fatal(err, a.Error)
	}
	return c, d
}

func TestAgentsUseThePhoneThemselves(t *testing.T) {
	f := begin(t)
	alice := f.agent("alice")
	in, agent := io.Pipe()
	out, server := io.Pipe()
	ended := make(chan error, 1)
	go func() { ended <- mcp(alice, in, server); _ = server.Close() }()
	said := json.NewDecoder(out)
	type reply struct {
		ID     int    `json:"id"`
		Method string `json:"method"`
		Result struct {
			Tools        []struct{ Name string } `json:"tools"`
			Instructions string                  `json:"instructions"`
			IsError      bool                    `json:"isError"`
			Content      []struct{ Text string } `json:"content"`
		} `json:"result"`
		Error *struct{ Code int } `json:"error"`
	}
	next := func() (r reply) {
		t.Helper()
		if err := said.Decode(&r); err != nil {
			t.Fatal(err)
		}
		return
	}
	say := func(m string) { fmt.Fprintln(agent, m) }
	say(`{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}`)
	if r := next(); r.ID != 1 || !strings.Contains(r.Result.Instructions, "native_steps") {
		t.Errorf("%+v", r)
	}
	say(`{"jsonrpc":"2.0","method":"notifications/initialized"}`)
	// Not allowed yet: no tools, and a call says how it can be. Once it is, the agent is told to look again.
	say(`{"jsonrpc":"2.0","id":2,"method":"tools/list"}`)
	if r := next(); r.ID != 2 || len(r.Result.Tools) != 0 {
		t.Errorf("%+v", r)
	}
	tap := func(id int) {
		say(fmt.Sprintf(`{"jsonrpc":"2.0","id":%d,"method":"tools/call","params":{"name":"native_tap","arguments":{"id":7}}}`, id))
	}
	tap(3)
	if r := next(); !r.Result.IsError || !strings.Contains(r.Result.Content[0].Text, "Let agents use the phone") {
		t.Errorf("%+v", r)
	}
	c, app := f.phoneApp(`[{"name":"native_tap"}]`)
	if r := next(); r.Method != "notifications/tools/list_changed" {
		t.Errorf("%+v", r)
	}
	say(`{"jsonrpc":"2.0","id":4,"method":"tools/list"}`)
	if r := next(); len(r.Result.Tools) != 1 || r.Result.Tools[0].Name != "native_tap" {
		t.Errorf("%+v", r)
	}
	heard := func() (m phoneCall) {
		t.Helper()
		if err := app.Decode(&m); err != nil {
			t.Fatal(err)
		}
		return
	}
	// Two at once, answered the other way round, one with a picture's worth of text.
	tap(5)
	five := heard()
	tap(6)
	six := heard()
	if five.Pane != alice || five.Name != "native_tap" || string(five.Args) != `{"id":7}` {
		t.Errorf("%+v", five)
	}
	big := strings.Repeat("x", 600<<10)
	fmt.Fprintf(c, `{"id":%d,"result":{"content":[{"text":"%s"}]}}`+"\n", six.ID, big)
	if r := next(); r.ID != 6 || r.Result.Content[0].Text != big {
		t.Error(r.ID, r.Error)
	}
	fmt.Fprintf(c, `{"id":%d,"result":{"content":[{"text":"tapped"}]}}`+"\n", five.ID)
	if r := next(); r.ID != 5 || r.Result.Content[0].Text != "tapped" {
		t.Errorf("%+v", r)
	}
	// The agent gives up on one: the app hears it.
	tap(7)
	seven := heard()
	say(`{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":7}}`)
	if m := heard(); m.ID != seven.ID || !m.Cancel {
		t.Errorf("%+v", m)
	}
	if r := next(); r.ID != 7 || !r.Result.IsError {
		t.Errorf("%+v", r)
	}
	// The app goes in the middle of one: whether it was done is not known, and it isn't done again.
	tap(8)
	heard()
	_ = c.Close()
	if r := next(); r.ID != 8 || !strings.Contains(r.Result.Content[0].Text, "not known") {
		t.Errorf("%+v", r)
	}
	// Only a pane's agent can.
	f.phoneApp(`[{"name":"native_tap"}]`)
	if _, err := call(Request{Op: "phone-call", From: "nobody", Name: "native_tap"}); err == nil {
		t.Error("a stranger used the phone")
	}
	_ = agent.Close()
	if err := <-ended; err != nil {
		t.Error(err)
	}
}

func TestWaitingForEachOtherIsRefused(t *testing.T) {
	f := begin(t)
	alice, bob := f.agent("alice"), f.agent("bob")
	f.typed(bob, "be slow")
	f.shows(bob, "I am slow")
	go call(Request{Op: "ask", From: alice, Pane: bob, Text: "you?", Wait: 5})
	f.until("bob has it", func() bool { m := f.message(bob); return m != nil && m.State == "delivered" })
	if _, err := call(Request{Op: "ask", From: bob, Pane: alice, Text: "no, you?", Wait: 5}); err == nil || !strings.Contains(err.Error(), "wei reply") {
		t.Error(err)
	}
}

func TestTheAskerHearsOfAnEnd(t *testing.T) {
	f := begin(t)
	alice, bob := f.agent("alice"), f.agent("bob")
	f.typed(bob, "working")
	f.wait(bob, "working")
	f.typed(alice, "wei ask|bob|hello?")
	f.until("it is queued", func() bool { return f.pane(bob).Queued == 1 })
	if _, err := call(Request{Op: "close", Pane: bob}); err != nil {
		t.Fatal(err)
	}
	f.shows(alice, "bob has ended without answering")
}

func TestWorkspacesAndTabs(t *testing.T) {
	f := begin(t)
	self, _ := os.Executable()
	dir := filepath.Join(home(), "project")
	w, err := call(Request{Op: "workspace", Dir: dir})
	if err != nil {
		t.Fatal(err)
	}
	open := func(q Request) *Pane {
		t.Helper()
		q.Op, q.Type, q.Cmd = "new", "fake", []string{self, "fake-agent"}
		a, err := call(q)
		if err != nil {
			t.Fatal(err)
		}
		return f.pane(a.Pane)
	}
	one := open(Request{Workspace: w.Workspace, Name: "one"})
	two := open(Request{Workspace: w.Workspace, Name: "two", Tab: "one"})
	inside := open(Request{Dir: dir + "/sub"})
	elsewhere := open(Request{Dir: "/usr"})
	if one.Dir != dir || one.Tab != two.Tab || inside.Workspace != w.Workspace || inside.Tab == one.Tab || elsewhere.Workspace == w.Workspace {
		t.Errorf("%+v %+v %+v %+v", one, two, inside, elsewhere)
	}
	if a, b := open(Request{Dir: "~/a"}), open(Request{Dir: "~/b"}); a.Workspace == b.Workspace {
		t.Error("projects in the home folder got no workspace of their own")
	}
	if _, err := call(Request{Op: "move", Pane: two.ID}); err != nil || f.pane(two.ID).Tab == one.Tab {
		t.Error("still together", err)
	}
	if _, err := call(Request{Op: "move", Pane: elsewhere.ID, Tab: one.Tab}); err == nil {
		t.Error("into another workspace's tab")
	}
	if _, err := call(Request{Op: "workspace-close", Workspace: w.Workspace}); err != nil {
		t.Fatal(err)
	}
	a, _ := call(Request{Op: "ls"})
	if len(a.Panes) != 3 || len(a.Workspaces) != 3 || !fileExists(dir) {
		t.Errorf("%+v", a)
	}
}

func TestHomeIsNoWorkspace(t *testing.T) {
	begin(t)
	h := os.Getenv("HOME")
	if err := os.Symlink(h, filepath.Join(h, "link")); err != nil {
		t.Fatal(err)
	}
	for _, dir := range []string{"", "~", "~/", "~/.", "~/x/..", h, h + "/", filepath.Dir(h), "/", "~/link"} {
		if _, err := call(Request{Op: "new", Type: "fake", Dir: dir, Cmd: []string{"/bin/cat"}}); err == nil || !strings.Contains(err.Error(), "home folder") {
			t.Errorf("a pane in %q: %v", dir, err)
		}
		if _, err := call(Request{Op: "workspace", Dir: dir}); err == nil || !strings.Contains(err.Error(), "home folder") {
			t.Errorf("a workspace of %q: %v", dir, err)
		}
	}
	if a, _ := call(Request{Op: "ls"}); len(a.Workspaces) != 0 {
		t.Errorf("%+v", a.Workspaces)
	}
}

func TestDeletingAWorkspacesFiles(t *testing.T) {
	f := begin(t)
	h := os.Getenv("HOME")
	put := func(path string) string {
		t.Helper()
		path = filepath.Join(h, path)
		if err := errors.Join(os.MkdirAll(filepath.Dir(path), 0o700), os.WriteFile(path, []byte("x"), 0o600)); err != nil {
			t.Fatal(err)
		}
		return path
	}
	workspace := func(dir string) string {
		t.Helper()
		a, err := call(Request{Op: "workspace", Dir: dir})
		if err != nil {
			t.Fatal(err)
		}
		return a.Workspace
	}
	remove := func(id string) error {
		_, err := call(Request{Op: "workspace-close", Workspace: id, Files: true})
		return err
	}

	// Its files go, also when something runs there and with folders that can't be written to; what a link points at stays.
	put("app/src/main.go")
	put("app/cache/mod/x")
	precious := put("precious/photo")
	if err := errors.Join(os.Symlink(filepath.Dir(precious), filepath.Join(h, "app/link")), os.Chmod(filepath.Join(h, "app/cache/mod"), 0o500)); err != nil {
		t.Fatal(err)
	}
	app := workspace("~/app")
	a, err := call(Request{Op: "new", Workspace: app, Type: "x", Cmd: []string{"/bin/sh", "-c", "while :; do echo x > late; sleep 0.01; done"}})
	if err != nil {
		t.Fatal(err)
	}
	f.until("it writes", func() bool { return fileExists(filepath.Join(h, "app/late")) })
	if _, err := call(Request{Op: "workspace-close", Workspace: app, Files: true, From: a.Pane}); err == nil || f.pane(a.Pane) == nil {
		t.Error("a pane deleted files", err)
	}
	if err := remove(app); err != nil {
		t.Fatal(err)
	}
	if fileExists(filepath.Join(h, "app")) || f.pane(a.Pane) != nil {
		t.Error("it is still there")
	}
	f.until("the trash is empty", func() bool { left, _ := os.ReadDir(trash()); return len(left) == 0 })
	if !fileExists(precious) {
		t.Fatal("it followed a link")
	}

	// What it must refuse, and then nothing has ended.
	for _, file := range []string{"sessions/s1/notes", ".config/x", "whole/part/x", "used/x"} {
		put(file)
	}
	outside := filepath.Join(home(), "outside")
	if err := errors.Join(os.Mkdir(outside, 0o700), os.Symlink(outside, filepath.Join(h, "away"))); err != nil {
		t.Fatal(err)
	}
	var checks []func()
	for dir, why := range map[string]string{
		outside: keepsPlace, "~/away": keepsPlace, "~/sessions": keepsPlace, "~/.config": keepsPlace,
		"~/whole": keepsShared, "~/whole/part": keepsShared, "~/used": keepsShared, "~/free": "",
	} {
		id := workspace(dir)
		if dir == "~/used" { // by a pane of another one
			if _, err := call(Request{Op: "new", Workspace: workspace("~/user"), Dir: dir, Type: "x", Cmd: []string{"/bin/cat"}}); err != nil {
				t.Fatal(err)
			}
		}
		checks = append(checks, func() {
			a, _ := call(Request{Op: "ls"})
			i := slices.IndexFunc(a.Workspaces, func(w Workspace) bool { return w.ID == id })
			if i < 0 || a.Workspaces[i].Keeps != why {
				t.Errorf("%s: %+v, not %q", dir, a.Workspaces, why)
				return
			}
			if why == "" {
				return
			}
			if err := remove(id); err == nil {
				t.Errorf("%s was deleted", dir)
			}
			if a, _ := call(Request{Op: "ls"}); !slices.ContainsFunc(a.Workspaces, func(w Workspace) bool { return w.ID == id }) {
				t.Errorf("%s was refused, and closed all the same", dir)
			}
		})
	}
	for _, check := range checks { // once all of them are there
		check()
	}
}

func TestADeletedFolderThatIsGoneIsFine(t *testing.T) {
	begin(t)
	w, err := call(Request{Op: "workspace", Dir: "~/gone"})
	if err != nil {
		t.Fatal(err)
	}
	_ = os.Remove(filepath.Join(os.Getenv("HOME"), "gone"))
	if _, err := call(Request{Op: "workspace-close", Workspace: w.Workspace, Files: true}); err != nil {
		t.Error(err)
	}
	if a, _ := call(Request{Op: "ls"}); len(a.Workspaces) != 0 {
		t.Error("it is still listed")
	}
}

func TestStartingAgainAfterTermuxEnded(t *testing.T) {
	f := begin(t)
	id := f.agent("one")
	_, _ = tmux("kill-server")
	f.until("it is stopped", func() bool { return f.pane(id).Stopped })
	if _, err := call(Request{Op: "again", Pane: id}); err != nil {
		t.Fatal(err)
	}
	f.wait(id, "idle")
	f.typed(id, "exit 4")
	f.until("it failed", func() bool { return f.pane(id).Exited })
	if _, err := call(Request{Op: "again", Pane: id}); err != nil {
		t.Fatal(err)
	}
	f.wait(id, "idle")
	if _, err := call(Request{Op: "again", Pane: id}); err == nil {
		t.Error("two of it")
	}
}

func TestResumeIsTheProgramsOwnWord(t *testing.T) {
	now := time.Now()
	report := func(at time.Time, rest string, argv ...string) string {
		for i := range argv {
			argv[i] = base64.StdEncoding.EncodeToString([]byte(argv[i]))
		}
		body := fmt.Sprintf("pid=1:time=%d:%s%s", at.Unix(), rest, strings.Join(argv, ","))
		mac := sha256.Sum256([]byte(body + ":secret"))
		return "7577;" + body + ":mac=" + hex.EncodeToString(mac[:])
	}
	good := report(now, "argv=", "claude", "--resume", "abc")
	if got, _, ok := parseResume(good, "secret", now); !ok || !slices.Equal(got, []string{"claude", "--resume", "abc"}) {
		t.Error(got, ok)
	}
	if got, _, ok := parseResume(report(now, "clear=1"), "secret", now); !ok || got == nil || len(got) != 0 {
		t.Error("clear", got, ok)
	}
	for what, osc := range map[string]string{
		"old": report(now.Add(-time.Hour), "argv=", "claude"), "changed": strings.Replace(good, "pid=1", "pid=2", 1), "a control character": report(now, "argv=", "a\nb"),
		"twice": report(now, "argv=YQ==:argv=", "b"), "another": "7501;state=done",
	} {
		if _, _, ok := parseResume(osc, "secret", now); ok {
			t.Error("taken:", what)
		}
	}
	if _, _, ok := parseResume(good, "other", now); ok {
		t.Error("anyone could say it")
	}
}

func TestTheListKnowsHowToContinue(t *testing.T) {
	f := begin(t)
	self, _ := os.Executable()
	a, err := call(Request{Op: "new", Type: "pi", Name: "pia", Dir: "~/work", Cmd: []string{self, "fake-agent"}})
	if err != nil {
		t.Fatal(err)
	}
	f.wait(a.Pane, "idle")
	f.typed(a.Pane, "resumable 01a2-b3")
	f.until("it is listed", func() bool { return slices.Equal(f.pane(a.Pane).Resume, []string{"--session", "01a2-b3"}) })
}

func TestConversationsAreKnownByTheirFiles(t *testing.T) {
	const id = "01a2a92b-bbc5-7f52-993b-497e80fab3d4"
	for path, want := range map[string]string{
		"/h/.codex/sessions/2026/12/24/rollout-2026-12-24T17-49-05-" + id + ".jsonl": "codex resume " + id,
		"/h/.codex/thread-writer-locks/" + id + ".lock":                              "",
		"/h/.gemini/antigravity-cli/conversations/" + id + ".db":                     "agy --conversation " + id,
		"/h/.gemini/antigravity-cli/conversations/" + id + ".db-wal":                 "",
	} {
		if got := strings.Join(conversationOf(path), " "); got != want {
			t.Error(path, got)
		}
	}
}

func TestOnlyTheConversationComesBack(t *testing.T) {
	for _, c := range []struct {
		kind string
		argv []string
		want []string
	}{
		{"claude", []string{"/x/claude", "--dangerously-skip-permissions", "--resume", "1-2"}, []string{"--resume", "1-2"}},
		{"codex", []string{"codex", "resume", "01a2"}, []string{"resume", "01a2"}},
		{"pi", []string{"node", "/x/cli.js", "--session", "/s/a.jsonl"}, []string{"--session", "/s/a.jsonl"}},
		{"claude", []string{"claude", "--resume", "--dangerously-skip-permissions"}, nil},
		{"claude", []string{"claude", "--resume"}, nil},
		{"shell", []string{"bash", "resume", "x"}, nil},
	} {
		if got := resumeArgs(c.kind, c.argv); !slices.Equal(got, c.want) {
			t.Errorf("%v: %v", c.argv, got)
		}
	}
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
	a, err := call(Request{Op: "new", Type: "x", Dir: "~/work", Cmd: []string{"/bin/sh", "-c", "env; exec cat"}})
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

// Codex starts with full access and says so, unless the user's own settings say how it may work.
func TestCodexAccess(t *testing.T) {
	bash, err := exec.LookPath("bash")
	if err != nil {
		t.Skip("no bash")
	}
	h := t.TempDir()
	for name, text := range map[string]string{
		"agent.sh":  string(agentScript),
		"bin/proot": "#!/bin/sh\nprintf '<%s>\\n' \"$@\"\n", // shows how Codex would be started
		"npm/codex/x/aarch64-unknown-linux-musl/bin/codex": "",
	} {
		f := filepath.Join(h, name)
		if err := errors.Join(os.MkdirAll(filepath.Dir(f), 0o700), os.WriteFile(f, []byte(text), 0o700)); err != nil {
			t.Fatal(err)
		}
	}
	start := func(config string) string {
		if err := os.WriteFile(filepath.Join(h, "config.toml"), []byte(config), 0o600); err != nil {
			t.Fatal(err)
		}
		c := exec.Command(bash, filepath.Join(h, "agent.sh"), "codex", "resume", "01a2")
		c.Env = append(os.Environ(), "WEI_HOME="+h, "CODEX_HOME="+h, "WEI_INSIDE=", "WEI_HINT_SECONDS=0")
		out, err := c.CombinedOutput()
		if err != nil {
			t.Fatalf("%v\n%s", err, out)
		}
		return string(out)
	}
	const full, never, ask, hint = `<sandbox_mode="danger-full-access">`, `<approval_policy="never">`, `<approval_policy="on-request">`, "Codex has full access"
	for config, want := range map[string][2][]string{
		"":                                     {{full, never, hint}, {ask, "bubblewrap"}},
		"model = \"x\"\n# approval_policy = 1": {{full, never, hint}, {ask, "bubblewrap"}},
		`sandbox_mode = "workspace-write"`:     {{ask, `<approvals_reviewer="user">`, "bubblewrap"}, {full, never, hint}},
		`approval_policy = "untrusted"`:        {{`<approvals_reviewer="user">`, "bubblewrap"}, {full, never, ask, hint}},
	} {
		out := start(config)
		for _, s := range append(want[0], "Run `wei guide` before", "<resume>\n<01a2>\n") {
			if !strings.Contains(out, s) {
				t.Errorf("config %q: no %s in\n%s", config, s, out)
			}
		}
		for _, s := range want[1] {
			if strings.Contains(out, s) {
				t.Errorf("config %q: %s in\n%s", config, s, out)
			}
		}
	}
}

// resumable is an agent that has worked and can go on with its conversation.
func (f *fixture) resumable(name string) string {
	f.t.Helper()
	self, _ := os.Executable()
	a, err := call(Request{Op: "new", Type: "pi", Name: name, Dir: "~/work", Cmd: []string{self, "fake-agent"}})
	if err != nil {
		f.t.Fatal(err)
	}
	f.wait(a.Pane, "idle")
	f.typed(a.Pane, "resumable "+name+"-1")
	f.until("it is listed", func() bool { return len(f.pane(a.Pane).Resume) > 0 })
	return a.Pane
}

func windows() int { m, _ := tmuxWindows(); return len(m) }

func TestAFinishedAgentSleepsAndAMessageWakesIt(t *testing.T) {
	t.Setenv("WEI_SLEEP_SECONDS", "1")
	f := begin(t)
	bob := f.resumable("bob")
	f.typed(bob, "working")
	f.wait(bob, "working")
	time.Sleep(1600 * time.Millisecond)
	if f.pane(bob).Asleep {
		t.Fatal("it was working")
	}
	f.typed(bob, "done")
	f.until("it sleeps", func() bool { return f.pane(bob).Asleep })
	p := f.pane(bob)
	if p.State != "done" || p.Seen || p.Stopped || p.Exited || !slices.Equal(p.Resume, []string{"--session", "bob-1"}) {
		t.Errorf("%+v", p)
	}
	f.until("its program is gone", func() bool { return windows() == 0 })
	if a, err := call(Request{Op: "read", Pane: bob, Lines: 1}); err != nil || a.Text != "now done" {
		t.Error(a.Text, err)
	}
	if a, err := call(Request{Op: "wait", Pane: bob, Until: []string{"done"}, Wait: 1}); err != nil || a.Text != "done" {
		t.Error(a.Text, err)
	}
	// Asked, it wakes, answers, and sleeps again; and that is no news for the user.
	a, err := call(Request{Op: "ask", Pane: bob, Text: "[message x\nhello\nwei reply", Wait: 8})
	if err != nil || a.Text != "answer to hello" {
		t.Fatal(a.Text, err)
	}
	f.until("it sleeps again", func() bool { return f.pane(bob).Asleep })
}

func TestOpeningWakes(t *testing.T) {
	f := begin(t)
	bob := f.resumable("bob")
	f.typed(bob, "done")
	f.wait(bob, "done")
	if _, err := call(Request{Op: "sleep", Pane: bob}); err != nil {
		t.Fatal(err)
	}
	v := f.watch(bob, 80, 24)
	v.sees(t, "ready")
	f.wait(bob, "idle")
	if p := f.pane(bob); p.Asleep || p.Waking || !p.Seen {
		t.Errorf("%+v", p)
	}
}

func TestWhoStaysAwake(t *testing.T) {
	t.Setenv("WEI_SLEEP_SECONDS", "1")
	f := begin(t)
	kept, seen, asking, plain, slow := f.resumable("kept"), f.resumable("seen"), f.resumable("asking"), f.agent("plain"), f.agent("slow")
	if _, err := call(Request{Op: "awake", Pane: kept, On: true}); err != nil {
		t.Fatal(err)
	}
	f.watch(seen, 80, 24).sees(t, "ready")
	f.typed(slow, "working")
	f.wait(slow, "working")
	if _, err := call(Request{Op: "ask", From: asking, Pane: slow, Text: "?"}); err != nil {
		t.Fatal(err)
	}
	time.Sleep(2500 * time.Millisecond)
	for id, why := range map[string]string{kept: "the user wants it awake", seen: "the user looks at it", asking: "it waits for an answer", plain: "nobody knows how it goes on"} {
		if f.pane(id).Asleep {
			t.Error("asleep, though", why)
		}
	}
	for id, ok := range map[string]bool{slow: false, plain: false, asking: true} {
		if _, err := call(Request{Op: "sleep", Pane: id}); (err == nil) != ok {
			t.Error(f.pane(id), err)
		}
	}
	if _, err := call(Request{Op: "awake", Pane: kept}); err != nil {
		t.Fatal(err)
	}
	f.until("it sleeps after all", func() bool { return f.pane(kept).Asleep })
}

func TestSleepingOutlivesTheServer(t *testing.T) {
	f := begin(t)
	bob := f.resumable("bob")
	f.typed(bob, "done")
	f.wait(bob, "done")
	if _, err := call(Request{Op: "sleep", Pane: bob}); err != nil {
		t.Fatal(err)
	}
	_, _ = call(Request{Op: "quit"})
	f.until("the old one is gone", func() bool { _, err := call(Request{Op: "hello"}); return err != nil })
	f.until("a new server", func() bool { _, err := start(false); return err == nil })
	if p := f.pane(bob); !p.Asleep || p.State != "done" || p.Stopped {
		t.Fatalf("%+v", p)
	}
	if _, err := call(Request{Op: "again", Pane: bob}); err != nil {
		t.Fatal(err)
	}
	f.wait(bob, "idle")
}

func TestStrangers(t *testing.T) {
	own := []string{"claude --resume 1", "proot x"}
	if got := strangers(own, []string{"proot x", "claude --resume 1", "claude --resume 1"}); got != nil {
		t.Error(got)
	}
	if got := strangers([]string{"/x/codex/bin/codex -c a", "/usr/bin/node pi"}, []string{"/x/codex/bin/codex-host", "/usr/bin/python3 -m http.server"}); !slices.Equal(got, []string{"/usr/bin/python3 -m http.server"}) {
		t.Error(got)
	}
	if got := strangers(own, []string{"claude --resume 1", "node server.js"}); !slices.Equal(got, []string{"node server.js"}) {
		t.Error(got)
	}
	for p, want := range map[*Pane]bool{{Fresh: true}: false, {}: true, {ID: "none", Own: []string{"?"}}: false} {
		if (p.leftRunning() != "") != want {
			t.Errorf("%+v", p)
		}
	}
}
