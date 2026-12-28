# 小维助手 WeiAssist 🐟 — 装在你 Android 手机上的 AI 助手

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: light)" srcset="docs/images/banner-zh-light.png">
    <img src="docs/images/banner-zh-dark.png" alt="小维助手（WeiAssist），开源的 Android AI 助手。AI 引擎：Pi 和 DeepSeek Harness。Linux 工具：Termux。">
  </picture>
</p>

<p align="center">
  <a href="https://github.com/zjw1918/WeiAssist/releases/latest"><img src="https://img.shields.io/github/v/release/zjw1918/WeiAssist?style=flat-square&label=release" alt="最新版本"></a>
  <a href="https://github.com/zjw1918/WeiAssist/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/zjw1918/WeiAssist/ci.yml?branch=main&style=flat-square&label=ci" alt="CI 状态"></a>
  <img src="https://img.shields.io/badge/platform-Android-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-Apache%202.0-blue?style=flat-square" alt="许可证：Apache 2.0"></a>
</p>

<p align="center"><a href="README.md">English</a> · <b>简体中文</b></p>

小维助手是一个开源的 AI 智能体，替你操作 Android 手机，中间没有服务器。它能使用你的应用、运行 Linux 命令、处理照片和文件，还能同时进行多个任务。不在手机旁边？用 Telegram 也能找它。这是一个研究和学习项目。

**AI 引擎由你选。** 智能体循环可以跑在内置的 [Pi](https://github.com/earendil-works/pi) 上，也可以跑在 [DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness) 或 Google 的 [Antigravity CLI](https://antigravity.google) 上（应用会帮你安装）。中间没有我们的服务器：应用直接连接你的 AI 服务，密钥只保存在手机上。

**新功能：手机上的编程智能体团队。** Claude Code、Codex、Pi 和 Antigravity 并排工作，互相发消息，互相检查。[详见下文](#智能体工作区)。

**可选：把手机变成 AI 网关。** 在设置中开启后，手机会在 Termux 里运行 [magpie](https://github.com/yetone/magpie)：用你的订阅和密钥登录一次，Pi、DeepSeek Harness、手机上的其他应用和局域网里的设备都能通过同一个 API 使用它们。[详见下文](#ai-网关magpie)。

[下载](https://github.com/zjw1918/WeiAssist/releases/latest) · [Termux 设置](docs/TERMUX.md) · [Telegram](docs/TELEGRAM.md) · [智能体工作区](#智能体工作区) · [AI 网关](#ai-网关magpie) · [语音输入](#语音输入) · [架构](docs/ARCHITECTURE.md) · [进度](docs/PROGRESS.md) · [路线图](docs/ROADMAP.md)（文档为英文）

## 安装

需要 Android 8.0 或更高版本。从 [Releases](https://github.com/zjw1918/WeiAssist/releases/latest) 下载 APK 并打开。Android 询问时，允许浏览器或文件管理器安装应用。

## 快速开始

1. 打开小维助手，连接一个 AI 服务：用账号登录（ChatGPT 直接登录或通过 Codex、SuperGrok 或 X Premium、GitHub Copilot、OpenRouter 等），或粘贴 API 密钥。如果 AI 网关已开启并登录，也可以点 **使用网关**。
2. 新建一个对话，问它点什么。
3. 可选，都在 **设置** 里：
   - **Linux 命令：** 按引导设置 [Termux](https://termux.dev)，它就能查资料、处理数据、写代码并运行。在小米/HyperOS 上，如果小维助手连不上 Termux，先打开一次 Termux。
   - **AI 引擎：** 继续用 Pi，或安装 DeepSeek Harness（需要 Termux，约 1.5 GB 空间，安装需 10–30 分钟）或 Antigravity（需要 Termux 和 arm64 手机，约 300 MB，一两分钟，另需 Google 账号）。之后在 **AI 服务** 中选择 Antigravity 作为来源，并在那里用 Google 登录。
   - **手机任务：** 打开它的无障碍服务，让它操作手机上的应用。
   - **Telegram：** 配对一个机器人，随时随地找它（[说明](docs/TELEGRAM.md)）。

## AI 引擎

| | **Pi** | **DeepSeek Harness** | **Antigravity** |
| --- | --- | --- | --- |
| 安装 | 内置 | 在 设置 → AI 引擎 一键安装；在 Termux 里装好 Ubuntu、Node.js 和 dsh | 在 设置 → AI 引擎 安装（直接在 Termux 中运行）；在 AI 服务 中选择它、用 Google 登录并选模型 |
| 能力 | 精简、快速的智能体循环 | 自带文件、bash、子智能体、网页抓取、技能和工作流 | 自带文件、命令、子智能体和网页搜索 |
| 模型 | 你的 AI 服务 | 你的 AI 服务 | 你的 Google 账号在 Antigravity 中可用的模型 |
| 版本 | 随应用附带 | 默认安装测试过的版本；也可以装更新的或任意版本，随时退回 | Google 当前发布的版本 |

Pi 和 DeepSeek Harness 使用同样的 AI 服务、密钥和登录。Antigravity 有自己的账号和模型，所以在 **AI 服务** 中它是与小维助手、网关并列的一个来源：选择它也就让它成为新会话的引擎。它的工具权限（无需询问即可做的事）在它的设置页面中。所有引擎都有应用的手机工具和安全检查。每个对话一直使用它开始时的引擎。

## 智能体工作区

<p align="center">
  <img src="docs/images/agent-workspaces.jpg" width="720"
    alt="左边是打开了小维助手的手机：Antigravity 在自己的终端里处理 Claude Code 发来的消息，上方是其他智能体的标签页。右边是 Claude Code、Codex、Pi 和 Antigravity 围成一圈，互相发送消息">
</p>

在手机上并排运行 Claude Code、Codex、Pi、Antigravity 和普通 Shell，每个都有自己的终端，还能像团队一样合作。你只要用平常的话跟其中一个说，例如：

> 用 Go 给我写一个图书馆应用。你当老板：雇 Codex 写后端，Pi 写借阅，Antigravity 做界面。让它们互相检查。做好后，像真人一样在这部手机上借一本书。

在我们的[演示视频](https://www.bilibili.com/video/BV1F12FzvEML)里，类似的一句话用 16 分钟变成了能用的应用：几个智能体分工写代码、互相检查，还在手机上亲自试用，一共找出并修好了 14 个问题。

- **它们能互相交流。** 一个智能体可以向另一个提问、检查它的工作，或再叫一个帮手。每条消息你都能看到。消息不会插进你正在输入的内容，也不会替你回答该由你决定的问题。
- **谁需要你，一眼就知道。** **工作区** 标签页显示谁在工作、谁已完成、谁在等你；小维助手不在前台时会发通知。
- **你允许后，它们能使用手机。** 打开 **允许智能体使用手机**，它们会直接打开并操作你的应用。你可以查看、暂停和停止，遇到发送、支付、删除会先问你。

开始使用：打开 **设置 → 智能体工作区**。应用会一步一步带你设置 Termux，每步只需点按，几分钟就好。然后点 **+**，选一个智能体，用你自己的账号登录；还没安装的会当场安装。Claude Code 还需要 Ubuntu，也会自动装好。

每个智能体用它自己的账号和套餐，不用你在小维助手里设置的 AI 服务。一个团队比单个智能体更快用完额度。

工作原理见 [docs/AGENT_OS.md](docs/AGENT_OS.md)（英文）。

## AI 网关（magpie）

AI 网关是可选的，它把你的手机变成 AI 网关。小维助手在 Termux 中安装并运行 [magpie](https://github.com/yetone/magpie) 官方的 Android 版本：你的服务商、订阅、路由和格式转换，集中在手机上。magpie 会自动更新。

- **一个开关，所有引擎。** 在小维助手的 **AI 服务 → AI 服务商来源** 里选 **WeiAssist**（在应用里设置的服务商）或 **网关**。选网关后，Pi 和 DeepSeek Harness 的每个请求都发给它。随时可以切回，两边各自记住自己的服务商和模型。Antigravity 不经过网关：它用自己的 Google 账号，用它开始的对话也一直用它。
- **你的订阅，处处可用。** 在网关的控制台登录一次（ChatGPT 等订阅，或 API 密钥）：助手、手机上的其他应用和局域网里的设备都用同样的账号。
- **每个模型用它自己的格式。** 网关原生支持 Anthropic Messages 或 OpenAI Responses 格式的模型，就用那个格式请求，思考、缓存和推理不经转换、完整保留。
- **给你的设备一个 API。** 兼容 OpenAI、Anthropic 和 Gemini：局域网里是 `http://<手机 IP>:3425/v1`，手机上是 `http://127.0.0.1:3425/v1`。任何工具和电脑都能直接用。

设置步骤：

1. 设置好 [Termux](docs/TERMUX.md)（设置 → Linux 命令）。
2. 在 **设置 → AI 网关** 中点 **安装**，然后打开 **开启网关**。关闭小维助手后它仍会运行。手机重启后，装有 [Termux:Boot](https://github.com/termux/termux-boot) 时会自动启动，否则在打开小维助手时启动（有的手机需要允许 Termux 自启动）。
3. 点 **打开控制台**，登录你的订阅或添加密钥。局域网里的设备需要网关密钥，也在那里创建。
4. 在小维助手里选 **AI 服务 → 网关**。

同一页面的 **更新** 会安装 magpie 的最新版本；magpie 运行时也会自己更新。它的密钥和登录保存在 Termux 中（`~/.config/magpie`），Termux 里的其他程序可以读取。

不开网关，小维助手照常可用。选用网关时如果它停了，助手会告诉你，不会自己换成其他服务商。

**用过 WeiAssist Gateway 应用？** 它已由 Termux 中的 magpie 取代。卸载它，按上面的步骤设置网关，并在控制台重新登录；小维助手会在同一个地址找到它。

## 语音输入

用说话代替打字，在应用里和 Telegram 语音消息中都可以。语音由你自己的 Apple Silicon Mac 上的一个小服务器用 MLX Whisper 转成文字，不使用手机自带的语音识别。

1. 在 Mac 上安装工具并启动服务器。第一次运行会下载模型（约 1.6 GB）。

   ```sh
   brew install uv ffmpeg
   git clone https://github.com/zjw1918/WeiAssist.git
   cd WeiAssist/tools/voice-server
   ./server.py
   ```

   如果 macOS 询问是否允许传入连接，请选择允许。
2. 在小维助手中打开 **设置 → 语音输入**，填入 Mac 的 IP 地址（可在“系统设置 → 网络”中查看），例如 `192.168.1.20`。点 **保存并测试**，应显示 **已连接**。
3. 选择你说的语言。选错的话，转出来的文字会是乱的。
4. 点输入框里的麦克风，说话，然后点 **完成**。文字会留在输入框里，由你检查后发送。在 Telegram 中直接发语音消息：机器人会显示它听到的内容，并立刻照做。

手机必须能连到 Mac，通常是在同一个 Wi-Fi 下。模型下载完成后，在该文件夹运行 `./install-launchd.sh`，服务器就会在每次登录时自动启动（`--uninstall` 可移除）。

服务器**没有密码**：同一网络中的任何人都能使用，请只在你信任的网络中运行。音频在每次请求后删除，转写内容不写入日志。更多说明：[tools/voice-server](tools/voice-server)（英文）。

## 演示

### 子智能体

<p align="center">
  <img src="docs/images/subagents-demo.gif" width="320"
    alt="DeepSeek Harness 会话用三个子智能体对比 Rust、Go 和 Zig：每个子智能体在自己的实时卡片里工作，显示用时、步数和当前步骤，顶部统计已完成的数量；三个都完成后，主智能体的对比表就是答案；“思考内容”里有每个子智能体的卡片、报告和它自己的工作过程">
</p>

用 DeepSeek Harness 时，一个任务可以同时运行多个子智能体。每个子智能体都有自己的实时卡片，显示它的思考、步骤、用时和报告。全部完成后才给出答案：主智能体的汇总，其余过程点开即可查看。

### 用 Telegram 找它

用 [BotFather](https://t.me/BotFather) 创建一个机器人，把它的 token 粘贴到 **设置 → Telegram**，再配对你的账号。每个聊天就是一个对话：回答实时显示，能收发照片和文件，有风险的操作前会先问你（✅ / ❌）。不需要服务器。详见 [docs/TELEGRAM.md](docs/TELEGRAM.md)。

<p align="center">
  <img src="docs/images/telegram-voice-demo.gif" width="480" alt="Mac 上的 Telegram 和手机并排：发一条语音询问电量；机器人显示它听到的内容，在手机的设置里操作，并回答电量为 100%">
</p>

它也能听懂语音消息：在你自己的 Apple Silicon Mac 上运行语音服务器即可，详见[语音输入](#语音输入)。应用里的麦克风用的也是这台服务器。

## 它能做什么

![小维助手的四个界面：DeepSeek Harness 会话里三个子智能体并行调研；全部完成后汇总成一张对比表；设置里的 AI 引擎选择（Pi 或 DeepSeek Harness）；以及它用 Go 写好、测试通过并在 tmux 里运行的 Web 服务](docs/images/showcase.png)

- **三个 AI 引擎：** 内置的 Pi，或在 Termux 中运行的 DeepSeek Harness 和 Google 的 Antigravity，都有同样的手机工具和安全检查（[详见](#ai-引擎)）。
- **多家 AI 服务：** Pi 支持的所有聊天模型服务商（OpenAI、Anthropic、Google、DeepSeek、OpenRouter、Amazon Bedrock、Azure 等 30 多家），以及任何兼容 OpenAI 的服务（Ollama、vLLM、LM Studio 等）。用 Antigravity 时，是你 Google 账号的模型。
- **手机上的 AI 网关：** 有了 Termux 中的 magpie，你的订阅和密钥通过同一个 API 服务所有引擎、其他应用和局域网（[详见](#ai-网关magpie)）。
- **照片和文件：** 发给它图片、PDF 和文档；它也会把做好的文件发回给你。
- **手机上的 Linux：** 有了 Termux，它能上网查资料、分析数据、构建和运行代码，长任务在 `tmux` 里持续运行。
- **长任务运行中也能调整：** 你的消息会在模型的下一步送达。如果这一步是一条看起来卡住的长命令，点 **立即读取**，命令转到后台继续运行，模型就能读到你的话、检查进度并及时调整。
- **同时进行多个对话，** 每个都在后台运行、保留历史；还有一个总管对话，可以用打字或语音替你开始、查看和停止它们。
- **手机任务：** 它能操作你的应用，遇到发送、支付、删除这类操作会先问你。在手机上完成一次无线调试配对后（不需要电脑或 root），每个任务都有自己的虚拟屏幕，可以多个任务同时运行，不影响你使用手机。
- **智能体工作区：** Claude Code、Codex、Pi、Antigravity 和 Shell 在 Termux 中并排运行，像团队一样合作。默认关闭（[详见](#智能体工作区)）。
- **中英文界面。**

## 隐私与安全

- 小维助手没有服务器。你的消息、附件、命令输出，以及手机任务中相关的屏幕内容，只会发给你选择的 AI 服务。密码输入框的内容永远不会发出。
- 登录信息只保存在手机上，用 Android Keystore 加密。DeepSeek Harness 通过应用访问你的 AI 服务，自己不持有任何密钥。Antigravity 的 Google 登录由它自己保存在 Termux 中。
- 无论用哪个引擎，发送、支付、删除这类操作前都会先问你；随时可以停止。
- AI 网关（magpie）的登录保存在 Termux 中，Termux 里的其他程序可以读取；小维助手不会把自己的密钥复制过去。手机上的任何应用都能不带密钥使用网关；其他设备需要网关密钥。

更多见 [SECURITY.md](SECURITY.md)。

## 文档

| 目标 | 从这里开始 |
| --- | --- |
| 设置 Linux 命令 | [docs/TERMUX.md](docs/TERMUX.md) |
| 用 Telegram 找它 | [docs/TELEGRAM.md](docs/TELEGRAM.md) |
| 使用 AI 网关 | [AI 网关](#ai-网关magpie) · [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md#where-the-ai-providers-come-from) |
| 并排运行编程智能体 | [智能体工作区](#智能体工作区) · [docs/AGENT_OS.md](docs/AGENT_OS.md) |
| 了解整体架构 | [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) |
| 看已完成和接下来的工作 | [docs/PROGRESS.md](docs/PROGRESS.md) · [docs/ROADMAP.md](docs/ROADMAP.md) |
| 参与贡献 | [CONTRIBUTING.md](CONTRIBUTING.md) |

## 开发

需要：Android SDK（platform 37）、[`.nvmrc`](.nvmrc) 指定版本的 Node 和 npm、[`wei/go.mod`](wei/go.mod) 指定版本的 Go，以及 JDK。

```bash
./gradlew assembleDebug          # 同时打包 Pi（pi-host/）和 DeepSeek Harness 桥接（dsh-host/）
./gradlew testDebugUnitTest lint
cd pi-host && npm test           # 内置智能体的端到端测试
cd wei && go test .              # 运行智能体工作区的程序（需要 tmux）
cd dsh-host && npm test          # dsh 桥接测试；设置 DSH_RUN 和 DSH_HOME 后针对真实的 dsh 运行
```

推送版本标签（`git tag v0.5.0 && git push origin v0.5.0`）后，Release 工作流会构建并签名 APK。本地的
`assembleRelease` 只有找到 `keystore.properties`（在 `WEIASSIST_SIGNING` 指定的位置，或
`~/.android/weiassist-release/`）时才会签名。

## 许可证

[Apache License 2.0](LICENSE)。附带的第三方软件见 [NOTICE](NOTICE)。

感谢 [Pi](https://github.com/earendil-works/pi)（MIT，Mario Zechner）、[magpie](https://github.com/yetone/magpie)（MIT，yetone；按需安装到 Termux，不随应用附带）、[DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness)（MIT，DeepSeek；按需安装到 Termux，不随应用附带）、Google 的 [Antigravity CLI](https://antigravity.google)（按需安装到 Termux，不随应用附带）和 [Termux](https://termux.dev)。产品名称和标志归其各自所有者；小维助手与任何 AI 服务商均无关联。
