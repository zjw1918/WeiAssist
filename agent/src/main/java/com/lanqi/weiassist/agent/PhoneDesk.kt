package com.lanqi.weiassist.agent

import com.lanqi.weiassist.workspace.Message
import com.lanqi.weiassist.workspace.Wei
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * What agents in the workspaces ask the phone (`wei ask phone …`). Each becomes a task in an ordinary phone session, one
 * session per agent, so everything that holds for the user's own holds here: its own screen, the pause and stop buttons,
 * and the question before Send, Pay or Delete. Nothing of that is decided here.
 */
class PhoneDesk(private val scope: CoroutineScope, private val desk: Sessions, private val take: suspend (Int) -> Boolean, private val answer: suspend (Int, String) -> Unit) {
    /** What it needs of [SessionManager]. */
    interface Sessions {
        /** Give [task] of the agent called [name] to [session], or to a new one (null); the session's id, or null if it can't. */
        suspend fun start(session: String?, name: String, task: String): String?
        /** Wait until [session] has no more to do, and return what came of it. */
        suspend fun result(session: String): String
    }

    private val seen = HashSet<Int>()
    /** By pane: its session, and its turn. An agent's tasks go one after the other, into one conversation. */
    private val sessions = HashMap<String, String>()
    private val turns = HashMap<String, Mutex>()

    /** wei's messages, after each change. */
    fun onMessages(all: List<Message>) = synchronized(this) {
        all.filter { it.to == Wei.PHONE && it.kind != Message.Kind.Answer && seen.add(it.id) }.forEach { m ->
            when (m.state) {
                Message.State.Queued -> scope.launch { serve(m) }
                // Taken by this app before it was ended: what came of it is not known.
                Message.State.Delivered -> scope.launch { answer(m.id, INTERRUPTED) }
                else -> Unit
            }
        }
    }

    private suspend fun serve(m: Message) = synchronized(this) { turns.getOrPut(m.from) { Mutex() } }.withLock {
        if (!take(m.id)) return@withLock
        val task = "[From ${m.fromName}, a coding agent in this phone's workspaces; the user did not type this]\n${m.text}"
        val id = desk.start(synchronized(this) { sessions[m.from] }, m.fromName, task)
        if (id != null) synchronized(this) { sessions[m.from] = id }
        answer(m.id, if (id == null) "The phone's assistant could not start." else desk.result(id))
    }

    companion object {
        const val INTERRUPTED = "WeiAssist was closed while it worked on this. Ask again if it is still needed."

        /** What the agent is told of its last task, by the session's [items]. A "no" of the user's comes first: it must not simply ask again. */
        internal fun outcome(items: List<ChatItem>, stopped: Boolean): String {
            val task = items.subList(items.indexOfLast { it is ChatItem.User } + 1, items.size)
            val text = when (val last = task.lastOrNull { it is ChatItem.Assistant || it is ChatItem.Error }) {
                is ChatItem.Assistant -> last.text
                is ChatItem.Error -> "It failed: ${last.text}"
                else -> ""
            }
            if (stopped) return "The user stopped it.${if (text.isEmpty()) "" else " So far:\n$text"}"
            val no = task.firstNotNullOfOrNull { i -> (i as? ChatItem.Step)?.decision?.takeIf { !it.allowed } }
                ?: return text.ifEmpty { "It ended without an answer." }
            val what = if (no.label.isEmpty()) "a tap" else "the tap on “${no.label}”"
            return "The user was asked and did not allow $what, so it was not done. Don't ask for it again unless the user tells you to.${if (text.isEmpty()) "" else "\n$text"}"
        }

        /** [SessionManager] as the desk needs it. [title]: what a session for an agent is called. */
        fun of(sessions: SessionManager, title: (String) -> String) = object : Sessions {
            override suspend fun start(session: String?, name: String, task: String): String? {
                // The user may have deleted it, or be talking in it.
                val old = session?.let(sessions::summary)?.takeIf { !it.status.active }?.id
                // Without Linux commands: the agent that asks has those itself.
                val id = old ?: sessions.create(phone = true, title = title(name), termux = false)
                return id.takeIf { sessions.send(it, task) }
            }

            override suspend fun result(session: String): String {
                sessions.summaries.first { all -> all.firstOrNull { it.id == session }?.status?.active != true }
                val s = sessions.snapshot(session) ?: return "The user deleted the task."
                return outcome(s.items, sessions.stoppedByUser(session))
            }
        }
    }
}
