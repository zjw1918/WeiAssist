package com.lanqi.weiassist.phone

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UserTouchTest {
    /** What a call that comes at 100 s is told, and how long it waited. */
    private fun await(touched: (Long) -> Long, changed: (Long) -> Long = { 0 }, interrupted: (Long) -> String? = { null }): Pair<String?, Long> = runBlocking {
        var now = 100_000L
        UserTouch.await({ now }, { now += it }, { touched(now) }, { changed(now) }) { interrupted(now) } to now - 100_000
    }

    @Test fun `nobody touches the phone, nobody waits`() {
        assertEquals(null to 0L, await({ 0 }))
        assertEquals("long done", null to 0L, await({ 97_000 }))
        assertEquals("an app that changes by itself is no user", null to 0L, await({ 0 }, { it }))
    }

    @Test fun `a task waits until the last touch is a while ago`() {
        assertEquals(null to 2_000L, await({ 99_000 }))
        assertEquals("they went on", null to 7_000L, await({ now -> if (now < 104_000) now else 104_000 }))
    }

    @Test fun `what they set in motion comes to rest first, but not for ever`() {
        val (said, ms) = await({ 99_000 }, { now -> minOf(now, 105_000) })
        assertNull(said)
        assertTrue("$ms", ms in 5_400..5_800)
        assertTrue(await({ 99_000 }, { it }).second <= 9_200)
    }

    @Test fun `the agent decides when they go on, and Stop ends the wait`() {
        assertEquals(UserTouch.IN_USE to UserTouch.WAIT_MS, await({ it }))
        assertEquals("stopped" to 1_000L, await({ it }, interrupted = { now -> "stopped".takeIf { now >= 101_000 } }))
        assertFalse(UserTouch.busy(UserTouch.QUIET_MS, 600))
    }
}
