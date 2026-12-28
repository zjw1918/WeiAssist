# Agent workspaces: WeiAssist as an Android agent OS

Status: **phases 0–4 built** (2026-12-24), first released in 0.7.0, and part of phase 5; see [Steps](#steps). [Architecture](ARCHITECTURE.md) describes
the rest of the app.

## Goal

Run several coding agents side by side on the phone, each in its own terminal: Claude Code, Codex, Antigravity (agy)
and Pi, two or more of the same kind if wanted. They have tabs and panes, show who is working and who needs the user,
keep running when the app closes, and can work with each other. The model is [Rex](https://www.superlogical.com/rex/docs/what-is-rex):
light, a server that owns the terminals, and one command-line tool that people, scripts and agents all use.

What WeiAssist adds, and a computer can't: **any of these agents can also use the phone's apps**, each on its own
screen, with WeiAssist's safety checks.

**Not in scope:** an IDE, diff review, git worktree management, plugins, a tmux replacement.

## Rule one: nothing that works today changes

Sessions, the three engines, phone tasks, the supervisor, Telegram, voice and the gateway stay as they are.

- Workspaces are new modules and a new tab, behind **Settings → Agent workspaces (beta)**, off by default. Off means no
  tab, no process and no setup. Turning it on opens the tab, which leads through [the setup](#setting-it-up).
- `SessionManager`, `SessionStore`, `SessionReducer` and the `AgentCore` contract are not touched in phases 1–3.
- Existing code changes in four known places only, each its own commit with the existing tests passing:

| Place | Change | Phase |
|---|---|---|
| `Home.kt` | one more tab when the feature is on | 1 |
| `Termux.kt`, `sync_lock` | count the workspaces' tmux, as it counts magpie's | 1 |
| `AgentController.kt` | creates the desk that takes agents' phone tasks | 4 |
| `Gateway.kt` | `/agents` | 5 |

The embedded engines and the terminal agents are different things and both stay. An engine runs a WeiAssist chat; a
terminal agent is the vendor's own program in its own interface, with nothing removed.

## Words

| Here | In Rex | Meaning |
|---|---|---|
| Workspace | Session | One project: a folder and its tabs. ("Session" already means a conversation in WeiAssist.) |
| Tab | Window | A layout of one or more panes |
| Pane | Block | One terminal: an agent or a shell. Has a fixed id and a name, e.g. `reviewer` |

A pane has a type, `terminal` for now. Later types could be a WeiAssist chat or a phone screen beside the terminals.

## What was tested

On a Mac, 2026-12-24, with Claude Code 2.1.358, Codex 0.180.0, agy 1.6.3, Pi 1.11.0 and tmux 3.8:

| Question | Result |
|---|---|
| Do agents say what they are doing? | **Yes, all four by themselves**, with Rex's open [status protocol](https://www.superlogical.com/rex/docs/build/program-status) (OSC 7501). `working` and `done` seen from all four, `blocked:auth` from agy. No hooks, no reading the screen. |
| Does that work straight in tmux? | **No.** Claude Code asked whether the terminal supports it and then sent no reports. |
| With a small program between tmux and the agent that answers "yes"? | **Yes**, also with nobody attached. |
| Can one agent's message be typed into another? | **Yes.** Pasted into an idle Claude Code, which answered; its states went working → done. |
| Can each pane have its own size? | **Yes**, one tmux window per pane (`refresh-client -C @id:WxH`). |
| Can hooks be added for one launch only? | **Yes for Claude Code**: `--settings` with HTTP hooks reached a local server; the user's own settings weren't edited. |
| Memory | About 245 MB per idle Claude Code, on the Mac |

The phone is in [Phase 0](#phase-0-the-phone-trial) and [Phases 1–3](#phases-13-on-the-phone) below.

## How it fits together

```
 WeiAssist app                                Termux (keeps running without the app)
┌───────────────────────────────┐            ┌──────────────────────────────────────────────────┐
│ :app        Workspaces tab    │  loopback  │ wei serve    workspaces, panes, states, messages, │
│ :workspace  state, link       │◀──────────▶│              rules; the only one that writes them │
│ :terminal   draws a terminal  │  + token   │   ├─ tmux (its own server): one window per pane   │
│                               │            │   │    ├─ wei run ─ agy, pi, codex  (Termux)      │
│ :agent      PanePhone: checks │            │   │    └─ wei run ─ proot ─ claude  (Ubuntu)      │
│   and does what agents tap    │            │   └─ wei …     the CLI people and agents use      │
└───────────────────────────────┘            └──────────────────────────────────────────────────┘
```

As in Rex, the server owns the work and the app is a client. If Android kills the app, the agents carry on and can still
reach each other.

### `wei`: one small program, three jobs

- **`wei run -- <agent>`** starts the agent on a terminal of its own inside the tmux window and passes everything through.
  It answers the status question, and reports each state and how to continue the conversation to `wei serve`.
- **`wei serve`** keeps the list of panes, the layout, states and message queues, on disk under `~/.weiassist-os/`. It
  starts tmux windows, and pushes events to the app.
- **`wei <command>`** is the CLI, over a Unix socket.

A fourth, **`wei keep`**, only holds the others: the app starts it in Termux as a task that stays, and it takes in whatever
detaches below it (`wei serve`, tmux, a server an agent left running), as Linux lets a "subreaper" do. Without it these belong to
init, and [ColorOS ends them](#what-android-makes-hard).

It is written in Go and built for Android, and that one file runs in Termux and in Ubuntu (tested). The API carries a revision
number. The app brings the `wei` that fits it, and replaces the running server when that is another version; the agents
run on meanwhile.

**tmux keeps the terminals**: screens, history, detaching. It is already a requirement and does the hard part. The app looks
at a pane through an ordinary tmux client that `wei serve` runs for it, so tmux redraws everything after a reconnect. tmux never
splits: each pane is its own tmux window and WeiAssist draws the layout, so a phone can show a pane full width and a
tablet can show two side by side. If tmux becomes a limit, only `wei serve` has to change.

### States

| State | From | Shown as |
|---|---|---|
| `working` | the agent (7501) | a still dot, with its message |
| `blocked` (permission, question, sign-in) | the agent | **Needs you** |
| `done` | the agent; until the user opens the pane | Done |
| `error` | the agent, or a non-zero exit | Failed |
| `idle` | the agent | nothing |
| `unknown` | a program that never reports | its name only; never guessed as idle |

### Asleep: finished agents use no memory

A finished agent's program is of no use until somebody talks to it again, and holds 80–200 MB. As every agent's conversation is on
disk, `wei` ends the program one minute after the agent has finished (`done` or `idle`). The pane stays in the list as **Asleep**, with its name, place, last
message and, if the user hasn't seen the result, its **Done**. So the number of workspaces doesn't matter, only how many agents work at once.

- **It wakes** in the same conversation when the user opens it, or when a message comes for it (delivered when it is ready). That is no news for the user.
- **It stays awake** while somebody looks at it, while the user has something typed or a menu open there, while a message is on its way to it, and while it waits for an answer.
  "Looks at it" ends with the app's connection, not with the tmux client behind it: one that doesn't leave within 3 s is killed.
- **What it left running counts too,** like a development server started with `&`: that would end with it. `wei` notes the agent's own processes when it begins to
  work; anything else with the pane's mark (`WEI_PANE`) later keeps it awake, and `serve.log` says what. A server in a shell pane is not affected: shells never sleep.
- **The user decides** in the pane's menu: **Put to sleep** now, or **Keep awake when finished**, for an agent that waits for a time or an event by itself, which `wei` can't see.
- An agent whose conversation isn't known stays awake. What holds only for one run of the program, such as a permission given "for this session", is asked again.
- The limits (4 agents when an agent starts them, 24 panes) count what is awake.

On the Realme, 2026-12-24: seven finished agents went from 790 MB (500 in memory, 290 in swap) to none. Woken by a question, each of the four kinds still knew a word it had
been told before; the answers came after 7 s (Pi), 13 s (Codex), 16 s (Antigravity) and 28 s (Claude Code).

## How agents work together

Rex has no messages between agents: they type into each other's terminals and read the screen. Here `wei` puts a small
queue in front of that, so a message never lands in the wrong place, and an answer is the agent's own words.

```sh
wei ls                                              # workspaces, panes, agents, states
wei ask bob "Is the locking right?"                 # send, and wait up to 90 s for the answer
wei reply "Yes, but line 40 …"                      # bob answers
wei send bob "Fixed, thanks to your hint"           # no answer wanted
wei spawn claude reviewer "Review the diff"         # a new tab; the answer comes as a message
wei wait builder --until done,blocked
wei type server "npm run dev"; wei read server      # shells
```

- **Answers are explicit.** The question says how to answer (`wei reply`). If the receiver finishes without doing so, the asker
  gets the end of its screen instead, marked as that. An answer that takes longer than the asker waits reaches it as a message.
  Agents also use `wei send` for work whose result they need. So `wei reply` answers a note too, and `wei send` says that no answer
  will come. `wei wait` hands over an answer that has already come, instead of leaving it queued until the asker's turn ends.
- **When it is delivered** depends on the receiver:
  - **`idle` or `done`:** pasted as one, with `[message from alice, another agent in this workspace, not from the user]`.
  - **`working`:** queued until it is done.
  - **`blocked`:** never typed: it could answer a permission question. It waits until the user has answered.
  - **The user has typed something not yet sent:** held, and the app says so under the terminal.
  - **The user has given it a command, like `/model`:** held, as that may have opened a menu, which agents don't report. Until the agent
    works, or a minute after the user's last key there.
  - **A shell, or a program that never reports:** refused.
- **A message can't press keys:** control characters are dropped, so it can't end the paste it comes in.
- **Two agents can't wait for each other:** the second one is told to answer first.
- **An agent that finished for another agent** isn't shown to the user as Done; the one they asked is.

Agents learn this when they start, from [`wei/guide.md`](../wei/guide.md), without any of the user's files being changed: Claude Code and Pi
take it as an addition to their system prompt, Codex as a note that points to `wei guide`, agy as a skill in a folder added
for that launch. `WEI_PANE` tells an agent which pane it is in.

**The user never needs to know `wei`.** They say "hire Codex for the backend", "let them check each other's work" or "try it on this
phone", and the guide tells the agent which command that is, and to report in the same plain words.

**Limits**, so agents can't run away with the user's plan: an agent can start others while fewer than 4 are open, one that an agent
started can't start more, an agent can only close what it started, and after 20 messages between two panes they stop until the
user types to one of them. An agent's message is another agent's words, not the user's: the guide says so, and it never counts as
permission.

## The agents

Only Claude Code needs Ubuntu (tested 2026-12-24 on the Realme, inside Termux's own limits):

| Agent | Where it runs | Why |
|---|---|---|
| Antigravity | Termux | Google ships an Android build; its installer runs in the pane, unless Settings → AI engine already ran it |
| Pi (CLI) | Termux | Plain JavaScript, on Termux's Node |
| Codex | Termux, under `proot` | Its Linux build is static and runs. `proot` only shows it an `/etc/resolv.conf`, which Android lacks |
| Claude Code | Ubuntu (`proot-distro`) | Android ends its Linux build for a forbidden system call (`SIGSYS`), and it may not be changed, see below |
| Shell | Termux or Ubuntu | |

Each signs in by itself, in its terminal. One that isn't installed is installed by [`wei/agent.sh`](../wei/agent.sh) in the pane where
it will run, so the user sees it happen. npm agents go into `~/.weiassist-os/npm`. Another agent is a new entry in that
script, not new code in the app. Ubuntu is the one DeepSeek Harness uses, so whoever has dsh has most of it.

**Claude Code must stay as published.** [Anthropic's terms](https://code.claude.com/docs/en/legal-and-compliance) say
"The Claude Code binary must not be modified" and that sign-in must go through Anthropic's own flow. So WeiAssist uses the
official installer in Ubuntu and never sees the account. The community ports for Termux are ruled out where they change
the binary. The page also has conditions for products that offer Claude Code: read them again before a release.

**Codex has full access** (decided 2026-12-24). Its sandbox doesn't work on Android, so it would ask the user before every single
command and stop the whole team each time. WeiAssist therefore starts it without sandbox and questions, and says so: in the sheet that
starts it, and in its terminal at every start. `/permissions` in Codex changes it for that conversation. Whoever sets a sandbox or approval
policy in their own `~/.codex/config.toml` keeps it; Codex then asks the user to run each command without the sandbox.
WeiAssist doesn't switch the other agents' permission questions off; the user can, in that agent. Claude Code may use `wei ls`, `ask`, `send`, `reply`, `read` and `wait` without asking each time.

## Setting it up

It has to be doable on a phone, by somebody who has never seen a terminal: **one button at a time, nothing to type, no page to find.**

| Step | Before (until 2026-12-24) | Now |
|---|---|---|
| Before anything | Connect an AI provider on the welcome screen, which workspaces don't need | **Skip for now** opens the app; what does need one brings that screen back |
| Finding it | Turn it on in Settings, then look for the tab | The switch opens the tab |
| Termux | A GitHub page with six files to choose from, in the browser | One button: the app downloads the right one, checks it, and Android installs it |
| Termux takes commands | Paste a command into Termux | Open Termux once, then two taps in Android's folder picker; the app writes the line |
| Battery | Find the setting in Termux's app info | Android's own question, one tap |
| Tools (tmux) | Press Install, press Back | By itself, in a Termux installed from here; then the setup closes |
| Left halfway | "Workspaces can't start", with Termux's error, and no way on | Back to the step that is missing |
| First project | Type a path; `~/` was filled in and refused | A name is filled in: Start is enough |
| Antigravity | Another setup screen in Settings first | Installs itself in its terminal, like the others |
| Signing in | Select a link of several rows in the terminal, and paste the code with the last key of the bar | **Open sign-in page**, then **Paste code** |

The link for signing in is found on the terminal's screen (`signInLink`), as Claude Code and Codex don't report that they wait for one.
The bar names the site before it is opened, because that address comes from a program.

Tested from nothing on an Android 14 emulator, 2026-12-24, twice: once with GitHub's build, once with the mirror's. From no Termux to
the open workspaces took about 3 minutes, and Claude Code with its Ubuntu was ready to sign in about 5 minutes after **Install and start**.
Antigravity took half a minute. Both sign-in links were found, and a wrong code pasted for Antigravity reached Google. Not tried: a real
sign-in through the bar, Codex's and Pi's.

The first run on a phone (Realme, 2026-12-25) got stuck: ColorOS froze Termux a second into the first command, and the screen blamed
Termux's settings. So the battery question now comes before the first command, and a check that gets no answer in 12 seconds is sent
again, which wakes Termux. The exemption alone doesn't stop ColorOS: it froze Termux with it too, in the middle of installing Claude
Code. Only its own switch does (App info → Battery usage → Allow background activity), so on Realme, OPPO and OnePlus the battery step
asks for that one too. With it on, four hours in the background brought only two freezes, of 1.2 seconds each, which ColorOS does while an
app opens; Claude Code was still waiting at its sign-in link, also after an update of WeiAssist. The next run, from no app to the open
workspaces, took about 3 minutes.

It is the same screen as Settings → Linux commands (Termux), without its two optional steps.

## On screen

- **Workspaces tab:** on top what is for the user (asks, failed, done), then each workspace with its agents, what they are doing and
  their last message. The tab's badge counts the agents that ask something.
- **A workspace:** tabs with a dot for each pane's state, one terminal or several at once: stacked on a phone, side by side from 600 dp.
  With the keyboard up a phone shows only the one typed into. WeiAssist stays upright on a phone (`uprightOnPhones`); a tablet
  turns. Where the window is low all the same (split screen), the bars are hidden while the keyboard is up.
- **Messages between agents:** who asked whom, whether it was delivered, and the answer; for all, or for one agent.
- **Keys:** a bar with ↑, ↓, Enter and Esc first, as they answer an agent's questions; a message box for longer text and voice.
- **Notifications** while WeiAssist isn't in front: an agent asks something, or finished. Tapping one opens its terminal.
- **Terminal drawing:** Termux's `terminal-emulator` and `terminal-view`, which their maintainer
  [confirms are Apache 2.0](https://github.com/termux/termux-app/discussions/4642) (Termux itself is GPL: nothing else is
  taken). [Chompy](https://github.com/jeffarese/chompy), an Android client for Rex, uses that view with Ghostty's engine:
  a good reference, and the upgrade path if drawing isn't good enough.

## Using the phone (phase 4)

Agents operate the phone's apps themselves, with the same tools as WeiAssist's own assistant (open an app, read the screen, tap,
type, several moves at once…). No second model stands in between.

```
Claude Code ── MCP ── wei mcp PANE ── wei serve ── WeiAssist: PanePhone ── PhoneTools (checks) ── the screen
```

- **Off by default,** one switch for all agents: Settings → Agent workspaces → **Let agents use the phone**. It works while the app runs.
- **Each agent gets the tools at launch** (`wei/agent.sh`), and its user's own settings files stay as they are: Claude Code by
  `--mcp-config`, Codex by `-c mcp_servers.phone…`, Pi by an extension, Antigravity by a folder of the pane's own (`--add-dir`).
  `wei mcp` lists no tools until the user allows them, then tells the agent to look again. How to use them is in `wei/phone.md`.
- **There is no session or chat for it.** The agent's terminal is the whole of it: a bar there says that it uses the phone, with Pause and
  Stop, and Show where it has a screen of its own; the notification has Stop too. `PanePhone` gives each call the same checks and the
  question before Send, Pay or Delete as WeiAssist's own assistant gets. **Don't ask before they send or delete** (off by default, beside the
  switch above) leaves only the question before a payment button that can be read. An agent's own auto mode doesn't look at these taps: `wei/agent.sh`
  allows it the phone tools beforehand. Because those checks are in the app, Claude Code and Codex don't
  ask once more for each tap. Antigravity does, by its own rules.
- **A use lasts from an agent's first call until its turn is over,** or 5 minutes without a call: then the screen is free for others.
  Stop holds until the agent's turn has ended.
- **Tokens:** a coding agent's tool list stays short where the agent loads tools when needed (Claude Code, Pi). How to play games comes
  with the first picture only.
- Until 2026-12-26 each agent had a phone session "For ann" in the user's list, and `wei ask phone "task"` gave work to WeiAssist's
  assistant in another. The user found both needless: the terminal is enough.
  Tried on the Realme without a model: opening an app, the bar, Pause, Resume and Stop, and no session made. Then with Claude Code
  (Sonnet 5.6) in Hearthstone against a real player: it won on turn 7, in 11 minutes with the pack and the choice of a deck.

Until 2026-12-26 asking was the only way. In a real match of Hearthstone that was too slow: a model in the pane, another one for each move,
and what the first knew did not reach the second.

**Tried on the Realme, 2026-12-26**, with a small game drawn on a canvas in Chrome (hit a circle that moves, five times):

| Agent | Hits / misses | Seconds per move |
|---|---|---|
| Claude Code (Sonnet 5.6, medium) | 5 / 0 | about 3 |
| Antigravity (Gemini Helium, medium) | 5 / 0 | 8–10 (15 before the two fixes below) |
| Codex (GPT-6.1 Terra, low) | 5 / 2 | 7–11 |

Also seen to work: the card before Delete, Stop, and going on when the user asks again. What it took:

- **Antigravity has no phone tools in its first turn** after a start or a wake: it starts MCP servers with that turn, after the model's list of
  tools is made. A `PreInvocation` hook that waits comes too late as well. So its skill tells it to set itself a timer of 8 s and end its
  turn; the next one has them. The timer must run out after the turn has ended: one of 1 s didn't help.
- **A page that draws itself** (a canvas) stays an empty web view: each tap waited 3 s for its content. Now only the first does, and the
  picture comes with the result although the browser's own buttons can be read.
- **The notification shade:** an agent swiped it away under the finger that was about to press Stop. Now it waits until the shade is closed
  (20 s at most, unless it opened it itself).

**Several steps in one call** (`native_steps` with typing, elements, keys and `expect`; the same night, same phone). A form of three pages
with nine fields, and "two sums in Calculator, then a search in Settings":

| Task | Agent | Calls | Seconds on the phone |
|---|---|---|---|
| Form | Claude Code | 14 → 4 or 5 | 42 → 19–20 |
| Form | Codex | 14 → 5 | 54 → 33 |
| Form | Antigravity | 14 → 4 | 62 → 38 |
| Sums and search | Claude Code | 6 or 7 → 6 | 49–55 → 30–32 |

Claude Code ran each task two or three times, the others once. Every form came out right. The new gestures (double tap, long press at a point, zoom, one finger
held while others tap), close-ups and links were tried there as well. Android refuses a gesture in which a new finger comes down at the
very moment a held one goes on to its next part, hence `Finger.cuts`.

**Returning sooner.** Traces of 31 actions showed when apps report changes: first after 90 to 220 ms, sometimes later. The old wait gave up
after 150 ms if nothing had come (the old screen was returned then), and otherwise asked for 450 ms of quiet, which the status bar's network
speed kept breaking. Now (`awaitIdle`): up to 350 ms for the first change (800 for a link), then 250 ms of quiet, 350 after a new window;
the status bar doesn't count. A game's picture is the second of the two that show it at rest (`Look.rested`), not a third; only when
nothing has changed since before the tap is it given 0.9 s to begin. Typing that more typing follows waits 0.1 s of quiet.

| On the Realme | Before | After |
|---|---|---|
| Tap in Calculator | 0.65–0.8 s | 0.45–0.53 s |
| Tap in a web page that changes at once | 0.9–1.0 s | 0.7 s |
| Tap in a page that draws itself (reacts at once / after 0.5 s) | 1.7 / 2.15 s | 1.0 / 1.7 s |
| The form's three batches, without a model | 12.1 s | 7.8 s |
| Form, Claude Code (2 runs) | 19–20 s | 15–16 s |
| Sums and search, Claude Code (2 runs) | 30–32 s | 21–24 s |

Opening an app and going home take longer than they did when the old wait returned at once (0.2–0.4 s → 1.0–1.2 s). A swipe in a long list
takes 2.3 s as before: the list glides that long.

**The user's touches go first** (`UserTouch`; the phone's own screen only). A see-through window of one pixel learns that something else
was touched, not where. A finger is told from the tasks' own taps by the tool's type, not by the flag for accessibility's events: a finger's
have that as well while a service may do gestures. An action waits until 3 s after the last touch (up to 10 s while the app still moves).
If the screen then isn't what the agent last saw, the action isn't done and the agent gets the new screen; after 30 s of use it is told so.
Where the screen can't be read, any touch counts as a change. Touches in WeiAssist itself and on the confirmation card don't count. Tested
on the Realme with a touch screen made by Android's `uinput` command, not with a hand.

**In a real game** (that match) a touch held back a card the agent was about to play, and it got the new screen instead. Still weak: 31 of 44
`native_steps` calls had one step, and 54 `native_wait` calls stood beside them, as a game's slow screens are not waited out.

**A wait inside the batch.** So a step can have `wait_ms` (5 s at most), or be only that: a game's animation is waited out without another
call and picture. Tried on the Realme without a model, on a page that looks still but takes no tap for 3 s after each one: of three taps in
one call the third was lost; with `wait_ms: 3000` all three counted.

In a real match (2026-12-27) the rest was still waited for on top of each wait: about 160 s in one match, over a quarter of the
time of its turns. Now a step with `wait_ms` is followed at once by the next, and by the picture if it is the last.

**A drag rests on its target** for 200 ms unless `hold_ms` says otherwise (`PhoneActions.DRAG_HOLD_MS`). Lifted the moment it arrived,
the finger was missed by a busy game short of memory: attacks were reported as done and never happened, 12 damage in one match. In the
next match every attack drag worked; since then one is lost now and then while an animation runs, and the second try works.

**A long press can look** (`native_long_press` with `look: true`, `PhoneActions.pressLooking`): its picture is taken while the finger is
still down. A game's card shows its text only that long, and the picture after the press came too late to read it.

**Tools after an update:** an agent that runs while WeiAssist is updated is told that the tools changed (`wei mcp` compares its list with
the app's and sends `tools/list_changed`). Before, it kept the old list until it was started again: `look` was missing in a match.

**`native_wait` at a place isn't woken by a light flying past** (`Look.Place`): a change there counts once two pictures in a row show it.
Before, four or five waits a match ended early; now one to three do, when a big animation covers the place. The agent waits again.

**ColorOS ends Termux itself** when memory gets very short; a big game alone is enough (2026-12-26, 914 MB free). It gives every app
a score, and ends those at or below a limit that rises to 79 as memory shrinks: the two apps used last have 84, others among the recent
apps 56, the rest 8 or less (`OOM UidInfo` and `MemoryGuardAction` in the log). A better process rank, by a binding from WeiAssist, didn't
save Termux, nor did locking it among the recent apps. Being the app used just before the one in front did. So (`TermuxGuard`):

- When an app is opened for a task on the phone's own screen while agents run, Termux is shown for an instant first (OPPO, realme, OnePlus).
  With that it came through seven clean-ups, down to 592 MB. An app the user opens by hand has no such help.
  The action's result waits until Termux has left the front again: an app slow to start gave Termux's screen before (2 of 4 links with Chrome ended, now none of 15).
- If Termux is ended all the same, WeiAssist starts it again. ColorOS refuses that in the background, so its screen is opened, and the app
  that was in front comes back. The agents that were at work go on in their conversations and are told what happened; at most three times
  in half an hour, and not when the user forced Termux to stop. Tried with Claude Code only, also in the middle of using the phone.

**Not tried yet:** Pi with the tools, and `gesture`, links, the new waits and the bar's Show on an agent's own (virtual) display.

## Security

- The app link and every pane have a random token, on loopback or a Unix socket only.
- **Everything in Termux runs as one user.** An agent can read another's files and sign-ins, and could get round `wei`'s
  limits. The limits stop accidents, not a hostile agent. The setup screen says so.
- Phone access is enforced in the app, not in Termux, so that boundary holds.
- Status messages and pane output are shown as plain text, never as instructions or markup.

## What Android makes hard

| Risk | Plan |
|---|---|
| Android 12+ ends background child processes beyond 32 on the phone | Count them in phase 0. Offer the developer setting, or set it through the shell helper where the phone allows it |
| ColorOS ends processes without a parent when an app is opened with under 2.2 GB of memory free (`MemoryGuardAction: kill orphan process` in the log; seen with a big game open) | `wei keep` is their parent. The other engines in Termux, the AI gateway and the sessions' tmux jobs each have a task of their own for their tmux (`Termux.begin`). What a command leaves running with `&` or `nohup` is still ended |
| HyperOS freezes Termux | A running Termux task and "No restrictions" for battery, as for dsh |
| Memory: several agents, plus proot | Finished agents sleep (above); one that Android ended can be started again |
| proot is slower | Measure start and typing delay in phase 0 |

**Going on after Termux was ended.** Workspaces, panes and conversation ids are saved, and each stopped pane offers **Start again**,
in the same folder and conversation. Tested with all four:

| Agent | How `wei` knows the conversation |
|---|---|
| Pi | It says so, with Rex's [resume protocol](https://www.superlogical.com/rex/docs/build/program-resume) (OSC 7577) |
| Claude Code | Version 2.1.358 doesn't say; `wei` gives it a session id at the start. After `/clear` or `/resume` in it, that is the older conversation |
| Codex | It has the protocol but didn't use it here; `wei` sees which conversation file the running program holds open |
| Antigravity | The same way: the conversation file it holds open |

Of a reported command only the conversation is used, so nothing else in it, like a looser permission mode, comes back by itself.

## Steps

Each ends with something usable, and the next starts only when it works on the Realme.

| Phase | What | Done when |
|---|---|---|
| **0. Try it on the phone** (done) | Scripts only, no app code: the four agents, `wei run`, memory | Two agents work side by side and all report states |
| **1. One terminal** (done) | `:terminal`, `:workspace`, `wei`, the tab; a shell and agy | Close the app during a task, reopen, and it is all there. All existing tests pass |
| **2. Many agents** (done) | Tabs, panes, states, Needs you, notifications; Claude Code, Codex and Pi installed from the app | Two Claude Codes and an agy at once, and the right one says it needs you |
| **3. Working together** (done) | The queue, `ask`, `spawn`, limits, the skill | One agent has another review its work and acts on the answer, with no help |
| **4. The phone** (done; direct use built, not tried on a phone) | Agents use its apps | Claude Code builds an app, has it opened and tested |
| **5. Everywhere** | Resume (done), `/agents` in Telegram (built), then "needs you" there, the supervisor, other machines | |

Tests: `wei` in Go against a fake agent that sends the status protocol; the state and layout rules as plain JVM tests;
the queue rules above one by one, `blocked` first.

## Other ways considered

| Way | Why not |
|---|---|
| Agents straight in tmux | They don't report their state (tested) |
| Our own terminal server, without tmux | Has to keep every screen and its history itself; possible later behind `wei serve` |
| Run Rex or Herdr on the phone | Rex is closed source with no Android server; Herdr lists no Android support |
| Hooks for states | Different in every agent, and edits the user's files; the open protocol needs neither |
| Every agent as a WeiAssist engine | Loses the agents' own interfaces, and each needs a bridge as large as dsh's |

## Decided

- **Workspaces keep running after WeiAssist is closed** (2026-12-24), as the AI gateway does, with a **Stop all** and a
  setting to end them with the app. The rule of 2026-11-09, closing the app ends everything, stays for sessions.
- **What counts is agents working together** (2026-12-24): cooperation, messages between agents, managing them, and showing
  it well. It has to work while WeiAssist and Termux are both alive; if Android ends them, that is fine. So no work on
  sleep, a locked screen or surviving the system.

- **Deleting a workspace asks about its files** (2026-12-24): a checkbox, off each time, as for conversations. Only the user
  can, in the app; `wei` has no command for it. The folder is moved to `~/.weiassist-os/trash` at once and emptied from there,
  after its programs have ended. `wei` refuses, before anything ends, a folder outside the home folder or reached through a
  link, hidden folders, `~/sessions`, `~/storage`, and one that shares files with another workspace.
- **The home folder can't be a workspace** (2026-12-24), nor one that holds it: everything is in it, so it could never be
  deleted. One from before stays usable until it is deleted, and its files stay.

## Phase 0: the phone trial

On the Realme RMX2121 (Android 12, 8 GB), from 2026-12-24. Everything is in `~/.weiassist-os` in Termux and
`/opt/weiassist-os` in Ubuntu, with a tmux server of its own.

- **All four start, as published:** Claude Code 2.1.358 (official installer), Codex 0.180.0 and Pi 1.11.0 (npm) in Ubuntu,
  agy in Termux. Claude Code took 42 s to install, Codex 39 s.
- **`wei` must be built for Android** (`GOOS=android`). The Linux build crashes in Termux: Go calls `faccessat2`, which
  Android's app filter forbids. The Android build runs in Termux and in Ubuntu.
- **Test inside Termux, not through `adb run-as`:** that has no such filter, so things pass there that fail in the app.
- **Agents get Ubuntu's own `/root`, not Termux's home** (no `--termux-home`), so their files don't mix with the user's.
- **Node of its own.** The npm in dsh's Ubuntu was broken by an earlier update of its Node (`setup-proot.sh`, fixed
  separately).
- **States:** `working` and `done` from all four; `blocked:permission` from Claude Code and agy, `blocked:auth` from Pi and
  agy. Codex sent nothing while it waited for its sign-in, and its permission question wasn't tried.
- **Resume:** Claude Code (`--resume`) and agy (`--conversation`) came back in their conversations, Claude Code about 11 s
  after the start. Codex and Pi print a resume command too; not tried.
- **Working together:** Claude Code, asked to, ran a prototype of `wei ask`; agy answered and Claude Code used the answer.
  A message to a Claude Code that waited for a permission was held.
- **Memory** (PSS, with proot): Claude Code about 130–150 MB, agy 260 MB, Codex 120 MB and Pi 150 MB not yet working.
  About 2.2 GB free with two Claude Codes and agy open. 37 Termux processes, more than Android 12's limit of 32, and none
  was ended so far.
- **An agent can outlive its terminal:** agy ignored the end of its tmux window and ran on unseen. `wei run` therefore
  ends everything in the pane's session, by force after 3 s.
- The screen-off test was dropped (see Decided). In what ran of it, 4 of 4 rounds of tasks passed.

Later the same day Codex and Pi moved out of Ubuntu, into Termux itself (see [The agents](#the-agents)).

## Phases 1–3 on the phone

On the same Realme, in the app, 2026-12-24:

- **The goal of phase 3:** Claude Code was told, in the message box, to have Codex review a file. Codex asked the user before it read the
  file and before it answered, found that the sum overflows for `[1e308, 1e308]`, and Claude Code changed the function and
  checked it. Antigravity asked Pi a question and passed the answer on.
- **Starting others:** Claude Code started a second one, which wrote and ran tests; the first ran them again before it reported.
  With 4 agents open it was refused, and said so instead of closing others.
- **Updating the app** with five agents open replaced `wei serve`, and all went on.
- **Ending tmux by force:** all panes showed as stopped; all four agents came back and knew what they had been told.
- **Not tested:** a tablet, another phone, a network where npm or Docker Hub is blocked (for Ubuntu there is a mirror to fall back on, not tried), and what Android does to many processes over hours.

## Phase 4 on the phone

2026-12-24, the same Realme: Claude Code found `phone` in `wei ls` and asked it twice; both went into one session in order, and the answers
came back word for word. The accessibility service was off on that phone at first; with it on, later that day:

- **The goal of phase 4:** Claude Code built a small web page, served it and had it used in Chrome; on the last build the report was right (0, 1 after
  "milk", 0 after "Delete all"). It also had Calculator work out 4821 × 37, key by key.
- Finding a bug through the phone is only half shown: Claude Code fixed one put there for the test, but the reports it had were wrong for another
  reason, the taps below.
- **Before "Delete all" the user is asked,** with who asks and what was typed. Allow, Cancel and Stop each did what they say, and the agent was
  told. After Cancel it didn't ask the phone again.
- A task longer than 90 s: Claude Code ended its turn, and the answer came to it as a message.

Found and fixed on the way:

- **The question never appeared with Antigravity** (nor could it with DeepSeek Harness, by the code; not tried): the card was drawn from a background thread, which
  Android refuses, and the task then waited for ever. Nothing was done without the user's yes. In v0.6.0 too.
- **Taps on buttons in web pages did nothing** in Chrome 158, though Chrome said they had. They are now a finger's tap.
- After a "no" the agent heard only that the task ended without an answer, and asked again.

**Not tested:** a task on a screen of its own (the shell backend was off, so these ran on the phone's main screen), and agents other than
Claude Code asking.

## The Go library demo (2026-12-24)

One plain prompt, typed on the phone, to one Claude Code: hire Codex, Pi and Antigravity, build a library app in Go, let them check each
other, leave it running, and borrow a book in it like a real person. 16 minutes to the final report. Pi's review found 7 bugs in
Antigravity's screens and 3 more in the fixes; the phone's assistant borrowed a book in Chrome and found 4 layout flaws, which were
fixed too. All four agents then slept: from 898 MB to 0. The user had to do two things: allow Antigravity its folder, and leave
WeiAssist once, because of the third bug below. Found in the rehearsal and the run, and fixed:

- An agent that used `wei send` for a review waited for ever for the answer.
- Answers stayed queued while the asker sat in `wei wait`, so it asked again.
- A second phone task in the same session waited for the user to leave WeiAssist: the Antigravity engine never said that a new run had
  begun. This held for ordinary phone sessions with Antigravity too.
