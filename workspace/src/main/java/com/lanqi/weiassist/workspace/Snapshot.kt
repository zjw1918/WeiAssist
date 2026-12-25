package com.lanqi.weiassist.workspace

import org.json.JSONArray
import org.json.JSONObject

/** A project: a folder, and the panes that work in it. */
data class Workspace(val id: String, val name: String, val dir: String, val files: Files = Files.Deletable) {
    /**
     * Whether its folder can be deleted with it. Not when another workspace uses it too ([Shared]), or when it is no project
     * folder in the home folder ([Elsewhere]); [Gone]: there is none.
     */
    enum class Files { Deletable, Shared, Elsewhere, Gone }

    companion object {
        fun parse(o: JSONObject) = Workspace(
            id = o.getString("id"), name = o.optString("name"), dir = o.optString("dir"),
            files = when (o.optString("keeps")) { "" -> Files.Deletable; "shared" -> Files.Shared; "gone" -> Files.Gone; else -> Files.Elsewhere },
        )
    }
}

/** What one agent (or the user: [from] is empty) told another. */
data class Message(
    val id: Int,
    val kind: Kind,
    val from: String,
    val fromName: String,
    val to: String,
    val toName: String,
    val text: String,
    /** Epoch seconds. */
    val time: Long,
    val state: State,
    /** To a question: the answer, or how it ended without one. */
    val answer: String,
) {
    enum class Kind { Ask, Send, Answer }

    /** [Ended]: the agent finished without answering, and [answer] is the end of its screen. [Lost]: the agent is gone. */
    enum class State { Queued, Delivered, Answered, Ended, Lost }

    companion object {
        fun parse(o: JSONObject) = Message(
            id = o.optInt("id"),
            kind = when (o.optString("kind")) { "ask" -> Kind.Ask; "answer" -> Kind.Answer; else -> Kind.Send },
            from = o.optString("from"), fromName = o.optString("fromName"), to = o.optString("to"), toName = o.optString("toName"),
            text = o.optString("text"), time = o.optLong("time"),
            state = when (o.optString("state")) {
                "queued" -> State.Queued
                "answered" -> State.Answered
                "ended" -> State.Ended
                "lost" -> State.Lost
                else -> State.Delivered
            },
            answer = o.optString("answer"),
        )
    }
}

/** Everything wei keeps, at one moment. */
data class Snapshot(
    val workspaces: List<Workspace> = emptyList(),
    val panes: List<Pane> = emptyList(),
    /** Oldest first. */
    val messages: List<Message> = emptyList(),
    /** The kinds of agent there are, and whether each is installed. */
    val agents: Map<String, Boolean> = emptyMap(),
) {
    fun pane(id: String?) = panes.firstOrNull { it.id == id }

    /** The panes of a workspace, by tab, in the order they were opened. */
    fun tabs(workspace: String): List<List<Pane>> = panes.filter { it.workspace == workspace }.groupBy { it.tab }.values.toList()

    /** The last message a pane sent or got. */
    fun lastMessage(pane: String) = messages.lastOrNull { it.from == pane || it.to == pane }

    companion object {
        fun parse(o: JSONObject) = Snapshot(
            workspaces = o.optJSONArray("workspaces").map(Workspace::parse),
            panes = o.optJSONArray("panes").map(Pane::parse),
            messages = o.optJSONArray("messages").map(Message::parse),
            agents = o.optJSONObject("agents")?.let { a -> a.keys().asSequence().associateWith { a.optBoolean(it) } }.orEmpty(),
        )

        private fun <T> JSONArray?.map(f: (JSONObject) -> T): List<T> = if (this == null) emptyList() else (0 until length()).map { f(getJSONObject(it)) }
    }
}

/** Finds what the user should be told about, from one [Snapshot] to the next. */
class PaneNews {
    /** [Told]: say it. [Over]: it no longer holds (answered, looked at, closed), so take it back. */
    sealed interface Item {
        val id: String
        data class Told(val pane: Pane) : Item { override val id get() = pane.id }
        data class Over(override val id: String) : Item
    }

    private var before: Map<String, Pair<Pane.Need, Long>>? = null

    /** The first call only learns how things are: the user sees that on the screen they just opened. */
    fun next(panes: List<Pane>): List<Item> {
        val old = before
        val now = panes.filter { it.need == Pane.Need.You || it.need == Pane.Need.Failed || it.need == Pane.Need.Done }.associate { it.id to (it.need to it.since) }
        before = now
        if (old == null) return emptyList()
        return old.keys.filter { it !in now }.map { Item.Over(it) } + panes.filter { now[it.id] != null && now[it.id] != old[it.id] }.map { Item.Told(it) }
    }
}
