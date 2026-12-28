package com.lanqi.weiassist.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfirmationsTest {
    @Test fun firstAnswerWinsAndTheOtherQuestionIsWithdrawn() = runBlocking {
        val withdrawn = CompletableDeferred<Unit>()
        val ok = Confirmations.first(listOf(
            { try { awaitCancellation() } finally { withdrawn.complete(Unit) } },
            { delay(20); true },
        ))
        assertTrue(ok)
        assertTrue(withdrawn.isCompleted)
    }

    @Test fun anAskThatCannotAskOrFailsLeavesItToTheOthers() = runBlocking {
        assertFalse(Confirmations.first(listOf({ null }, { error("network") }, { delay(20); false })))
        assertTrue(Confirmations.first(listOf({ null }, { delay(20); true })))
    }

    @Test fun nobodyToAnswerOrNoAnswerInTimeIsNo() = runBlocking {
        assertFalse(Confirmations.first(emptyList()))
        assertFalse(Confirmations.first(listOf({ null }, { null })))
        assertFalse(Confirmations.first(listOf({ awaitCancellation() }), timeoutMs = 50))
    }

    @Test fun waitingForTheEndIsNobodyWhoCanAnswer() = runBlocking {
        // The only question could not be asked: that is a no at once, not a wait until the session ends.
        val why = mutableListOf<String?>()
        assertFalse(kotlinx.coroutines.withTimeout(2_000) { Confirmations.first(listOf({ error("no looper") }), until = { awaitCancellation() }, failed = { why += it.message }) })
        assertEquals(listOf<String?>("no looper"), why)
        assertFalse(Confirmations.first(listOf({ awaitCancellation() }), until = { delay(20) }))
        assertTrue(Confirmations.first(listOf({ delay(20); true }), until = { awaitCancellation() }))
    }

    @Test fun payments() {
        listOf("Pay", "Buy now", "Place order", "立即支付", "提交订单", "转账").forEach { assertTrue(it, Confirmations.isPayment(it)) }
        listOf("Send", "Delete", "发送", "Payment methods and a long label here", "").forEach { assertFalse(it, Confirmations.isPayment(it)) }
        assertEquals(false, Confirmations.isPayment("Reply"))
    }

    @Test fun `an agent that may act freely is asked about payments only`() {
        assertTrue(Confirmations.free("Send", "", emptySet(), agent = true))
        assertTrue(Confirmations.free("删除", "", emptySet(), agent = true))
        assertTrue(Confirmations.free("", "chat", emptySet(), agent = true))
        assertFalse(Confirmations.free("Pay", "", emptySet(), agent = true))
        assertFalse(Confirmations.free("立即支付", "", emptySet(), agent = true))
        // Without it: only spots an app hides, where the user chose "always".
        assertTrue(Confirmations.free("", "game", setOf("game"), agent = false))
        assertFalse(Confirmations.free("", "chat", setOf("game"), agent = false))
        assertFalse(Confirmations.free("Send", "", setOf("game"), agent = false))
    }
}
