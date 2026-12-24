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
const apiRevision = 1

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
}

// Pane is one terminal. ID never changes.
type Pane struct {
	ID      string   `json:"id"`
	Name    string   `json:"name"`
	Type    string   `json:"type"`
	Dir     string   `json:"dir"`
	Cmd     []string `json:"cmd,omitempty"`
	Created int64    `json:"created"`

	// Live, not saved.
	Status
	Since  int64 `json:"since,omitempty"` // when State began
	Seen   bool  `json:"seen"`            // the user has had the pane open since then
	Exited bool  `json:"exited"`
	Code   int   `json:"code"`
}

// Answer is the server's line: to every request, and one more per change for op "events".
type Answer struct {
	Error    string `json:"error,omitempty"`
	Revision int    `json:"revision,omitempty"`
	Version  string `json:"version,omitempty"`
	Port     int    `json:"port,omitempty"`
	Token    string `json:"token,omitempty"`
	Pane     string `json:"pane,omitempty"`
	Panes    []Pane `json:"panes"`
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
	c.SetDeadline(time.Now().Add(20 * time.Second))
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
