package com.lanqi.weiassist.agent

import com.lanqi.weiassist.core.ToolNames
import org.json.JSONObject

/**
 * Pure transitions of one session for Pi's messages about it: (session, message) → session.
 * No Android, no Pi, no I/O, so every transition is unit-tested (SessionReducerTest).
 */
object SessionReducer {
    const val MAX_TRACE = 300
    /** Items kept in memory per session; older ones stay in the saved file only. */
    const val MAX_ITEMS = 400

    /** [friendly] turns a provider error into advice for the user (localized by the caller). */
    /** A subagent's own events (DeepSeek Harness marks them with its id): they go to its section, see [subagent]. */
    private val SUBAGENT_EVENTS = setOf(
        "thinking_start", "thinking_delta", "thinking_end", "text_delta", "assistant_end", "tool_start", "tool_end", "subagent_status", "decision",
    )

    /** How dsh's settlement notice introduces the subagent's closing text. */
    const val CLOSING = "Its closing message:"

    /** What a step keeps of its tool's output: its first line, whole enough to read a fetched page's address. */
    const val RESULT_MAX = 300

    fun resultLine(output: String) = output.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim().take(RESULT_MAX)

    /** Of a long command output, the first lines and the last ones are kept, the rest a gap line ([OUTPUT_GAP]). */
    const val OUTPUT_HEAD = 20
    const val OUTPUT_TAIL = 80
    const val OUTPUT_LINE_MAX = 300

    /** A gap in a kept output: "⋯ N" on a line of its own, N the lines left out. */
    val OUTPUT_GAP = Regex("""^⋯ (\d+)$""")

    /** What a step keeps of its tool's output to show whole: a command's (bash), clipped; nothing for other tools. */
    fun stepOutput(tool: String, output: String): String {
        if (tool != "bash") return ""
        val lines = output.trimEnd().lines().dropWhile { it.isBlank() }.map { if (it.length > OUTPUT_LINE_MAX) it.take(OUTPUT_LINE_MAX) + "…" else it }
        if (lines.isEmpty()) return ""
        val kept = if (lines.size <= OUTPUT_HEAD + OUTPUT_TAIL + 1) lines
        else lines.take(OUTPUT_HEAD) + "⋯ ${lines.size - OUTPUT_HEAD - OUTPUT_TAIL}" + lines.takeLast(OUTPUT_TAIL)
        return kept.joinToString("\n")
    }

    /** At most this many of a subagent's own items are kept. */
    const val MAX_SUBAGENT_ITEMS = 200

    fun reduce(s: SessionState, m: JSONObject, now: Long, friendly: (String) -> String = { it }): SessionState =
        m.optString("subagent").takeIf { it.isNotEmpty() && m.optString("type") in SUBAGENT_EVENTS }
            ?.let { subagent(s, it, m, now) } ?: own(s, m, now, friendly)

    /** The tool an event is about, by its bare name: steps, labels and saved chats don't carry the native_ prefix. */
    private fun toolOf(m: JSONObject) = ToolNames.bare(m.optString("tool"))

    private fun decisionOf(m: JSONObject) = Decision(m.optString("label"), m.optBoolean("allowed"))

    /** [items] with [d] on the open step the app asked about: the one with the event's tool and arguments, else the tool's last. */
    private fun decided(items: List<ChatItem>, m: JSONObject, d: Decision): List<ChatItem> {
        val detail = stepDetail(toolOf(m), m.optJSONObject("args"))
        fun last(match: (ChatItem.Step) -> Boolean) =
            items.indexOfLast { it is ChatItem.Step && it.ok == null && it.tool == toolOf(m) && it.decision == null && match(it) }
        val i = last { it.detail == detail }.takeIf { it >= 0 } ?: last { true }
        return if (i < 0) items else items.toMutableList().also { it[i] = (it[i] as ChatItem.Step).copy(decision = d) }
    }

    private fun own(s: SessionState, m: JSONObject, now: Long, friendly: (String) -> String): SessionState = when (m.optString("type")) {
        // Text after reasoning: the reasoning is over even if its end got lost.
        "text_delta" -> s.endThinking(null, now).copy(streaming = s.streaming + m.optString("delta"))
        "thinking_start" -> s.endThinking(null, now).copy(thinking = "", thinkingSince = now)
        "thinking_delta" -> s.copy(thinking = s.thinking + m.optString("delta"), thinkingSince = s.thinkingSince ?: now)
        "thinking_end" -> s.endThinking(m.optString("text"), now)
        "assistant_end" -> {
            val text = m.optString("text").ifEmpty { s.streaming }
            // After Stop, Pi's last request fails on the aborted signal: that is the stop, not an error to show.
            val err = if (m.optString("stopReason") == "error" && s.busy) friendly(m.optString("errorMessage")) else null
            var n = s.endThinking(null, now).copy(streaming = "", error = err ?: s.error)
                .countUsage(m.optJSONObject("usage"), "${m.optString("provider")}/${m.optString("model")}")
                .context(contextOf(m.optJSONObject("usage")), 0)
            if (text.isNotBlank()) n = n.add(ChatItem.Assistant(text), now).preview(Markdown.plain(text), now)
            if (err != null) n = n.add(ChatItem.Error(err), now).preview(err, now, error = true)
            n.trace("assistant_end · ${m.optString("provider")}/${m.optString("model")} · stop=${m.optString("stopReason")} · tokens=${m.optJSONObject("usage")?.optInt("totalTokens")}")
        }
        "tool_start" -> {
            val args = m.optJSONObject("args")
            val app = if (toolOf(m) == "open_app") args?.optString("app") else null
            // The agent's plan, from either core's todo_write (each call is the whole list).
            val plan = if (toolOf(m) == "todo_write") Plan.parse(args)?.let { Plan.carry(s.summary.plan, it) } else null
            s.endThinking(null, now).add(step(toolOf(m), args), now)
                .copy(run = s.run?.let { it.copy(steps = it.steps + 1) })
                .let { if (app != null) it.copy(summary = it.summary.copy(app = app)) else it }
                .let { if (plan != null) it.copy(summary = it.summary.copy(plan = plan)) else it }
                .trace("→ ${m.optString("tool")} ${args?.toString().orEmpty()}")
        }
        "tool_end" -> {
            val ok = !m.optBoolean("isError")
            val output = m.optString("output")
            val out = resultLine(output)
            // The open step of this tool is the last Step without a result.
            val i = s.items.indexOfLast { it is ChatItem.Step && it.ok == null && it.tool == toolOf(m) }
            val items = if (i < 0) s.items else s.items.toMutableList().also {
                it[i] = (it[i] as ChatItem.Step).let { st -> st.copy(ok = ok, result = out, screen = m.optInt("screen"), output = stepOutput(st.tool, output)) }
            }
            // The screen's app line: at the start of read_screen, after "Screen now:" for an action.
            val app = APP_LINE.find(output)?.groupValues?.get(1)
            s.copy(items = items, summary = if (app != null) s.summary.copy(app = app) else s.summary).trace("  ${if (ok) "✓" else "✗"} $out")
        }
        // The user allowed or declined what the app asked about (from the app, not a core): kept with the step, and the plan's.
        "decision" -> decisionOf(m).let { d ->
            s.copy(items = decided(s.items, m, d), summary = s.summary.copy(plan = Plan.decided(s.summary.plan, d)))
                .trace("  user ${if (d.allowed) "allowed" else "declined"} · ${d.label}")
        }
        "configured" -> s.context(m.optLong("contextTokens", -1), m.optInt("contextWindow")).trace("configured · ${m.optString("model")} · thinking=${m.optString("thinkingLevel")} → ${m.optString("baseUrl")} · auth=${m.optString("auth")} · history=${m.optInt("messages")}" +
            (m.optJSONArray("skipped")?.takeIf { it.length() > 0 }?.let { " · the core's own: ${it.join(", ")}" } ?: ""))
        "error" -> {
            val err = friendly(m.optString("message"))
            s.copy(error = err, pendingTask = null).endRun(now).undelivered().status(SessionStatus.Idle, now)
                .add(ChatItem.Error(err), now).preview(err, now, error = true).trace("error · ${m.optString("message")}")
        }
        // How the user's slash command went: its row (the latest one of that name still waiting) gets the outcome.
        "command_result" -> {
            val name = m.optString("name")
            val at = s.items.indexOfLast { it is ChatItem.Command && it.ok == null && it.name == name }
            if (at < 0) s.trace("command_result · /$name · no command waits for it")
            else s.copy(items = s.items.toMutableList().also {
                it[at] = (it[at] as ChatItem.Command).copy(ok = m.optString("kind") == "success", result = m.optString("text").trim())
            }).trace("command_result · /$name · ${m.optString("kind")}")
        }
        "idle" -> s.copy(streaming = "", pendingTask = null).endRun(now).status(SessionStatus.Idle, now).trace("idle")
        // The core started work by itself, not on a message from the app: e.g. DeepSeek Harness waking the session
        // when its background subagents report back. It is a run like any other (busy: its calls pass the gate).
        "agent_start" -> if (s.busy) s else s.copy(error = null, streaming = "", run = RunStats(now))
            .status(SessionStatus.Running, now).trace("the core started work by itself")
        // The core woke its agent with a notice (DeepSeek Harness: a subagent finished or wrote): what follows answers it.
        "trigger" -> {
            val from = m.optString("subagent")
            val outcome = m.optString("outcome").ifEmpty { null }
            val text = m.optString("text")
            val n = when {
                from.isEmpty() || s.items.none { it is ChatItem.Subagent && it.id == from } -> s
                // dsh's subagents send their result as a message before they finish: that is their report.
                m.optString("source") == "agent-message" -> s.withSubagent(from, now) { it.copy(result = text) }
                // Its settlement notice: it ended, with its closing message (unless it sent its report just before).
                outcome != null -> s.withSubagent(from, now) {
                    val closing = text.contains(CLOSING) || it.result.isBlank()
                    it.endThinking(null, now).copy(running = false, outcome = outcome, result = if (closing) text else it.result, ms = (now - it.startedAt).coerceAtLeast(0))
                }
                else -> s
            }
            n.endThinking(null, now).add(ChatItem.Trigger(m.optString("source"), m.optString("text"), from), now)
                .trace("woken · ${m.optString("source")}${if (from.isEmpty()) "" else " · $from"}${outcome?.let { " · $it" }.orEmpty()}")
        }
        // The agent started a subagent (DeepSeek Harness): its section, where its work shows as it goes.
        "subagent_start" -> s.withSubagent(m.optString("subagent"), now) { it.copy(label = m.optString("label").ifEmpty { it.label }) }
            .trace("subagent · ${m.optString("subagent")} · ${m.optString("label")}")
        // Pi took a steered message into the conversation: it is delivered.
        "message_end" -> if (m.optString("role") == "user") s.delivered(m.optString("text")) else s
        // The core summarised the older part of the conversation: the context is that much smaller now.
        "compacted" -> s.context(m.optLong("contextTokens", -1), 0)
            .trace("compacted · ${m.optInt("before")} → ${m.optInt("after")} messages${if (m.has("contextTokens")) " · ~${m.optLong("contextTokens")} tokens" else ""}")
        // A transcript is persisted by the manager; it doesn't change what the user sees.
        "transcript", "turn_end" -> s
        else -> s.trace(m.optString("type"))
    }

    /** [m] is a subagent's own event: it changes that subagent's section only (its steps count toward the run). */
    private fun subagent(s: SessionState, id: String, m: JSONObject, now: Long): SessionState {
        // About a step of its section; never a new section for it.
        if (m.optString("type") == "decision" && s.items.none { it is ChatItem.Subagent && it.id == id }) return s
        val n = s.withSubagent(id, now) { k ->
            when (m.optString("type")) {
                "thinking_start" -> k.endThinking(null, now).copy(thinking = "", thinkingSince = now)
                "thinking_delta" -> k.copy(thinking = k.thinking + m.optString("delta"), thinkingSince = k.thinkingSince ?: now)
                "thinking_end" -> k.endThinking(m.optString("text"), now)
                "text_delta" -> k.endThinking(null, now).copy(streaming = k.streaming + m.optString("delta"))
                "assistant_end" -> {
                    val text = m.optString("text").ifEmpty { k.streaming }
                    val e = k.endThinking(null, now).copy(streaming = "")
                    if (text.isBlank()) e else e.addItem(ChatItem.Assistant(text))
                }
                "tool_start" -> k.endThinking(null, now).addItem(step(toolOf(m), m.optJSONObject("args")))
                "tool_end" -> {
                    val i = k.items.indexOfLast { it is ChatItem.Step && it.ok == null && it.tool == toolOf(m) }
                    if (i < 0) k else k.copy(items = k.items.toMutableList().also {
                        it[i] = (it[i] as ChatItem.Step).let { st ->
                            st.copy(ok = !m.optBoolean("isError"), result = resultLine(m.optString("output")), output = stepOutput(st.tool, m.optString("output")))
                        }
                    })
                }
                "decision" -> k.copy(items = decided(k.items, m, decisionOf(m)))
                "subagent_status" -> m.optBoolean("running").let { on -> (if (on) k else k.endThinking(null, now)).copy(running = on) }
                else -> k
            }
        }
        return if (m.optString("type") == "tool_start") n.copy(run = n.run?.let { it.copy(steps = it.steps + 1) }) else n
    }

    /** The session with subagent [id]'s section changed by [f] (a new section at the end when there is none yet). */
    private fun SessionState.withSubagent(id: String, now: Long, f: (ChatItem.Subagent) -> ChatItem.Subagent): SessionState {
        val i = items.indexOfLast { it is ChatItem.Subagent && it.id == id }
        if (i < 0) return add(f(ChatItem.Subagent(id, startedAt = now)), now)
        return copy(items = items.toMutableList().also { it[i] = f(it[i] as ChatItem.Subagent) })
    }

    private fun ChatItem.Subagent.addItem(item: ChatItem) = copy(items = (items + item).takeLast(MAX_SUBAGENT_ITEMS))

    /** The subagent's reasoning streaming now is over: it becomes one of its items (see SessionState.endThinking). */
    private fun ChatItem.Subagent.endThinking(text: String?, now: Long): ChatItem.Subagent {
        val since = thinkingSince ?: return if (thinking.isEmpty()) this else copy(thinking = "")
        val ms = (now - since).coerceAtLeast(0)
        val body = text?.takeIf { it.isNotBlank() } ?: thinking
        val n = copy(thinking = "", thinkingSince = null)
        return if (body.isBlank() && ms < 1000) n else n.addItem(ChatItem.Thinking(body.trim(), ms))
    }

    /** The user's message starts a task (queued until the screen is free when it operates the phone). */
    fun userMessage(s: SessionState, text: String, queued: Boolean, now: Long, attachments: List<Attachment> = emptyList()) =
        s.add(ChatItem.User(text, attachments = attachments), now).preview(previewOf(text, attachments), now)
            .copy(error = null, streaming = "", pendingTask = text, pendingAttachments = attachments, run = RunStats(now))
            .status(if (queued) SessionStatus.Queued else SessionStatus.Running, now)

    /** A message while Pi is working: shown at once, delivered when Pi takes it after the current turn. */
    fun steered(s: SessionState, text: String, now: Long, attachments: List<Attachment> = emptyList()) =
        s.add(ChatItem.User(text, Delivery.Queued, attachments), now).preview(previewOf(text, attachments), now).trace("steer · queued")

    /** A message while the task waits for a screen (Pi hasn't started): it joins the task. */
    fun joinTask(s: SessionState, text: String, now: Long, attachments: List<Attachment> = emptyList()) =
        s.add(ChatItem.User(text, attachments = attachments), now).preview(previewOf(text, attachments), now).copy(
            pendingTask = listOfNotNull(s.pendingTask, text.ifBlank { null }).joinToString("\n\n"),
            pendingAttachments = s.pendingAttachments + attachments,
        )

    /** Pi's run ended just before a steered message reached it: that message starts the next task. */
    fun lateSteer(s: SessionState, text: String, queued: Boolean, now: Long) =
        s.delivered(text).copy(error = null, streaming = "", pendingTask = text, pendingAttachments = s.queuedAttachments(text), run = RunStats(now))
            .status(if (queued) SessionStatus.Queued else SessionStatus.Running, now).trace("steer · late, sent as a new message")

    fun stopped(s: SessionState, now: Long) =
        s.copy(streaming = "", pendingTask = null, pendingAttachments = emptyList()).endRun(now).undelivered().status(SessionStatus.Idle, now).trace("stopped by user")

    /** Pi's runtime died under this session: its run is over. */
    fun runtimeLost(s: SessionState, message: String, now: Long): SessionState =
        if (!s.busy) s.trace("runtime restarted")
        else s.copy(streaming = "", pendingTask = null, pendingAttachments = emptyList(), error = message).endRun(now).undelivered().status(SessionStatus.Idle, now)
            .add(ChatItem.Error(message), now).preview(message, now, error = true).trace("runtime restarted")

    /** A queued task that gets the screen starts its clock then: the wait isn't the run's time. */
    fun withStatus(s: SessionState, status: SessionStatus, now: Long) =
        if (s.status == SessionStatus.Queued && status == SessionStatus.Running && s.run?.let { it.calls == 0 && it.steps == 0 } == true)
            s.copy(run = RunStats(now)).status(status, now)
        else s.status(status, now)

    /** The step a tool call starts: what it works on, and what it changes in a file (a write's or an edit's diff). */
    fun step(tool: String, args: JSONObject?) = ChatItem.Step(tool, stepDetail(tool, args), changes = stepChanges(tool, args))

    /**
     * What a file tool's call changes, from its arguments: DeepSeek Harness's write (file_path, content) and edit
     * (old_string, new_string), the str_replace_editor's str_replace, create and insert, and the oldText/newText
     * spelling (one edit, or several as `edits`). Other tools change no file.
     */
    fun stepChanges(tool: String, a: JSONObject?): List<FileChange> {
        if (a == null) return emptyList()
        fun JSONObject.text(vararg keys: String): String? = keys.firstNotNullOfOrNull { k -> if (has(k) && !isNull(k)) optString(k) else null }
        fun pair(o: JSONObject): FileChange? {
            val new = o.text("new_string", "newText", "new_str") ?: return null
            return FileChange.of(o.text("old_string", "oldText", "old_str").orEmpty(), new)
        }
        return when (tool) {
            "write" -> a.text("content", "file_text")?.let { listOf(FileChange.of("", it)) }.orEmpty()
            "edit", "multi_edit" -> a.optJSONArray("edits")?.let { e -> (0 until e.length()).mapNotNull { e.optJSONObject(it)?.let(::pair) } }
                ?: listOfNotNull(pair(a))
            "str_replace_editor" -> when (a.optString("command")) {
                "create" -> a.text("file_text")?.let { listOf(FileChange.of("", it)) }.orEmpty()
                "str_replace", "insert" -> listOfNotNull(pair(a))
                else -> emptyList()
            }
            else -> emptyList()
        }
    }

    /** A short, readable account of a tool call for the step card (typed text is shown, it's the user's task). */
    fun stepDetail(tool: String, a: JSONObject?): String = when (tool) {
        "open_app" -> a?.optString("url").orEmpty().ifEmpty { a?.optString("app").orEmpty() }
        "tap", "long_press" -> if (a?.has("x") == true) "${a.optInt("x")},${a.optInt("y")}" else "[${a?.optInt("id")}]"
        "tap_at" -> "${a?.optInt("x")},${a?.optInt("y")}" + (a?.optInt("times", 1)?.takeIf { it > 1 }?.let { " ×$it" } ?: "")
        "gesture" -> a?.optJSONArray("fingers")?.let { l -> (0 until l.length()).mapNotNull { l.optJSONObject(it)?.optJSONArray("points") } }.orEmpty().joinToString(" · ") { p ->
            listOfNotNull(p.optJSONObject(0), p.optJSONObject(p.length() - 1).takeIf { p.length() > 1 }).joinToString(" → ") { "${it.optInt("x")},${it.optInt("y")}" }
        }
        "read_screen" -> if (a?.has("id") == true) "[${a.optInt("id")}]" else ""
        "screenshot" -> if (a?.has("x1") == true) "${a.optInt("x1")},${a.optInt("y1")} – ${a.optInt("x2")},${a.optInt("y2")}" else ""
        "drag" -> "${a?.optInt("x1")},${a?.optInt("y1")} → ${a?.optInt("x2")},${a?.optInt("y2")}" + (a?.optLong("hold_ms", 0)?.takeIf { it > 0 }?.let { " · ${it} ms" } ?: "")
        "type_text" -> "“${a?.optString("text").orEmpty().take(40)}”"
        "swipe" -> a?.optString("direction").orEmpty()
        "scroll" -> a?.optString("direction").orEmpty()
        "press_key" -> a?.optString("key").orEmpty()
        "wait" -> "${a?.optInt("ms")} ms" + if (a?.has("x") == true) " · ${a.optInt("x")},${a.optInt("y")}" else ""
        "steps" -> a?.optJSONArray("steps")?.let { l -> (0 until l.length()).mapNotNull(l::optJSONObject) }.orEmpty().joinToString(" · ") { s ->
            val at = listOf("tap", "into").firstOrNull(s::has)?.let { "“${s.optString(it)}”" } ?: if (s.has("id")) "[${s.optInt("id")}]" else ""
            val wait = if (s.has("wait_ms")) "${s.optInt("wait_ms")} ms" else ""
            if (wait.isNotEmpty() && s.length() == 1) return@joinToString wait
            when {
                s.has("type") -> "$at “${s.optString("type").take(40)}”".trim()
                s.has("expect") -> "“${s.optString("expect").take(40)}” ?"
                s.has("key") -> s.optString("key")
                s.has("swipe") -> s.optString("swipe")
                at.isNotEmpty() -> at
                else -> "${s.optInt("x")},${s.optInt("y")}" + if (s.has("to_x")) " → ${s.optInt("to_x")},${s.optInt("to_y")}" else ""
            } + if (wait.isEmpty()) "" else " + $wait"
        }
        // The command, whole enough for the details sheet to show it (the step line shows its first line).
        "bash" -> a?.optString("command").orEmpty().trim().take(600)
        "note" -> a?.optString("text").orEmpty().lineSequence().first().take(40)
        // the supervisor's tools
        "create_session" -> a?.optString("title").orEmpty().ifBlank { a?.optString("task").orEmpty().take(40) }
        // send_message: its name before message_session, in saved chats.
        "message_session", "send_message" -> a?.optString("message")?.takeIf { it.isNotEmpty() }?.let { "“${it.take(60)}”" }
            ?: "${a?.optString("id")}: “${a?.optString("text").orEmpty().take(40)}”"
        "get_session", "pause_session", "resume_session", "stop_session", "delete_session" -> a?.optString("id").orEmpty()
        "rename_session" -> "${a?.optString("id")} → ${a?.optString("title")}"
        // DeepSeek Harness's subagent: the task's short description.
        "subagent", "subagent_fork" -> a?.optString("description").orEmpty().ifBlank { a?.optString("prompt").orEmpty().take(40) }
        // DeepSeek Harness's own tools: what each one works on.
        "web_fetch" -> a?.optString("url").orEmpty()
        "web_search" -> a?.optJSONArray("queries")?.let { q -> (0 until q.length()).joinToString(" · ") { q.optString(it) } }
            ?: a?.optString("query").orEmpty()
        "read", "write", "edit", "read_image", "str_replace_editor" -> a?.optString("file_path").orEmpty().ifEmpty { a?.optString("path").orEmpty() }
        "ls" -> a?.optString("path").orEmpty().ifEmpty { "." }
        "grep", "glob" -> listOfNotNull(a?.optString("pattern")?.ifEmpty { null }, a?.optString("path")?.ifEmpty { null }).joinToString("  in  ")
        "interrupt_agent" -> a?.optString("agent_id").orEmpty()
        "skill" -> a?.optString("name").orEmpty()
        // DeepSeek Harness asks the user: the (first) question.
        "ask_user_question" -> a?.optJSONArray("questions")?.optJSONObject(0)?.optString("question").orEmpty().take(80)
        "wait_for" -> a?.optJSONArray("ids")?.let { ids -> (0 until ids.length()).joinToString(", ") { ids.getString(it) } }.orEmpty()
        else -> ""
    }

    private val APP_LINE = Regex("""^app: (\S+)""", RegexOption.MULTILINE)

    /** The list shows the text, or the attached files' names for a message without text. */
    private fun previewOf(text: String, attachments: List<Attachment>) = text.ifBlank { attachments.joinToString(", ") { it.name } }

    /** The attachments of the oldest queued message with this text. */
    private fun SessionState.queuedAttachments(text: String): List<Attachment> =
        items.firstOrNull { it is ChatItem.User && it.delivery == Delivery.Queued && it.text == text }?.let { (it as ChatItem.User).attachments }.orEmpty()

    /** The oldest queued message with this text is delivered (an exact match: Pi echoes what was steered). */
    private fun SessionState.delivered(echoed: String): SessionState {
        // The core echoes the message with the context block the app added (MessageContext): match what was typed.
        val text = MessageContext.strip(echoed)
        val queued = items.indices.filter { (items[it] as? ChatItem.User)?.delivery == Delivery.Queued }
        val i = queued.firstOrNull { (items[it] as ChatItem.User).text.trim() == text } ?: return this
        return copy(items = items.toMutableList().also { it[i] = (it[i] as ChatItem.User).copy(delivery = Delivery.Sent) })
    }

    /** The run is over: messages still queued were never read by the model. */
    private fun SessionState.undelivered(): SessionState =
        if (items.none { (it as? ChatItem.User)?.delivery == Delivery.Queued }) this
        else copy(items = items.map { if (it is ChatItem.User && it.delivery == Delivery.Queued) it.copy(delivery = Delivery.NotDelivered) else it })

    /**
     * The reasoning streaming now is over: it becomes an item (when there was any text) and counts toward the run's
     * thinking time. [text] is Pi's whole block when it says so, else what streamed.
     */
    private fun SessionState.endThinking(text: String?, now: Long): SessionState {
        val since = thinkingSince ?: return if (thinking.isEmpty()) this else copy(thinking = "")
        val ms = (now - since).coerceAtLeast(0)
        val body = text?.takeIf { it.isNotBlank() } ?: thinking
        val n = copy(thinking = "", thinkingSince = null, run = run?.let { it.copy(thinkingMs = it.thinkingMs + ms) })
        return if (body.isBlank() && ms < 1000) n else n.add(ChatItem.Thinking(body.trim(), ms), now)
    }

    /**
     * The tokens a model call carried, from its usage: the whole prompt (fresh, cached and newly cached input) plus
     * the reply, which the next call carries too. -1 when it doesn't say (a failed or stopped call reports 0).
     */
    fun contextOf(u: JSONObject?): Long {
        if (u == null) return -1
        val prompt = u.optLong("input") + u.optLong("cacheRead") + u.optLong("cacheWrite")
        return if (prompt > 0) prompt + u.optLong("output") else -1
    }

    /** How full the context is now ([tokens] < 0: unchanged), and the model's window ([window] 0: unchanged). */
    private fun SessionState.context(tokens: Long, window: Int): SessionState {
        val t = if (tokens >= 0) tokens else summary.contextTokens
        val w = if (window > 0) window else summary.contextWindow
        return if (t == summary.contextTokens && w == summary.contextWindow) this
        else copy(summary = summary.copy(contextTokens = t, contextWindow = w))
    }

    /** One model call's tokens (Pi's Usage) added to the run. */
    private fun SessionState.countUsage(u: JSONObject?, model: String): SessionState {
        val r = run ?: return this
        if (u == null) return copy(run = r.copy(calls = r.calls + 1, model = model))
        return copy(run = r.copy(
            calls = r.calls + 1, model = model,
            input = r.input + u.optLong("input"), output = r.output + u.optLong("output"),
            cacheRead = r.cacheRead + u.optLong("cacheRead"), cacheWrite = r.cacheWrite + u.optLong("cacheWrite"),
            reasoning = r.reasoning + u.optLong("reasoning"),
            cost = r.cost + (u.optJSONObject("cost")?.optDouble("total")?.takeIf { !it.isNaN() } ?: 0.0),
        ))
    }

    /** The run is over: what it took becomes the last item of its turn (when the model was called at all). */
    private fun SessionState.endRun(now: Long): SessionState {
        val n = endThinking(null, now).let { st ->
            // A subagent dsh never reported settled (Stop, an error) ended with the run.
            if (st.items.none { it is ChatItem.Subagent && !it.settled }) st
            else st.copy(items = st.items.map {
                if (it is ChatItem.Subagent && !it.settled) it.endThinking(null, now).copy(running = false, streaming = "", outcome = "stopped", ms = (now - it.startedAt).coerceAtLeast(0)) else it
            })
        }
        val r = n.run ?: return n
        val done = n.copy(run = null)
        return if (r.calls == 0 && r.steps == 0) done else done.add(ChatItem.Stats(r.copy(ms = (now - r.startedAt).coerceAtLeast(0))), now)
    }

    private fun SessionState.status(st: SessionStatus, now: Long) = copy(summary = summary.copy(status = st, updatedAt = now))
    private fun SessionState.add(item: ChatItem, now: Long) = copy(items = (items + item).takeLast(MAX_ITEMS), summary = summary.copy(updatedAt = now))
    private fun SessionState.preview(text: String, now: Long, error: Boolean = false) =
        copy(summary = summary.copy(preview = text.replace('\n', ' ').take(140), error = error, updatedAt = now))
    private fun SessionState.trace(line: String) = copy(trace = (trace + line).takeLast(MAX_TRACE))
}
