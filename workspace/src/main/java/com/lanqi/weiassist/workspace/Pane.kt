package com.lanqi.weiassist.workspace

import org.json.JSONObject

/** What an agent says it is doing (wei's states, see docs/AGENT_OS.md). [Unknown]: it doesn't say, and that is never guessed. */
enum class PaneState { Unknown, Idle, Working, Blocked, Done, Error }

/** One terminal in Termux, as `wei` last described it. */
data class Pane(
    val id: String,
    val name: String,
    /** `shell`, `agy`, … (wei's profiles). */
    val type: String,
    val dir: String,
    val workspace: String = "",
    /** Panes with the same tab are shown together. */
    val tab: String = id,
    /** The pane whose agent started this one, or empty. */
    val parent: String = "",
    val state: PaneState = PaneState.Unknown,
    /** Why it is [PaneState.Blocked]: `permission`, `question`, `auth`, or empty. */
    val kind: String = "",
    /** The agent's own words, one plain line. Shown, never followed. */
    val msg: String = "",
    /** Since when, in epoch seconds. */
    val since: Long = 0,
    /** The user has had it open since then. */
    val seen: Boolean = true,
    /** Its program ended with [code]; the terminal still shows what it printed. */
    val exited: Boolean = false,
    val code: Int = 0,
    /** Android or Termux ended it, not the user: it can be started again where it was. */
    val stopped: Boolean = false,
    /** It had finished, so its program was ended to free the memory. Opening it, or a message, wakes it in the same conversation. */
    val asleep: Boolean = false,
    /** It is being started again after that. */
    val waking: Boolean = false,
    /** The user wants its program to stay when it has finished. */
    val keepAwake: Boolean = false,
    /** Messages that wait for it, and why: the user typed something there and didn't send it, or may have a [menu] open. */
    val queued: Int = 0,
    val typing: Boolean = false,
    val menu: Boolean = false,
    /** It said how its conversation is continued: started again, it goes on there. */
    val resumes: Boolean = false,
) {
    val isAgent get() = type != "shell" && type != "ubuntu" && type != "command"
    /** Its program runs, whatever it does. */
    val runs get() = !stopped && !asleep && !exited

    enum class Need { You, Failed, Done, Working, Nothing }

    /** What it wants of the user. A failed or finished pane the user has looked at needs nothing more. */
    val need: Need get() = when {
        stopped -> Need.Nothing
        exited || state == PaneState.Error -> if (seen && !exited) Need.Nothing else Need.Failed
        state == PaneState.Blocked -> Need.You
        state == PaneState.Done && !seen -> Need.Done
        state == PaneState.Working -> Need.Working
        else -> Need.Nothing
    }

    companion object {
        fun parse(o: JSONObject) = Pane(
            id = o.getString("id"), name = o.optString("name"), type = o.optString("type"), dir = o.optString("dir"),
            workspace = o.optString("workspace"), tab = o.optString("tab", o.getString("id")), parent = o.optString("parent"),
            state = when (o.optString("state")) {
                "idle" -> PaneState.Idle
                "working" -> PaneState.Working
                "blocked" -> PaneState.Blocked
                "done" -> PaneState.Done
                "error" -> PaneState.Error
                else -> PaneState.Unknown
            },
            kind = o.optString("kind"), msg = o.optString("msg"), since = o.optLong("since"),
            seen = o.optBoolean("seen", true), exited = o.optBoolean("exited"), code = o.optInt("code"),
            stopped = o.optBoolean("stopped"), asleep = o.optBoolean("asleep"), waking = o.optBoolean("waking"), keepAwake = o.optBoolean("keepAwake"),
            queued = o.optInt("queued"), typing = o.optBoolean("typing"), menu = o.optBoolean("menu"),
            resumes = (o.optJSONArray("resume")?.length() ?: 0) > 0,
        )
    }
}
