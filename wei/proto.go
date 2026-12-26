package main

import (
	"bufio"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"net"
	"os"
	"path/filepath"
	"time"
)

// apiRevision goes up when a request or answer changes. The app and wei are updated separately.
const apiRevision = 5

// Request is the first line of every connection, as JSON. Over TCP it carries the token.
type Request struct {
	Token  string   `json:"token,omitempty"`
	Op     string   `json:"op"`
	Pane   string   `json:"pane,omitempty"`
	Type   string   `json:"type,omitempty"`
	Name   string   `json:"name,omitempty"`
	Dir    string   `json:"dir,omitempty"`
	Cmd    []string `json:"cmd,omitempty"`
	Cols   int      `json:"cols,omitempty"`
	Rows   int      `json:"rows,omitempty"`
	Status *Status  `json:"status,omitempty"`

	From      string   `json:"from,omitempty"` // the pane that asks for this; empty: the user
	Text      string   `json:"text,omitempty"`
	Workspace string   `json:"workspace,omitempty"`
	Tab       string   `json:"tab,omitempty"`   // open beside the panes of this tab
	Lines     int      `json:"lines,omitempty"` // to read
	Wait      int      `json:"wait,omitempty"`  // seconds
	Until     []string `json:"until,omitempty"` // states to wait for
	Resume    []string `json:"resume,omitempty"`
	Phone     bool     `json:"phone,omitempty"`   // with "events": this app takes what agents ask the phone
	Message   int      `json:"message,omitempty"` // one of those
	On        bool     `json:"on,omitempty"`      // with "awake"
	Files     bool     `json:"files,omitempty"`   // with "workspace-close": delete its folder too

	Tools json.RawMessage `json:"tools,omitempty"` // with "phone-serve": the phone's tools, as MCP lists them
	Args  json.RawMessage `json:"args,omitempty"`  // with "phone-call": for the tool called Name
}

// Workspace is a project: a folder and the panes that work in it.
type Workspace struct {
	ID   string `json:"id"`
	Name string `json:"name"`
	Dir  string `json:"dir"`
	// In a snapshot: why its folder can't be deleted with it (keepsPlace…); empty: it can.
	Keeps string `json:"keeps,omitempty"`
}

// Pane is one terminal. ID never changes. Panes with the same Tab are shown together.
type Pane struct {
	ID        string   `json:"id"`
	Name      string   `json:"name"`
	Type      string   `json:"type"`
	Dir       string   `json:"dir"`
	Workspace string   `json:"workspace"`
	Tab       string   `json:"tab"`
	Parent    string   `json:"parent,omitempty"` // the pane whose agent started it
	Cmd       []string `json:"cmd,omitempty"`
	Resume    []string `json:"resume,omitempty"` // arguments that continue its conversation
	Created   int64    `json:"created"`
	// The phone or Termux ended it, not the user: it can be started again where it was.
	Stopped bool `json:"stopped,omitempty"`
	Exited  bool `json:"exited"` // its program failed; the window still shows what it printed
	Code    int  `json:"code"`
	// It had finished, so its program was ended to free the memory. Opening it or a message wakes it (sleep.go).
	Asleep    bool     `json:"asleep,omitempty"`
	KeepAwake bool     `json:"keepAwake,omitempty"` // the user wants its program to stay
	Fresh     bool     `json:"fresh,omitempty"`     // it hasn't worked since its program started
	Own       []string `json:"own,omitempty"`       // the agent's own processes, seen when it began to work

	// Live, not saved.
	Status
	Since  int64 `json:"since,omitempty"` // when State began
	Seen   bool  `json:"seen"`            // the user has had the pane open since then
	Queued int   `json:"queued"`          // messages that wait for it
	Typing bool  `json:"typing"`          // …because the user has typed something and not sent it
	Waking bool  `json:"waking"`          // its program starts again and hasn't said anything yet
	Menu   bool  `json:"menu"`            // …because the user gave the agent a command, which may have opened a menu

	draft      int       // about how many characters the user has typed and not sent
	slash      bool      // …and whether that is a command, like /model
	menu       time.Time // a menu may be open until then
	forAgent   bool      // what it works on came from another agent: its end is no news for the user
	delivering bool
	asked      *Message  // the question it was last given
	noted      *Message  // or the note: it may answer that too
	turns      int       // state changes
	rests      time.Time // since when it could sleep
}

func (p *Pane) gone() bool { return p.Exited || p.Stopped }

// alive: its program runs.
func (p *Pane) alive() bool { return !p.gone() && !p.Asleep }

// Answer is the server's line: to every request, and one more per change for op "events".
type Answer struct {
	Error      string          `json:"error,omitempty"`
	Revision   int             `json:"revision,omitempty"`
	Version    string          `json:"version,omitempty"`
	Port       int             `json:"port,omitempty"`
	Token      string          `json:"token,omitempty"`
	Pane       string          `json:"pane,omitempty"`
	Workspace  string          `json:"workspace,omitempty"`
	Text       string          `json:"text,omitempty"`
	Workspaces []Workspace     `json:"workspaces,omitempty"`
	Panes      []Pane          `json:"panes"`
	Messages   []Message       `json:"messages,omitempty"`
	Phone      bool            `json:"phone,omitempty"`  // agents can ask the phone
	Agents     map[string]bool `json:"agents,omitempty"` // the kinds there are, and whether each is installed
	Tools      json.RawMessage `json:"tools,omitempty"`  // to "phone-tools"
	Result     json.RawMessage `json:"result,omitempty"` // to "phone-call": MCP's tools/call result
}

// After op "attach" is answered, both sides send frames: a type byte, the length (4 bytes, big endian), the payload.
const (
	frameData   = 0 // terminal bytes
	frameResize = 1 // to the server: columns and rows, 2 bytes each
	frameEnd    = 2 // from the server: the pane is gone; don't reconnect
	maxFrame    = 1 << 20
)

func writeFrame(w io.Writer, kind byte, d []byte) error {
	b := make([]byte, 5+len(d))
	b[0] = kind
	binary.BigEndian.PutUint32(b[1:], uint32(len(d)))
	copy(b[5:], d)
	_, err := w.Write(b)
	return err
}

func readFrame(r io.Reader) (byte, []byte, error) {
	var h [5]byte
	if _, err := io.ReadFull(r, h[:]); err != nil {
		return 0, nil, err
	}
	n := binary.BigEndian.Uint32(h[1:])
	if n > maxFrame {
		return 0, nil, errors.New("frame too large")
	}
	d := make([]byte, n)
	_, err := io.ReadFull(r, d)
	return h[0], d, err
}

// home is where wei keeps its files; WEI_HOME is for tests.
func home() string {
	if h := os.Getenv("WEI_HOME"); h != "" {
		return h
	}
	return filepath.Join(os.Getenv("HOME"), ".weiassist-os")
}

func socketPath() string { return filepath.Join(home(), "wei.sock") }

func dial() (net.Conn, error) { return net.DialTimeout("unix", socketPath(), 2*time.Second) }

func send(w io.Writer, v any) error {
	b, err := json.Marshal(v)
	if err != nil {
		return err
	}
	_, err = w.Write(append(b, '\n'))
	return err
}

// call sends one request to the running server and returns its answer.
func call(r Request) (Answer, error) {
	var a Answer
	c, err := dial()
	if err != nil {
		return a, errors.New("wei is not running (start it with: wei start)")
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(time.Duration(20+r.Wait) * time.Second))
	if err := send(c, r); err != nil {
		return a, err
	}
	if err := json.NewDecoder(bufio.NewReader(c)).Decode(&a); err != nil {
		return a, err
	}
	if a.Error != "" {
		return a, errors.New(a.Error)
	}
	return a, nil
}
