package com.lanqi.weiassist.agy

import org.json.JSONArray
import org.json.JSONObject

/** agy's tool calls as the app shows them, and which of the app's tools a session gets beside agy's own. */
internal object AgyTools {
    /** The app's MCP server, as agy names it. */
    const val SERVER = "weiassist"

    /**
     * Its tools are `mcp_weiassist_<tool>` to the model, and `mcp_weiassist_<8 hex digits>_<tool>` when several sessions
     * are open (agy tells servers of one name and different addresses apart so).
     */
    private val PREFIX = Regex("^mcp_${SERVER}_(?:[0-9a-f]{8}_)?(?=.)")

    /** Waits on for a call of the app's that takes longer than agy lets one MCP call take (see AgyEngine.runAppTool). */
    val WAIT = com.lanqi.weiassist.core.ToolSpec(
        "native_wait_result", "Wait for a result",
        "Get the result of an earlier tool call that answered \"still running\" (the user may not have decided yet, or the work takes long). " +
            "Waits up to a few minutes. Call it again while it says still running; don't repeat the original call.",
        """{"type":"object","properties":{"id":{"type":"string","description":"The id the still-running answer gave"}},"required":["id"]}""",
    )

    private const val RUNNING = "[still running: "

    /** What the model gets in place of call [call]'s result while it goes on. */
    fun stillRunning(call: String) = "$RUNNING$call] Not finished yet. Call ${WAIT.name} with id \"$call\" to wait for its result."
    fun isStillRunning(output: String) = output.startsWith(RUNNING)

    /**
     * The app's tools agy has its own for (run_command, read_file, write_file, edit_file, search, web pages,
     * ask_question): agy's stay and the app's are left out.
     */
    val REPLACED = setOf(
        "bash", "native_web_fetch", "native_read", "native_write", "native_edit", "native_ls", "native_glob", "native_grep",
        "native_ask_user_question",
    )

    /** Whether agy's tool [name] is one of the app's, called through its MCP server. */
    fun isApp(name: String) = PREFIX.containsMatchIn(name)

    /** agy's [name] for one of the app's tools, as the app knows it. */
    fun appName(name: String) = name.replace(PREFIX, "")

    /** agy's [name] and [args] in the names the app's steps know (bash, read, write…); others as they are. */
    fun shown(name: String, args: JSONObject): Pair<String, JSONObject> {
        fun path() = args.optString("Path").ifEmpty { args.optString("DirectoryPath") }.ifEmpty { args.optString("SearchPath") }
        return when {
            isApp(name) -> appName(name) to JSONObject(args.toString()).apply { remove("toolSummary") }
            name == "run_command" -> "bash" to JSONObject().put("command", args.optString("CommandLine"))
            name == "read_file" -> "read" to JSONObject().put("path", path())
            name == "write_file" -> "write" to JSONObject().put("path", path()).put("content", args.optString("Content"))
            name == "edit_file" -> "edit" to JSONObject().put("path", path())
                .put("old_string", args.optString("Target")).put("new_string", args.optString("Replacement"))
            name == "list_dir" || name == "list_directory" -> "ls" to JSONObject().put("path", path())
            name == "search_web" -> "web_search" to JSONObject().put("query", args.optString("query"))
            name == "ask_question" -> "ask_user_question" to args
            name == "invoke_subagent" -> "subagent" to JSONObject().put(
                "description",
                args.optJSONArray("Subagents")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.optString("Role")?.ifEmpty { null } } }
                    .orEmpty().joinToString(", "),
            )
            else -> name to args
        }
    }

    /** A finished call's output. A command's is what it printed, with its exit code when it failed, as the app's own bash says it. */
    fun output(name: String, update: JSONObject): String {
        val text = contentText(update.optJSONArray("content")).ifEmpty { update.opt("rawOutput") as? String ?: "" }
        if (name != "run_command") return text
        val code = update.optJSONObject("rawOutput")?.optInt("exit_code", 0) ?: 0
        val printed = text.substringAfter("Command output:\n", text).replace("\r\n", "\n").trimEnd()
        return if (code > 0) "$printed\n[exit code: $code]".trim() else printed
    }

    private fun contentText(a: JSONArray?): String = (0 until (a?.length() ?: 0)).mapNotNull { i ->
        a!!.optJSONObject(i)?.optJSONObject("content")?.takeIf { it.optString("type") == "text" }?.optString("text")
    }.joinToString("\n")

    /** What a permission request is about, for the user to judge: the command itself, or the files' changes. */
    fun detail(name: String, args: JSONObject, content: JSONArray?): String {
        if (name == "run_command") return fenced(args.optString("CommandLine"))
        val diffs = (0 until (content?.length() ?: 0)).mapNotNull { content!!.optJSONObject(it) }.filter { it.optString("type") == "diff" }
        if (diffs.isNotEmpty()) return diffs.joinToString("\n\n") { d ->
            val old = if (d.isNull("oldText")) "" else d.optString("oldText")
            val lines = old.trimEnd('\n').lines().filter { old.isNotEmpty() }.map { "- $it" } + d.optString("newText").trimEnd('\n').lines().map { "+ $it" }
            "${d.optString("path")}\n\n" + fenced(clip(lines.joinToString("\n")))
        }
        val rest = JSONObject(args.toString()).apply { remove("toolSummary") }
        return if (rest.length() == 0) "" else fenced(clip(rest.toString(2)))
    }

    private fun clip(s: String) = if (s.length > MAX_DETAIL) s.take(MAX_DETAIL) + "\n…" else s

    /** A code block whose fence can't be closed by what is in it. */
    private fun fenced(s: String): String {
        val longest = Regex("`+").findAll(s).maxOfOrNull { it.value.length } ?: 0
        val fence = "`".repeat(maxOf(3, longest + 1))
        return "$fence\n$s\n$fence"
    }

    private const val MAX_DETAIL = 4000
}

/**
 * A question form agy sends (ACP elicitation): one property per question, `oneOf` for a single choice or `items.anyOf`
 * for several, and `<question>_other` for words of the user's own. [questions] is it as the app's ask_user request,
 * [content] the user's answers as the form's values.
 */
internal object AgyForm {
    private const val OTHER = "_other"

    private fun choices(p: JSONObject): List<Pair<String, String>> {
        val a = p.optJSONArray("oneOf") ?: p.optJSONObject("items")?.optJSONArray("anyOf")
        if (a != null) return (0 until a.length()).map { a.getJSONObject(it) }.map { it.optString("const") to it.optString("title", it.optString("const")) }
        val e = p.optJSONArray("enum") ?: p.optJSONObject("items")?.optJSONArray("enum")
        if (e != null) return (0 until e.length()).map { e.optString(it) to e.optString(it) }
        return if (p.optString("type") == "boolean") listOf("true" to "Yes", "false" to "No") else emptyList()
    }

    private fun fields(schema: JSONObject): List<Pair<String, JSONObject>> {
        val props = schema.optJSONObject("properties") ?: return emptyList()
        // JSONObject doesn't keep the order on every platform: q1, q2, … q10 by length, then by name.
        return props.keys().asSequence().toList().sortedWith(compareBy({ it.length }, { it }))
            .filterNot { it.endsWith(OTHER) && props.has(it.removeSuffix(OTHER)) }.map { it to props.getJSONObject(it) }
    }

    fun questions(schema: JSONObject, message: String): JSONArray {
        val fields = fields(schema)
        return JSONArray(fields.map { (key, p) ->
            JSONObject().put("id", key).put("question", p.optString("title").ifEmpty { message.ifEmpty { key } })
                .put("detail", p.optString("description")).put("multiSelect", p.optString("type") == "array")
                .put("options", JSONArray(choices(p).map { JSONObject().put("label", it.second) }))
        })
    }

    /** [answers]: the ask_user answer ([{id, selected, custom?}]). A question the user skipped is left out. */
    fun content(schema: JSONObject, answers: JSONArray): JSONObject {
        val out = JSONObject()
        val props = schema.optJSONObject("properties") ?: return out
        for (i in 0 until answers.length()) {
            val a = answers.getJSONObject(i)
            val key = a.optString("id")
            val p = props.optJSONObject(key) ?: continue
            val byLabel = choices(p).associate { (value, label) -> label to value }
            val selected = a.optJSONArray("selected")?.let { s -> (0 until s.length()).mapNotNull { byLabel[s.optString(it)] } }.orEmpty()
            val custom = a.optString("custom").trim()
            when {
                selected.isEmpty() -> Unit
                p.optString("type") == "array" -> out.put(key, JSONArray(selected))
                p.optString("type") == "boolean" -> out.put(key, selected.first() == "true")
                else -> out.put(key, selected.first())
            }
            if (custom.isNotEmpty()) when {
                props.has(key + OTHER) -> out.put(key + OTHER, custom)
                p.optString("type") == "integer" -> custom.toLongOrNull()?.let { out.put(key, it) }
                p.optString("type") == "number" -> custom.toDoubleOrNull()?.let { out.put(key, it) }
                p.optString("type") == "string" && choices(p).isEmpty() -> out.put(key, custom)
            }
        }
        return out
    }
}
