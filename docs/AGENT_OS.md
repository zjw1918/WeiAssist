# Agent workspaces: WeiAssist as an Android agent OS

Status: **being built** on `feat/agent-os` (2026-12-24). [Architecture](ARCHITECTURE.md) describes what exists today.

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
  tab, no process and no setup.
- `SessionManager`, `SessionStore`, `SessionReducer` and the `AgentCore` contract are not touched in phases 1–3.
- Existing code changes in five known places only, each its own commit with the existing tests passing:

| Place | Change | Phase |
|---|---|---|
| `Home.kt` | one more tab when the feature is on | 1 |
| `Termux.kt`, `sync_lock` | count the workspaces' tmux, as it counts magpie's | 1 |
| `setup-proot.sh` | the Ubuntu steps move to a script that dsh and the workspaces share | 2 |
| `McpServer.kt` | moves out of `:core-agy` so both can use it | 4 |
| `Gateway.kt` | "needs you" messages and `/agents` | 5 |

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

**Not tested: anything on a phone**, `blocked:permission`, and Rex's resume protocol from agy (it sent no resume command).

## How it fits together

```
 WeiAssist app                                Termux (keeps running without the app)
┌───────────────────────────────┐            ┌──────────────────────────────────────────────────┐
│ :app        Workspaces tab    │  loopback  │ wei serve    panes, layout, states, messages,     │
│ :workspace  state, link       │◀──────────▶│              rules; the only one that writes them │
│ :terminal   draws a terminal  │  + token   │   ├─ tmux (its own server): one window per pane   │
│                               │            │   │    ├─ wei run ─ agy            (Termux)       │
│ phone tools over MCP (phase 4)│◀───────────│   │    ├─ wei run ─ proot ─ claude (Ubuntu)       │
│   before_tool · PhoneTools    │  per-pane  │   │    └─ wei run ─ proot ─ codex  (Ubuntu)       │
└───────────────────────────────┘  token     │   └─ wei …     the CLI people and agents use      │
                                             └──────────────────────────────────────────────────┘
```

As in Rex, the server owns the work and the app is a client. If Android kills the app, the agents carry on and can still
reach each other.

### `wei`: one small program, three jobs

- **`wei run -- <agent>`** starts the agent on a terminal of its own inside the tmux window and passes everything through.
  It answers the status question, reports each state to `wei serve`, and notices when the user is typing.
- **`wei serve`** keeps the list of panes, the layout, states and message queues, on disk under `~/.weiassist-os/`. It
  starts tmux windows, and pushes events to the app.
- **`wei <command>`** is the CLI, over a Unix socket.

It is written in Go and built for Android, and that one file runs in Termux and in Ubuntu (tested). The API carries a revision
number and `wei api` describes it, as Rex does, so the app and `wei` can be updated separately.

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

## How agents work together

Rex has no messages between agents: they type into each other's terminals and read the screen. Here `wei` puts a small
queue in front of that, so a message never lands in the wrong place.

```sh
wei ls                                              # panes, agents, states
wei spawn claude --name reviewer "Review the diff"  # a new pane; --tab for a new tab
wei ask reviewer "Is the locking right?"            # send, wait until it is done, print its last screen
wei send builder "Reviewed: fix line 40"            # send and go on
wei wait builder --until done,blocked
wei read builder --lines 80
```

When a message is delivered depends on the receiver:

- **`idle` or `done`:** typed in as one paste and sent, marked `[message from reviewer]`.
- **`working`:** queued until it is done.
- **`blocked`:** never typed: it could answer a permission question. It waits until the user has answered.
- **`unknown`, or the user has typed something not yet sent:** held, and shown in the pane.

Agents learn this from a short skill, installed per agent only when the user agrees, and by adding to their files, not
replacing them. `WEI_PANE` tells an agent which pane it is in.

**Limits**, so agents can't run away with the user's plan: 3 live agents by default (the phone decides, see phase 0), an
agent started by an agent can't start more, 20 messages between two panes without the user, and **Stop all** in the
notification. An agent's message is another agent's words, not the user's: the skill says so, and it never counts as
permission.

## The agents

| Agent | Where it runs | Why | Sign-in |
|---|---|---|---|
| Antigravity | Termux | Google ships an Android build; WeiAssist installs it already | its own |
| Claude Code | Ubuntu (proot) | No Android build, and see below | its own, in its terminal |
| Codex | Ubuntu (proot) | No Android build | its own, in its terminal |
| Pi (CLI) | Ubuntu (proot) | Same Node as dsh | its own |
| Shell | Termux or Ubuntu | | |

Ubuntu is the one DeepSeek Harness uses, so whoever has dsh has most of it. An agent is a small profile (how to install,
start, resume and give it tools), so another one is a new profile, not new code in the app.

**Claude Code must stay as published.** [Anthropic's terms](https://code.claude.com/docs/en/legal-and-compliance) say
"The Claude Code binary must not be modified" and that sign-in must go through Anthropic's own flow. So WeiAssist uses the
official installer in Ubuntu and never sees the account. The community ports for Termux are ruled out where they change
the binary. The page also has conditions for products that offer Claude Code: read them again before a release.

**No sandbox.** Codex's sandbox doesn't work on Android according to the community ports, as dsh's doesn't. WeiAssist
does not switch an agent's own permission questions off; the user can, in that agent.

## On screen

- **Workspaces tab:** agents by what they need: Needs you, Failed, Done, Working; then the workspaces.
- **Phone:** one pane at a time, full width. A strip of tabs and panes with their states; swipe for the next pane.
- **Tablet or landscape:** real splits, drag to resize.
- **Keys:** a bar with Esc, Tab, Shift+Tab, Ctrl, arrows, Enter; a message box for longer text and the voice input that
  exists already.
- **Terminal drawing:** Termux's `terminal-emulator` and `terminal-view`, which their maintainer
  [confirms are Apache 2.0](https://github.com/termux/termux-app/discussions/4642) (Termux itself is GPL: nothing else is
  taken). [Chompy](https://github.com/jeffarese/chompy), an Android client for Rex, uses that view with Ghostty's engine:
  a good reference, and the upgrade path if drawing isn't good enough.

## Using the phone (phase 4)

Each pane can be given WeiAssist's phone tools over MCP, off by default, switched on per pane by the user. This is the
server agy uses today: an address and token per pane, every call through `before_tool`, then `PhoneTools`. So Send, Pay
and Delete still ask the user, whichever agent it is. Each pane gets its own virtual screen; the limit of 3 is shared
with phone sessions. It needs the app running, unlike the rest.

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
| HyperOS freezes Termux | A running Termux task and "No restrictions" for battery, as for dsh |
| Memory: several agents, plus proot | A limit from the phone's memory; say which agent was ended and offer Resume |
| proot is slower | Measure start and typing delay in phase 0 |

After a reboot nothing runs. Layout, folders and conversation ids are saved, and each pane offers **Resume** (for example
`claude --resume <id>`). It doesn't resume by itself until the user turns that on for an agent, as with Rex's trust rules.

## Steps

Each ends with something usable, and the next starts only when it works on the Realme.

| Phase | What | Done when |
|---|---|---|
| **0. Try it on the phone** (done) | Scripts only, no app code: the four agents, `wei run`, memory | Two agents work side by side and all report states |
| **1. One terminal** | `:terminal`, `:workspace`, `wei`, the tab; a shell and agy | Close the app during a task, reopen, and it is all there. All existing tests pass |
| **2. Many agents** | Tabs, panes, states, Needs you, notifications; Claude Code, Codex and Pi installed from the app | Two Claude Codes and an agy at once, and the right one says it needs you |
| **3. Working together** | The queue, `ask`, `spawn`, limits, the skill | One agent has another review its work and acts on the answer, with no help |
| **4. The phone** | Phone tools per pane | Claude Code builds an app, opens it on its own screen and tests it |
| **5. Everywhere** | Resume, Telegram, the supervisor, then other machines | |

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
