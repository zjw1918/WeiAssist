package main

import (
	"bufio"
	"bytes"
	_ "embed"
	"encoding/json"
	"errors"
	"io"
	"net"
	"os"
	"sync"
	"time"
)

// The phone's own tools (tap, read the screen…) for the agents in the panes. Each agent starts `wei mcp`, which gives it
// the tools as an MCP server and passes its calls to the server, and that to WeiAssist, which checks and does them. What
// tools there are and what may be done is the app's to say; here is only the way there.

// phoneLink is the app's connection: calls go out on it, results come back, a line of JSON each.
type phoneLink struct {
	c     net.Conn
	out   sync.Mutex
	last  int
	calls map[int]chan json.RawMessage // guarded by server.mu
}

// phoneCall is a line to the app: a call, or that nobody waits for it any more.
type phoneCall struct {
	ID     int             `json:"id"`
	Pane   string          `json:"pane,omitempty"`
	Name   string          `json:"name,omitempty"`
	Args   json.RawMessage `json:"args,omitempty"`
	Cancel bool            `json:"cancel,omitempty"`
}

func (l *phoneLink) say(m phoneCall) error {
	l.out.Lock()
	defer l.out.Unlock()
	_ = l.c.SetWriteDeadline(time.Now().Add(10 * time.Second))
	return send(l.c, m)
}

var errNoPhone = errors.New("the phone can't be used now: WeiAssist has to be open, and the user can allow it in WeiAssist → Settings → Agent workspaces → Let agents use the phone")

// phoneServe is the app's side: it stays for as long as the app takes calls.
func (s *server) phoneServe(c net.Conn, r *bufio.Reader, q Request) {
	l := &phoneLink{c: c, calls: map[int]chan json.RawMessage{}}
	s.mu.Lock()
	if s.phoneLink != nil {
		_ = s.phoneLink.c.Close() // an app that was started again: the old connection only hasn't ended yet
	}
	s.phoneLink, s.phoneTools = l, asSent(q.Tools)
	s.mu.Unlock()
	if l.answer() == nil {
		s.mu.Lock()
		s.tell()
		s.mu.Unlock()
		in := json.NewDecoder(r)
		for {
			var a struct {
				ID     int             `json:"id"`
				Result json.RawMessage `json:"result"`
			}
			if in.Decode(&a) != nil {
				break
			}
			s.mu.Lock()
			if ch := l.calls[a.ID]; ch != nil {
				ch <- a.Result // has room for the one there is
				delete(l.calls, a.ID)
			}
			s.mu.Unlock()
		}
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.phoneLink == l {
		s.phoneLink = nil
	}
	for id, ch := range l.calls {
		close(ch)
		delete(l.calls, id)
	}
}

func (l *phoneLink) answer() error {
	l.out.Lock()
	defer l.out.Unlock()
	return send(l.c, Answer{})
}

// asSent is m as [send] writes it, so that two lists can be compared.
func asSent(m json.RawMessage) json.RawMessage {
	if b, err := json.Marshal(m); len(m) > 0 && err == nil {
		return b
	}
	return nil
}

// phoneToolList answers with the tools, once there are any that aren't those the agent has (q.Tools): q.Wait seconds long.
// The app may be closed since: they stay, so that an agent's tools don't come and go, and a call says why it can't be done.
func (s *server) phoneToolList(c net.Conn, r *bufio.Reader, q Request) {
	ch := make(chan struct{}, 1)
	s.mu.Lock()
	s.subs[ch] = true
	s.mu.Unlock()
	defer func() { s.mu.Lock(); delete(s.subs, ch); s.mu.Unlock() }()
	gone := make(chan struct{})
	go func() { _, _ = io.Copy(io.Discard, r); close(gone) }()
	late := time.After(time.Duration(q.Wait) * time.Second)
	has := asSent(q.Tools)
	for {
		s.mu.Lock()
		tools := s.phoneTools
		s.mu.Unlock()
		if len(tools) > 0 && !bytes.Equal(tools, has) || q.Wait <= 0 {
			_ = send(c, Answer{Tools: tools})
			return
		}
		select {
		case <-ch:
		case <-late:
			q.Wait = 0
		case <-gone:
			return
		case <-s.quit:
			return
		}
	}
}

// phoneDo passes on a call and waits for its result, however long: the user may be asked. An agent that hangs up cancels it.
func (s *server) phoneDo(c net.Conn, r *bufio.Reader, q Request) {
	s.mu.Lock()
	l := s.phoneLink
	if s.find(q.From) == nil || l == nil {
		err := errNoPhone
		if l != nil {
			err = errNoPane
		}
		s.mu.Unlock()
		s.say(c, Answer{}, err)
		return
	}
	l.last++
	id, done := l.last, make(chan json.RawMessage, 1)
	l.calls[id] = done
	s.mu.Unlock()
	gone := make(chan struct{})
	go func() { _, _ = io.Copy(io.Discard, r); close(gone) }()
	if l.say(phoneCall{ID: id, Pane: q.From, Name: q.Name, Args: q.Args}) != nil {
		_ = l.c.Close() // phoneServe ends, and closes done
	}
	select {
	case result, ok := <-done:
		if !ok {
			s.say(c, Answer{}, errors.New("WeiAssist was closed while it did this, so what came of it is not known. Look at the screen before you do it again"))
			return
		}
		_ = send(c, Answer{Result: result})
	case <-gone:
		s.mu.Lock()
		delete(l.calls, id)
		s.mu.Unlock()
		_ = l.say(phoneCall{ID: id, Cancel: true})
	}
}

//go:embed phone.md
var phoneGuide string

type rpc struct {
	ID     json.RawMessage `json:"id,omitempty"`
	Method string          `json:"method"`
	Params json.RawMessage `json:"params"`
}

// mcp is an MCP server on standard input and output, for the agent in pane. It ends with its input.
func mcp(pane string, in io.Reader, out io.Writer) error {
	var (
		writing sync.Mutex
		mu      sync.Mutex
		calls   = map[string]net.Conn{}
		waiting bool
	)
	write := func(m map[string]any) {
		m["jsonrpc"] = "2.0"
		writing.Lock()
		defer writing.Unlock()
		_ = send(out, m)
	}
	// The agent is told to ask again once there are others than those it has: none yet, as the user may allow it later or
	// the app may be on its way; or an app that was updated while the agent goes on, and can do more now.
	await := func(has json.RawMessage) {
		mu.Lock()
		defer mu.Unlock()
		if waiting {
			return
		}
		waiting = true
		go func() {
			for {
				if a, err := call(Request{Op: "phone-tools", Wait: 3600, Tools: has}); err == nil && len(a.Tools) > 0 && !bytes.Equal(asSent(a.Tools), asSent(has)) {
					break
				} else if err != nil {
					time.Sleep(5 * time.Second)
				}
			}
			mu.Lock()
			waiting = false
			mu.Unlock()
			write(map[string]any{"method": "notifications/tools/list_changed"})
		}()
	}
	defer func() { // the agent has ended: so do its calls
		mu.Lock()
		defer mu.Unlock()
		for _, c := range calls {
			_ = c.Close()
		}
	}()
	d := json.NewDecoder(in)
	for {
		var m rpc
		if err := d.Decode(&m); err == io.EOF {
			return nil
		} else if err != nil {
			return err
		}
		key := string(m.ID)
		if key == "" || key == "null" {
			if m.Method == "notifications/cancelled" {
				var p struct {
					ID json.RawMessage `json:"requestId"`
				}
				_ = json.Unmarshal(m.Params, &p)
				mu.Lock()
				if c := calls[string(p.ID)]; c != nil {
					_ = c.Close()
				}
				mu.Unlock()
			}
			continue
		}
		result := func(r any) { write(map[string]any{"id": m.ID, "result": r}) }
		switch m.Method {
		case "initialize":
			p := struct {
				Version string `json:"protocolVersion"`
			}{"2025-06-18"}
			_ = json.Unmarshal(m.Params, &p)
			result(map[string]any{
				"protocolVersion": p.Version, "serverInfo": map[string]string{"name": "phone", "version": version},
				"capabilities": map[string]any{"tools": map[string]bool{"listChanged": true}}, "instructions": phoneGuide,
			})
		case "ping":
			result(struct{}{})
		case "tools/list":
			// A moment for an app that was just started with this pane.
			a, _ := call(Request{Op: "phone-tools", Wait: 2})
			if len(a.Tools) == 0 {
				a.Tools = json.RawMessage("[]")
			}
			result(map[string]any{"tools": a.Tools})
			await(a.Tools)
		case "tools/call":
			var p struct {
				Name string          `json:"name"`
				Args json.RawMessage `json:"arguments"`
			}
			_ = json.Unmarshal(m.Params, &p)
			c, err := dial()
			if err != nil {
				result(failed(errNoPhone))
				continue
			}
			mu.Lock()
			calls[key] = c
			mu.Unlock()
			go func() {
				r, err := phoneAsk(c, Request{Op: "phone-call", From: pane, Name: p.Name, Args: p.Args})
				mu.Lock()
				delete(calls, key)
				mu.Unlock()
				_ = c.Close()
				if err != nil {
					result(failed(err))
				} else {
					result(r)
				}
			}()
		default:
			write(map[string]any{"id": m.ID, "error": map[string]any{"code": -32601, "message": "no method " + m.Method}})
		}
	}
}

// failed is a tool's result that says why it wasn't done.
func failed(err error) any {
	return map[string]any{"isError": true, "content": []map[string]string{{"type": "text", "text": err.Error()}}}
}

func phoneAsk(c net.Conn, q Request) (json.RawMessage, error) {
	if err := send(c, q); err != nil {
		return nil, err
	}
	var a Answer
	if err := json.NewDecoder(c).Decode(&a); err != nil {
		return nil, errors.New("no answer: " + err.Error())
	}
	if a.Error != "" {
		return nil, errors.New(a.Error)
	}
	return a.Result, nil
}

func serveMCP(pane string) error {
	if pane == "" {
		return errors.New("only for an agent in a pane")
	}
	return mcp(pane, os.Stdin, os.Stdout)
}
