package com.lanqi.weiassist.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LookTest {
    /** A 2400x1080 screen of one colour, with a button of another around [x], [y]. */
    private fun screen(button: Int, back: Int = 0xC08040, x: Int = 1930, y: Int = 525): Look {
        val (w, h) = Look.size(2400, 1080)
        val px = IntArray(w * h) { i -> if (kotlin.math.abs(i % w * 15 - x) <= 100 && kotlin.math.abs(i / w * 15 - y) <= 45) button else back }
        return Look(w, h, px, 2400, 1080)
    }

    @Test fun `a look is a small screen of the same shape`() {
        assertEquals(160 to 72, Look.size(2400, 1080))
        assertEquals(72 to 160, Look.size(1080, 2400))
    }

    @Test fun `a button that changes colour is seen there, and elsewhere nothing`() {
        val mine = screen(0xE0B020)
        val theirs = screen(0x807870)
        assertTrue(mine.changedAt(theirs, 1958, 510) >= Look.DIFFERENT)
        assertEquals(0.0, mine.changedAt(theirs, 600, 510), 0.0)
        assertTrue(mine.changed(theirs) > Look.AT_REST)
    }

    @Test fun `a little light is no change, and the edge of the screen is a place too`() {
        val a = screen(0xE0B020)
        assertEquals(0.0, a.changed(screen(0xE8C038, back = 0xB88848)), 0.0)
        assertEquals(0.0, a.changedAt(a, 5000, -20), 0.0)
    }

    @Test fun `a turned screen is another one`() {
        val a = screen(0xE0B020)
        assertEquals(1.0, a.changed(Look(72, 160, IntArray(72 * 160), 1080, 2400)), 0.0)
    }

    @Test fun `a place has changed when it stays changed, not when a light flies past`() {
        val (theirs, mine, flash) = Triple(screen(0x807870), screen(0xE0B020), screen(0xFFFFFF))
        fun seen(before: Look?, vararg looks: Look) = Look.Place(before, 1928, 528).let { p -> looks.map(p::changed) }
        assertEquals(listOf(false, true), seen(theirs, mine, mine))
        assertEquals("a flash", listOf(false, false, false, false), seen(theirs, flash, theirs, flash, theirs))
        assertEquals("a flash, then my turn", listOf(false, false, true), seen(theirs, flash, mine, mine))
        assertEquals("nothing to compare with", listOf(false, false, true), seen(null, theirs, mine, mine))
        assertEquals("it never rests", 5, seen(theirs, flash, mine, flash, mine, flash, mine).indexOf(true))
    }

    /** A screen that shows [colour] at a time; what [Look.rested] returns of it, and when. */
    private fun rested(before: Int?, colour: (Long) -> Int): Pair<Int, Long>? = kotlinx.coroutines.runBlocking {
        var now = 0L
        fun look(c: Int) = Look(2, 2, IntArray(4) { c }, 200, 200)
        Look.rested(before?.let(::look), { now }, { now += it }) { now += 50; colour(now).let { it to look(it) } }?.let { it.first to now }
    }

    @Test fun `a game is pictured once it is at rest`() {
        val (old, moving, new) = Triple(0x000000, 0x808080, 0xffffff)
        assertEquals("at once, as the second picture shows it", new to 400L, rested(old) { new })
        assertEquals("after its move", new to 1100L, rested(old) { t -> if (t < 300) moving else if (t < 600) old else new })
        assertEquals("it was slow to begin", new, rested(old) { t -> if (t < 600) old else new }?.first)
        val (same, at) = rested(old) { old }!!
        assertEquals(old, same)
        assertTrue("nothing came of it: not waited for long", at in 900..1200)
        assertEquals("nothing to compare with", old to 400L, rested(null) { old })
        assertTrue("it never rests", rested(old) { t -> if (t / 100 % 2 == 0L) moving + (t.toInt() shl 4 and 0xffff) else new }!!.second <= 3000)
    }
}
