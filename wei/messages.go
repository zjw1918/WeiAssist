package main

import (
	"bytes"
	"errors"
	"fmt"
	"log"
	"os"
	"slices"
	"strings"
	"time"
	"unicode"
)

// Message is one agent's word to another. A question ("ask") is answered; a note ("send") isn't; an answer whose asker no
// longer waits is itself delivered as a message ("answer").
type Message struct {
	ID       int    `json:"id"`
	Kind     string `json:"kind"`
	From     string `json:"from,omitempty"` // a pane's id; empty: the user
	FromName string `json:"fromName,omitempty"`
	To       string `json:"to"`
	ToName   string `json:"toName"`
	Text     string `json:"text"`
	Time     int64  `json:"time"`
	// queued, delivered, answered, ended (it finished without answering), lost (the pane is gone).
	State  string `json:"state"`
	Answer string `json:"answer,omitempty"`

	waiter chan string // whoever sits in `wei ask`
}

const (
	maxMessages = 200 // kept, for the app to show
	maxText     = 64 << 10
	shownText   = 2000 // characters of it in the list
	maxBetween  = 20   // between two panes, until the user types to one of them
	screenLines = 40
	enterAfter  = 400 * time.Millisecond // agents tell a paste from typing by its speed
	startWithin = 8 * time.Second        // for the receiver to say it is working
)

// menuQuiet is how long after the user's last key a menu of an agent counts as left.
var menuQuiet = time.Duration(seconds(os.Getenv("WEI_MENU_SECONDS"), 60)) * time.Second

// clean keeps line breaks and tabs, and drops every other control character: a message must not be able to end the paste
// it arrives in, and press keys.
func clean(s string) string {
	return strings.TrimSpace(strings.Map(func(r rune) rune {
		if r == '\n' || r == '\t' {
			return r
		}
		if unicode.IsControl(r) || unicode.Is(unicode.Cf, r) && r != '\u200d' {
			return -1
		}
		return r
	}, strings.ReplaceAll(strings.ToValidUTF8(s, ""), "\r\n", "\n")))
}

// short is a message as the list shows it.
func (m *Message) short() Message {
	c := *m
	c.Text, c.Answer = cut(c.Text), cut(c.Answer)
	return c
}

func cut(s string) string {
	if r := []rune(s); len(r) > shownText {
		return string(r[:shownText]) + "…"
	}
	return s
}

// phone is whom agents ask for something in the phone's apps: not a pane, but WeiAssist's own assistant. The app takes the
// question, does it in a phone session of its own with all its checks, and answers.
var phone = &Pane{ID: "phone", Name: "phone", Type: "phone"}

// phoneDid is the app's word on a question to the phone: it has taken it, or this is the answer.
func (s *server) phoneDid(q Request) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, m := range s.messages {
		if m.ID != q.Message || m.To != phone.ID {
			continue
		}
		switch {
		case q.Op == "phone-take" && m.State == "queued":
			m.State = "delivered"
			s.changed()
			return nil
		case q.Op == "phone-answer" && m.State == "delivered":
			s.settle(m, "answered", clean(q.Text))
			return nil
		}
	}
	return errors.New("there is no such question")
}

func (p *Pane) agent() bool { return p.Type != "shell" && p.Type != "ubuntu" && p.Type != "command" }

// post puts a message in the queue of pane to. from is nil for the user.
func (s *server) post(kind string, from, to *Pane, text string) (*Message, error) { // locked
	text = clean(text)
	switch {
	case text == "":
		return nil, errors.New("the message is empty")
	case len(text) > maxText:
		return nil, errors.New("the message is too long; put it in a file and send its path")
	case to.gone():
		return nil, fmt.Errorf("%s has ended", to.Name)
	case !to.agent():
		return nil, fmt.Errorf("%s is a shell, not an agent: use wei type and wei read", to.Name)
	}
	m := &Message{Kind: kind, To: to.ID, ToName: to.Name, Text: text, Time: time.Now().Unix(), State: "queued"}
	if from != nil {
		if from == to {
			return nil, errors.New("that is you")
		}
		m.From, m.FromName = from.ID, from.Name
		if kind != "answer" {
			if kind == "ask" && from.asked != nil && from.asked.From == to.ID && from.asked.State == "delivered" {
				return nil, fmt.Errorf("%s is waiting for your answer; use wei reply", to.Name)
			}
			pair := pairOf(from.ID, to.ID)
			if s.between[pair] >= maxBetween {
				return nil, fmt.Errorf("%d messages have gone between you and %s without the user: stop here and tell the user where things stand", maxBetween, to.Name)
			}
			s.between[pair]++
		}
	}
	s.lastMessage++
	m.ID = s.lastMessage
	s.messages = append(s.messages, m)
	if n := len(s.messages) - maxMessages; n > 0 {
		s.messages = slices.Delete(s.messages, 0, n)
	}
	s.changed()
	if to.Asleep {
		go s.wakeFor(to.ID)
	}
	s.deliver(to)
	return m, nil
}

func pairOf(a, b string) [2]string {
	if a > b {
		a, b = b, a
	}
	return [2]string{a, b}
}

// deliver types the pane's next message, if it can take one now. Never into a question the agent asks the user (the
// message could answer it) or a menu the user has open, nor behind something the user has typed and not sent.
func (s *server) deliver(p *Pane) { // locked
	if p == phone || !p.alive() || p.delivering || p.draft > 0 || p.inMenu() || p.State != "idle" && p.State != "done" {
		return
	}
	i := slices.IndexFunc(s.messages, func(m *Message) bool { return m.To == p.ID && m.State == "queued" })
	if i < 0 {
		return
	}
	m := s.messages[i]
	m.State, p.delivering = "delivered", true
	p.asked, p.noted = nil, nil
	if m.Kind == "ask" {
		p.asked = m
	} else if m.Kind == "send" && m.From != "" {
		p.noted = m
	}
	p.forAgent = m.From != "" && m.Kind != "answer"
	if m.From == "" && strings.HasPrefix(m.Text, "/") {
		s.menuOpen(p)
	}
	turn := p.turns
	s.changed()
	go func() {
		err := tmuxPaste(p.ID, m.wording())
		if err == nil {
			time.Sleep(enterAfter)
			_, err = tmux("send-keys", "-t", "=wei:="+p.ID, "Enter")
		}
		if err != nil {
			log.Printf("message %d: %v", m.ID, err)
		}
		for end := time.Now().Add(startWithin); time.Now().Before(end); time.Sleep(50 * time.Millisecond) {
			s.mu.Lock()
			begun := p.turns != turn || p.gone()
			s.mu.Unlock()
			if begun {
				break
			}
		}
		s.mu.Lock()
		p.delivering = false
		s.deliver(p)
		s.mu.Unlock()
	}()
}

// takeAnswers gives pane to what from has answered it, when that still waits for the end of its turn: it asks for it now.
func (s *server) takeAnswers(from, to string) string { // locked
	var texts []string
	for _, m := range s.messages {
		if to != "" && m.From == from && m.To == to && m.Kind == "answer" && m.State == "queued" {
			m.State = "delivered"
			texts = append(texts, m.wording())
		}
	}
	if len(texts) > 0 {
		s.changed()
	}
	return strings.Join(texts, "\n\n")
}

// wording is what the receiving agent reads.
func (m *Message) wording() string {
	switch {
	case m.From == "":
		return m.Text
	case m.Kind == "ask":
		return fmt.Sprintf("[message from %s, another agent in this workspace, not from the user]\n%s\n[%s waits for your answer. When you have it, run: wei reply \"your answer\"]", m.FromName, m.Text, m.FromName)
	case m.Kind == "answer" && m.From == phone.ID:
		return fmt.Sprintf("[answer from the phone's assistant]\n%s", m.Text)
	case m.Kind == "answer":
		return fmt.Sprintf("[answer from %s, another agent in this workspace]\n%s", m.FromName, m.Text)
	}
	return fmt.Sprintf("[message from %s, another agent in this workspace, not from the user]\n%s\n[%s expects no answer. If the message does ask for one, run: wei reply \"your answer\"]", m.FromName, m.Text, m.FromName)
}

// settle records how a question ended, and gets it to the asker.
func (s *server) settle(m *Message, state, answer string) { // locked
	m.State, m.Answer = state, answer
	if m.waiter != nil {
		m.waiter <- answer // has room for one
		m.waiter = nil
	} else if from, to := s.find(m.From), s.find(m.To); from != nil && !from.gone() && from.agent() && (to != nil || m.To == phone.ID) {
		if to == nil {
			to = phone
		}
		_, _ = s.post("answer", to, from, answer)
	}
	s.changed()
}

// reply answers what the pane was last asked.
func (s *server) reply(p *Pane, text string) error { // locked
	if text = clean(text); text == "" {
		return errors.New("the answer is empty")
	}
	m := p.asked
	if n := p.noted; m == nil && n != nil {
		// A note that did want an answer: agents mix up wei send and wei ask, and the sender would wait for ever.
		if from := s.find(n.From); from != nil && !from.gone() {
			p.noted = nil
			_, err := s.post("answer", p, from, text)
			return err
		}
	}
	if m == nil {
		return errors.New("nobody waits for an answer from you; use wei send")
	}
	p.asked = nil
	if m.State == "ended" { // it had finished its turn, and answers after all
		if from := s.find(m.From); from != nil && !from.gone() {
			m.State, m.Answer = "answered", text
			_, err := s.post("answer", p, from, text)
			return err
		}
	}
	s.settle(m, "answered", text)
	return nil
}

// turned is called when an agent's state changes: a question it finished without answering is over.
func (s *server) turned(p *Pane, before string) { // locked
	p.turns++
	if p.State == "working" {
		if p.Fresh {
			p.Fresh, p.Own = false, family(p.ID) // before it starts anything
		}
		p.draft, p.menu = 0, time.Time{}
	} else if p.State == "done" && p.forAgent {
		p.Seen = true
	}
	if m := p.asked; m != nil && m.State == "delivered" && before == "working" && (p.State == "done" || p.State == "idle" || p.State == "error") {
		screen, _ := tmuxRead(p.ID, screenLines)
		s.settle(m, "ended", fmt.Sprintf("(%s finished without using wei reply. The end of its screen:)\n%s", p.Name, screen))
	}
	s.deliver(p)
}

// orphaned is called when a pane is gone: nobody will answer its messages.
func (s *server) orphaned(p *Pane) { // locked
	for _, m := range s.messages {
		if m.To == p.ID && (m.State == "queued" || m.State == "delivered" && m.Kind == "ask") {
			if m.Kind == "ask" && m.From != "" {
				s.settle(m, "lost", fmt.Sprintf("(%s has ended without answering.)", p.Name))
			}
			m.State = "lost"
		}
	}
}

var pasteBegins, pasteEnds = []byte("\x1b[200~"), []byte("\x1b[201~")

func (p *Pane) inMenu() bool { return time.Now().Before(p.menu) }

// menuOpen holds messages back after a command like /model: it may have opened a menu, which agents don't report, and a
// message would choose something there. Until the agent works, or the user has left the keys alone for a while.
func (s *server) menuOpen(p *Pane) { // locked
	p.menu = time.Now().Add(menuQuiet)
	time.AfterFunc(menuQuiet, func() {
		s.mu.Lock()
		defer s.mu.Unlock()
		if !p.menu.IsZero() && !p.inMenu() {
			p.menu = time.Time{}
			s.tell()
			s.deliver(p)
		}
	})
}

// typed watches what the user types into a pane: text not yet sent holds messages back, and the user's word to an agent
// lets the agents talk on.
func (s *server) typed(id string, d []byte) {
	s.mu.Lock()
	defer s.mu.Unlock()
	p := s.find(id)
	if p == nil || !p.agent() || len(d) == 0 {
		return
	}
	if p.inMenu() {
		s.menuOpen(p) // still there
	}
	if d[0] == 0x1b && !bytes.HasPrefix(d, pasteBegins) {
		return // a key, the mouse, or the terminal answering a question
	}
	d = bytes.ReplaceAll(bytes.ReplaceAll(d, pasteBegins, nil), pasteEnds, nil)
	was := p.draft > 0
	for _, b := range d {
		switch {
		case b == '\r':
			if p.draft > 0 && p.slash {
				s.menuOpen(p)
			}
			p.draft, p.forAgent = 0, false
			for pair := range s.between {
				if pair[0] == id || pair[1] == id {
					delete(s.between, pair)
				}
			}
		case b == 0x03 || b == 0x15: // Ctrl+C, Ctrl+U
			p.draft = 0
		case b == 0x7f || b == 0x08:
			p.draft = max(p.draft-1, 0)
		case b >= 0x20 && b&0xc0 != 0x80: // a character, not the rest of one
			if p.draft == 0 {
				p.slash = b == '/'
			}
			p.draft++
		}
	}
	if (p.draft > 0) != was || p.inMenu() {
		s.tell()
	}
	if p.draft == 0 {
		s.deliver(p)
	}
}
