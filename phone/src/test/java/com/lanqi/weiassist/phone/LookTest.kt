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
}
