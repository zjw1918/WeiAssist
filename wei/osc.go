package main

import (
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

// The program status protocol (OSC 7501, https://www.superlogical.com/rex/docs/build/program-status): an agent asks
// whether the terminal supports it, then says what it is doing.
const (
	statusQuery = "7501;?"
	statusReply = "\x1b]7501;?:states=idle,working,done,blocked,error:kinds=permission,question,auth\x1b\\"
	maxOsc      = 16 << 10
	maxMessage  = 300
)

// Status is what an agent last said about itself. State is empty when it says nothing: never guessed.
type Status struct {
	State string `json:"state,omitempty"`
	Kind  string `json:"kind,omitempty"`
	Msg   string `json:"msg,omitempty"`
}

// oscScanner finds OSC sequences in a stream, also when they are split between reads.
type oscScanner struct {
	at  int // 0 text, 1 after ESC, 2 in an OSC, 3 after ESC in an OSC
	buf []byte
}

func (s *oscScanner) feed(d []byte, found func(string)) {
	for _, b := range d {
		switch s.at {
		case 0:
			if b == 0x1b {
				s.at = 1
			}
		case 1:
			switch b {
			case ']':
				s.at, s.buf = 2, s.buf[:0]
			case 0x1b:
			default:
				s.at = 0
			}
		case 2:
			switch b {
			case 0x07:
				found(string(s.buf))
				s.at = 0
			case 0x1b:
				s.at = 3
			default:
				if len(s.buf) >= maxOsc { // not ours, or broken: let it pass
					s.at = 0
				} else {
					s.buf = append(s.buf, b)
				}
			}
		case 3:
			switch b {
			case '\\':
				found(string(s.buf))
				s.at = 0
			case ']': // the last one never ended; a new one begins
				s.at, s.buf = 2, s.buf[:0]
			case 0x1b:
				s.at = 1
			default:
				s.at = 0
			}
		}
	}
}

// parseStatus reads a report ("7501;state=…:key=value…"). ok is false for anything else.
func parseStatus(osc string) (st Status, ok bool) {
	rest, is := strings.CutPrefix(osc, "7501;")
	if !is || strings.HasPrefix(rest, "?") {
		return
	}
	for _, f := range strings.Split(rest, ":") {
		k, v, _ := strings.Cut(f, "=")
		switch k {
		case "state":
			switch v {
			case "idle", "working", "done", "blocked", "error":
				st.State, ok = v, true
			case "clear":
				ok = true
			}
		case "kind":
			switch v {
			case "permission", "question", "auth":
				st.Kind = v
			}
		case "msg":
			if b, err := base64.StdEncoding.DecodeString(v); err == nil {
				st.Msg = plain(string(b))
			}
		}
	}
	if st.State != "blocked" {
		st.Kind = ""
	}
	return
}

// parseResume reads the command that continues the program (OSC 7577,
// https://www.superlogical.com/rex/docs/build/program-resume); none for a program that has nothing to continue. Only what
// the program itself says now counts: a report is signed with the token it was started with, and out of date soon, so a
// file that contains such a sequence can't choose what is run later.
func parseResume(osc, token string, now time.Time) (argv []string, at int64, ok bool) {
	rest, is := strings.CutPrefix(osc, "7577;")
	i := strings.LastIndex(rest, ":mac=")
	if !is || i < 0 {
		return
	}
	body, mac := rest[:i], rest[i+5:]
	want := sha256.Sum256([]byte(body + ":" + token))
	if subtle.ConstantTimeCompare([]byte(hex.EncodeToString(want[:])), []byte(mac)) != 1 {
		return
	}
	keys := map[string]string{}
	for _, f := range strings.Split(body, ":") {
		k, v, _ := strings.Cut(f, "=")
		if _, twice := keys[k]; twice {
			return
		}
		keys[k] = v
	}
	at, err := strconv.ParseInt(keys["time"], 10, 64)
	if err != nil || now.Sub(time.Unix(at, 0)).Abs() > time.Minute {
		return nil, 0, false
	}
	argv = []string{}
	if keys["clear"] == "1" {
		return argv, at, true
	}
	for _, a := range strings.Split(keys["argv"], ",") {
		b, err := base64.StdEncoding.DecodeString(a)
		if err != nil || plain(string(b)) != string(b) {
			return nil, 0, false
		}
		argv = append(argv, string(b))
	}
	return argv, at, true
}

var conversation = regexp.MustCompile(`^[A-Za-z0-9/._][A-Za-z0-9/._-]*$`)

// resumeArgs takes from an agent's resume command only what names its conversation: wei knows how to start it, and
// nothing else in there, such as a looser permission mode, should come back by itself.
func resumeArgs(kind string, argv []string) []string {
	flags := map[string][]string{"claude": {"--resume"}, "codex": {"resume"}, "pi": {"--session", "--session-id"}, "agy": {"--conversation"}}[kind]
	for i, a := range argv {
		if i+1 < len(argv) && slices.Contains(flags, a) && conversation.MatchString(argv[i+1]) {
			return []string{a, argv[i+1]}
		}
	}
	return nil
}

// plain makes an agent's text safe to show: one line, no control characters, not too long.
func plain(s string) string {
	if !utf8.ValidString(s) {
		return ""
	}
	s = strings.Map(func(r rune) rune {
		if unicode.IsSpace(r) {
			return ' '
		}
		if unicode.IsControl(r) || unicode.Is(unicode.Cf, r) {
			return -1
		}
		return r
	}, s)
	if r := []rune(s); len(r) > maxMessage {
		s = string(r[:maxMessage]) + "…"
	}
	return strings.TrimSpace(s)
}
