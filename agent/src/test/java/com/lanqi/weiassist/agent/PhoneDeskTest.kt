package com.lanqi.weiassist.agent

import com.lanqi.weiassist.workspace.Message
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneDeskTest {
    private val log = mutableListOf<String>()
    private val results = HashMap<String, ArrayDeque<CompletableDeferred<String>>>()
    private var sessions = 0
    private var taken = true
    private val desk = PhoneDesk(
        CoroutineScope(Dispatchers.Unconfined),
        object : PhoneDesk.Sessions {
            override suspend fun start(session: String?, name: String, task: String): String {
                val id = session ?: "s${++sessions}"
                log += "$id $name: ${task.lines().last()}"
                assertTrue(task.startsWith("[From $name, a coding agent"))
                return id
            }
            override suspend fun result(session: String) = CompletableDeferred<String>().also { results.getOrPut(session) { ArrayDeque() }.add(it) }.await()
        },
        take = { taken }, answer = { id, text -> log += "$id = $text" },
    )

    private fun ask(id: Int, from: String, text: String, state: Message.State = Message.State.Queued, to: String = "phone", kind: Message.Kind = Message.Kind.Ask) =
        Message(id, kind, from, "agent-$from", to, to, text, 0, state, "")

    @Test fun anAgentsTasksGoOneAfterTheOtherIntoOneSession() {
        val all = listOf(ask(1, "a", "one"), ask(2, "a", "two"), ask(3, "b", "other"), ask(4, "a", "to bob", to = "p9"), ask(5, "phone", "x", kind = Message.Kind.Answer))
        desk.onMessages(all)
        desk.onMessages(all) // each change brings them all again
        assertEquals(listOf("s1 agent-a: one", "s2 agent-b: other"), log)
        results["s1"]!!.removeFirst().complete("done one")
        assertEquals(listOf("1 = done one", "s1 agent-a: two"), log.drop(2))
    }

    @Test fun whatWasTakenBeforeARestartIsSaidToBeLost() {
        desk.onMessages(listOf(ask(1, "a", "one", Message.State.Delivered), ask(2, "a", "old", Message.State.Answered)))
        assertEquals(listOf("1 = ${PhoneDesk.INTERRUPTED}"), log)
    }

    @Test fun whatCantBeTakenIsNotDone() {
        taken = false
        desk.onMessages(listOf(ask(1, "a", "one")))
        assertEquals(emptyList<String>(), log)
    }

    @Test fun theAgentHearsWhatCameOfIt() {
        fun step(d: Decision?) = ChatItem.Step("tap", "[1]", d?.allowed, "", decision = d)
        val before = listOf(ChatItem.User("old"), step(Decision("Pay", false)), ChatItem.Assistant("old answer"), ChatItem.User("task"))
        fun told(vararg i: ChatItem, stopped: Boolean = false) = PhoneDesk.outcome(before + i, stopped)
        assertEquals("It ended without an answer.", told())
        assertEquals("done", told(step(Decision("Delete all", true)), ChatItem.Assistant("done")))
        assertEquals("It failed: no network", told(ChatItem.Error("no network")))
        assertEquals("The user stopped it. So far:\nhalf", told(ChatItem.Assistant("half"), stopped = true))
        assertTrue(told(step(Decision("Delete all", false))).startsWith("The user was asked and did not allow the tap on “Delete all”"))
        assertTrue(told(step(Decision("", false)), ChatItem.Assistant("I stopped.")).endsWith("\nI stopped."))
    }
}
