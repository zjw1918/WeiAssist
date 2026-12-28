# WeiAssist 🐟 — Your AI assistant, on your Android phone

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: light)" srcset="docs/images/banner-light.png">
    <img src="docs/images/banner-dark.png" alt="WeiAssist (小维助手), an open-source AI agent for Android. AI engines: Pi and DeepSeek Harness. Linux tools: Termux.">
  </picture>
</p>

<p align="center">
  <a href="https://github.com/zjw1918/WeiAssist/releases/latest"><img src="https://img.shields.io/github/v/release/zjw1918/WeiAssist?style=flat-square&label=release" alt="Latest release"></a>
  <a href="https://github.com/zjw1918/WeiAssist/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/zjw1918/WeiAssist/ci.yml?branch=main&style=flat-square&label=ci" alt="CI status"></a>
  <img src="https://img.shields.io/badge/platform-Android-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-Apache%202.0-blue?style=flat-square" alt="License: Apache 2.0"></a>
</p>

<p align="center"><b>English</b> · <a href="README.zh-CN.md">简体中文</a></p>

WeiAssist is an open-source AI agent that operates your Android phone for you, with no server in between. It uses
your apps, runs Linux commands, works with photos and files, and keeps several tasks going at once. Away from your
phone? Talk to it from Telegram. It is a research and study project.

**You choose the engine.** The agent loop runs on [Pi](https://github.com/earendil-works/pi), built in, or on
[DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness) or Google's
[Antigravity CLI](https://antigravity.google), which the app installs for you. There are no servers of ours in
between: the app talks to your provider directly, and your keys stay on the phone.

**New: a team of coding agents on your phone.** Claude Code, Codex, Pi and Antigravity work side by side, write to
each other and check each other's work. [More below](#agent-workspaces).

**Optional: your phone as an AI gateway.** Turn it on in Settings and the phone runs
[magpie](https://github.com/yetone/magpie) in Termux: sign in once with your subscriptions and keys, and Pi, DeepSeek Harness, every app
on the phone and every device on your network can use them through one API. [More below](#ai-gateway-magpie).

[Download](https://github.com/zjw1918/WeiAssist/releases/latest) · [Termux setup](docs/TERMUX.md) ·
[Telegram](docs/TELEGRAM.md) · [Agent workspaces](#agent-workspaces) · [AI gateway](#ai-gateway-magpie) · [Voice input](#voice-input) · [Architecture](docs/ARCHITECTURE.md) · [Progress](docs/PROGRESS.md) ·
[Roadmap](docs/ROADMAP.md)

## Install

Needs Android 8.0 or newer. Download the APK from [Releases](https://github.com/zjw1918/WeiAssist/releases/latest)
and open it. Allow installs from your browser or file manager when Android asks.

## Quick start

1. Open WeiAssist and connect an AI provider: sign in with an account (ChatGPT directly or through Codex, SuperGrok or X Premium, GitHub Copilot, OpenRouter and others) or paste an API key.
   Or, with the AI gateway on and signed in, tap **Use Gateway**.
2. Start a conversation and ask something.
3. Optional, under **Settings**:
   - **Linux commands:** a guided [Termux](https://termux.dev) setup, so it can look things up, work with data and
     write and run code. On Xiaomi/HyperOS, open Termux once if WeiAssist can't reach it.
   - **AI engine:** keep Pi, or set up DeepSeek Harness (needs Termux, about 1.5 GB and 10–30 minutes) or Antigravity (needs
     Termux and an arm64 phone, about 300 MB, a minute or two, and a Google account). Then choose Antigravity as the
     source in **AI providers**, and sign in with Google there.
   - **Phone tasks:** turn on its accessibility service to let it use apps.
   - **Telegram:** pair a bot to talk to it from anywhere ([guide](docs/TELEGRAM.md)).

## AI engines

| | **Pi** | **DeepSeek Harness** | **Antigravity** |
| --- | --- | --- | --- |
| Setup | Built in | One tap in Settings → AI engine; installs Ubuntu, Node.js and dsh in Termux | Install in Settings → AI engine (runs natively in Termux); choose it, sign in with Google and pick its model in AI providers |
| What it brings | Minimal, fast agent loop | Its own files, bash, subagents, web fetch, skills and workflows | Its own files, commands, subagents and web search |
| Models | Your providers | Your providers | The ones your Google account offers in Antigravity |
| Version | Bundled | The tested version by default; install a newer or any version, and go back | Google's current release |

Pi and DeepSeek Harness use the same providers, keys and sign-ins. Antigravity has its own account and models, so in
**AI providers** it is a source of its own beside WeiAssist and the Gateway: choosing it also makes it the engine of new
sessions. Its tool permission (what it does without asking) is in its setup screen. All of them get the app's phone tools and safety checks. Each conversation keeps the
engine it started with.

## Agent workspaces

<p align="center">
  <img src="docs/images/agent-workspaces.jpg" width="720"
    alt="On the left, a phone with WeiAssist open: Antigravity works in its own terminal on a message it got from Claude Code, with tabs for the other agents. On the right, Claude Code, Codex, Pi and Antigravity in a circle, sending messages to each other">
</p>

Run Claude Code, Codex, Pi, Antigravity and plain shells side by side on the phone, each in its own terminal, and let
them work as a team. You talk to one of them in plain words, for example:

> Build me a library app in Go. You are the boss: hire Codex for the backend, Pi for the loans and Antigravity for the
> screens. Let them check each other's work. When it is ready, borrow a book in it on this phone, like a real person would.

In our [demo film](https://youtu.be/oZPkqQMJWwQ), a request like this one became a working app in 16
minutes: the agents split the work, checked each other's code and tried the app on the phone, and 14 problems were found and fixed.

- **They talk to each other.** An agent can ask another one, review its work or start a helper. You can read every
  message. One never lands in the middle of what you are typing, or answers a question meant for you.
- **You see who needs you.** The **Workspaces** tab shows who is working, done or waiting for you, and a notification
  tells you when WeiAssist isn't in front.
- **They can use the phone, if you let them.** Turn on **Let agents use the phone**, and they open and operate your apps
  themselves. You can watch, pause and stop it, and Send, Pay or Delete is asked first.

To start, turn on **Settings → Agent workspaces**. The app takes you through Termux one tap at a time, in a few minutes. Then
tap **+**, choose an agent and sign in to it with your own account; one that isn't installed yet is installed there. Claude
Code also needs Ubuntu, which is set up for it.

Each agent uses its own account and plan, not the providers you set up in WeiAssist. A team uses up a plan faster than one agent.

How it works: [docs/AGENT_OS.md](docs/AGENT_OS.md).

## AI gateway (magpie)

The AI gateway is optional: it turns your phone into an AI gateway. WeiAssist installs
[magpie](https://github.com/yetone/magpie)'s own Android build in Termux and runs it there: your providers,
subscriptions, routing and format translation in one place, on the phone. magpie updates itself.

- **One switch for both engines.** In WeiAssist, **AI providers → AI providers from** picks **WeiAssist** (the
  providers you set up in the app) or **Gateway**. With Gateway, Pi and DeepSeek Harness both send every request to
  it. Switch back any time; each side keeps its own provider and model. Antigravity doesn't use the gateway: it
  brings its own Google account, and conversations started with it stay with it.
- **Your subscriptions, everywhere.** Sign in once in the gateway's console (ChatGPT and more, or API keys): the
  assistant, the other apps on your phone and the devices on your network all use the same accounts.
- **Each model in its own format.** A model the gateway serves natively in Anthropic's Messages or OpenAI's
  Responses format is asked in that format, so thinking, caching and reasoning come through untranslated.
- **One API for your devices.** OpenAI-, Anthropic- and Gemini-compatible, at `http://<phone's IP>:3425/v1` on
  your network and `http://127.0.0.1:3425/v1` on the phone. Point any tool or computer at it.

To set it up:

1. Set up [Termux](docs/TERMUX.md) (Settings → Linux commands).
2. In **Settings → AI gateway**, tap **Install**, then turn **Gateway on**. It keeps running when WeiAssist is
   closed. After a restart it starts again with [Termux:Boot](https://github.com/termux/termux-boot) if you have it,
   otherwise when you open WeiAssist (allow Termux to auto-launch on phones that ask).
3. Tap **Open console** and sign in to your subscriptions or add keys. Devices on your network need a gateway key,
   made there too.
4. In WeiAssist, choose **AI providers → Gateway**.

**Update** in the same screen installs magpie's newest release; magpie also updates itself while it runs. Its keys
and sign-ins are kept in Termux (`~/.config/magpie`), where other programs in Termux can read them.

WeiAssist works without it. If the gateway stops while it is chosen, the assistant says so and doesn't switch to
other providers by itself.

**Used the WeiAssist Gateway app?** It is replaced by magpie in Termux. Uninstall it, set the gateway up as above and
sign in again in the console; WeiAssist finds it at the same address.

## Voice input

Speak instead of typing, in the app and in Telegram voice messages. Speech is transcribed by a small server on your
own Apple Silicon Mac, using MLX Whisper; the phone's speech recognizer isn't used.

1. On the Mac, install the tools and start the server. The first run downloads the model (about 1.6 GB).

   ```sh
   brew install uv ffmpeg
   git clone https://github.com/zjw1918/WeiAssist.git
   cd WeiAssist/tools/voice-server
   ./server.py
   ```

   If macOS asks whether to allow incoming connections, allow them.
2. In WeiAssist, open **Settings → Voice input** and enter the Mac's IP address (System Settings → Network shows it),
   for example `192.168.1.20`. Tap **Save and test**; it should say **Connected**.
3. Choose the language you speak. If it is set wrong, speech comes out as nonsense.
4. Tap the mic in a message box, speak, and tap **Done**. The text waits in the box for you to check and send. In
   Telegram, send a voice message: the bot shows what it heard and acts on it right away.

The phone must be able to reach the Mac, normally on the same Wi-Fi. To start the server at every login, once the
model has downloaded, run `./install-launchd.sh` in that folder (`--uninstall` removes it).

The server has **no password**: anyone on your network can use it, so run it only on a network you trust. Audio is
deleted after each request and transcripts aren't logged. More: [tools/voice-server](tools/voice-server).

## Demos

### Subagents

<p align="center">
  <img src="docs/images/subagents-demo.gif" width="320"
    alt="A DeepSeek Harness session asked to compare Rust, Go and Zig with three subagents: each subagent works in its own live card with its time, steps and current step while the header counts how many are done; once all three are done the orchestrator's comparison table is the answer, and the Thinking and steps sheet shows each subagent's card with its report and its own work">
</p>

With DeepSeek Harness, a task can run several subagents at once. Each one gets its own live card showing its
reasoning, steps, time and report. The answer comes once all of them are done: the orchestrator's summary, with the
rest of its work a tap away.

### Talk to it from Telegram

Create a bot with [BotFather](https://t.me/BotFather), paste its token in **Settings → Telegram** and pair your account. Each chat is a
conversation; it streams answers, takes photos and files, and asks you (✅ / ❌) before anything risky. No server
needed. Details: [docs/TELEGRAM.md](docs/TELEGRAM.md).

<p align="center">
  <img src="docs/images/telegram-voice-demo.gif" width="480"
    alt="Telegram on a Mac and the phone side by side: a voice message asks for the battery level; the bot shows what it heard, works in Settings on the phone, and answers that the battery is at 100%">
</p>

It understands voice messages too, if you run the voice server on your own Apple Silicon Mac: see
[Voice input](#voice-input). The same server powers the mic in the app.

## What it can do

![Four WeiAssist screens: a DeepSeek Harness session with three subagents researching in parallel; its answer once they are done, one comparison table; Settings with the AI engine choice, Pi or DeepSeek Harness; and a Go web service it wrote, tested and left running in tmux](docs/images/showcase.png)

- **Three AI engines:** Pi built in, or DeepSeek Harness or Google's Antigravity in Termux, all with the same phone
  tools and safety checks ([more](#ai-engines)).
- **Many providers:** every provider Pi has with chat models (OpenAI, Anthropic, Google, DeepSeek, OpenRouter, Amazon Bedrock, Azure and over 30 more), and any
  OpenAI-compatible server (Ollama, vLLM, LM Studio…). With Antigravity, the models of your Google account.
- **An AI gateway on the phone:** with magpie in Termux, your subscriptions and keys serve every engine, your other
  apps and your network through one API ([more](#ai-gateway-magpie)).
- **Steer long tasks while they run:** a message reaches the model at its next step. If that step is a long command
  that looks stuck, **Read now** moves it to the background so the model can read you, check on it and adjust.
- **Photos and files:** send images, PDFs and documents; it sends back the files it makes.
- **Linux on the phone:** with Termux it browses, analyzes data, and builds and runs code, with long jobs kept
  running in `tmux`.
- **Several conversations at once,** each in the background with its own history, plus a supervisor that starts,
  checks and stops them for you, by typing or by voice.
- **Phone tasks:** it can use your apps, and asks before anything like Send, Pay or Delete. After one Wireless
  debugging pairing, on the phone itself (no computer or root), each task gets its own virtual screen, so several can
  run side by side while you use the phone.
- **Agent workspaces:** Claude Code, Codex, Pi, Antigravity and shells side by side in Termux, working as a team.
  Off by default ([more](#agent-workspaces)).
- **English and Chinese UI.**

## Privacy and safety

- WeiAssist has no servers. Your messages, attachments, command output and, for phone tasks, the relevant screen
  go only to the AI provider you chose. Password fields are never sent.
- Sign-ins are stored only on the phone, encrypted with the Android Keystore. DeepSeek Harness reaches your
  provider through the app and never holds a key. Antigravity keeps its own Google sign-in, in Termux.
- Before anything like Send, Pay or Delete, it asks you, whichever engine is running. Stop works at any time.
- The AI gateway (magpie) keeps its own sign-ins, in Termux, where other programs in Termux can read them; WeiAssist
  never copies its keys there. Any app on the phone can use the gateway without a key; other devices need a gateway
  key.

More in [SECURITY.md](SECURITY.md).

## Documentation

| Goal | Start here |
| --- | --- |
| Set up Linux commands | [docs/TERMUX.md](docs/TERMUX.md) |
| Talk to it from Telegram | [docs/TELEGRAM.md](docs/TELEGRAM.md) |
| Use the AI gateway | [AI gateway](#ai-gateway-magpie) · [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md#where-the-ai-providers-come-from) |
| Run coding agents side by side | [Agent workspaces](#agent-workspaces) · [docs/AGENT_OS.md](docs/AGENT_OS.md) |
| Understand how it fits together | [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) |
| See what's done and what's next | [docs/PROGRESS.md](docs/PROGRESS.md) · [docs/ROADMAP.md](docs/ROADMAP.md) |
| Contribute | [CONTRIBUTING.md](CONTRIBUTING.md) |

## Development

Requirements: Android SDK (platform 37), Node per [`.nvmrc`](.nvmrc) with npm, Go per [`wei/go.mod`](wei/go.mod), and a JDK.

```bash
./gradlew assembleDebug          # bundles Pi (pi-host/) and the DeepSeek Harness bridge (dsh-host/)
./gradlew testDebugUnitTest lint
cd pi-host && npm test           # the bundled agent, end to end
cd wei && go test .              # the program that runs the agent workspaces (needs tmux)
cd dsh-host && npm test          # the dsh bridge; set DSH_RUN and DSH_HOME to run it against a real dsh
```

Releases are built and signed by the Release workflow when a version tag is pushed
(`git tag v0.5.0 && git push origin v0.5.0`). Locally, `assembleRelease` signs only when it finds a
`keystore.properties` (at `WEIASSIST_SIGNING`, or in `~/.android/weiassist-release/`).

## License

[Apache License 2.0](LICENSE). Bundled third-party software is listed in [NOTICE](NOTICE).

Thanks to [Pi](https://github.com/earendil-works/pi) (MIT, Mario Zechner), [magpie](https://github.com/yetone/magpie)
(MIT, yetone; installed in Termux on request, not bundled),
[DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness) (MIT, DeepSeek; installed in Termux on request,
not bundled), Google's [Antigravity CLI](https://antigravity.google) (installed in Termux on request, not bundled)
and [Termux](https://termux.dev). Product names and logos are trademarks of their owners; WeiAssist is
not affiliated with any AI provider.
