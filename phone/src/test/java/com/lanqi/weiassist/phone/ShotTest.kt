package com.lanqi.weiassist.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShotTest {
    @Test fun `the model's picture fits 720 on the short side and 1600 on the long, in any orientation`() {
        assertEquals(720 to 1600, Shot.forModel(1080, 2400)) // phone upright: as before
        assertEquals(1600 to 720, Shot.forModel(2400, 1080)) // phone in landscape (a game): was 720x324
        assertEquals(1200 to 720, Shot.forModel(2000, 1200)) // tablet in landscape
        assertEquals(720 to 1200, Shot.forModel(1200, 2000)) // tablet upright
        assertEquals(720 to 1600, Shot.forModel(720, 1600))  // a session's display: not scaled
        assertEquals(1600 to 720, Shot.forModel(1600, 720))
        assertEquals(480 to 800, Shot.forModel(480, 800))    // small screens are never scaled up
        assertEquals(1600 to 450, Shot.forModel(3200, 900))  // very wide: the long side limits
    }

    @Test fun `the caption gives the factor for tap_at, and pack and parse round-trip`() {
        val s = Shot("/9j/x", 2400, 1080, 1600, 720)
        assertEquals("Screenshot scaled to 1600x720 px; the screen is 2400x1080. For native_tap_at, native_drag and native_steps, multiply x and y by 1.5.", s.caption())
        assertTrue(Shot("/9j/x", 2000, 1200, 1200, 720).caption().endsWith("multiply x and y by 1.667.")) // tablet
        assertEquals(s, Shot.parse(s.pack()))
        assertNull(Shot.parse("error: no picture"))
    }

    @Test fun `a close-up says where on the screen it is, and stays on it`() {
        val a = Shot.Area.of(org.json.JSONObject("""{"x1":900,"y1":2300,"x2":600,"y2":2500}"""))!!.within(1080, 2400)
        assertEquals(Shot.Area(600, 2200, 300, 200), a)
        assertEquals(600 to 400, a.size()) // small print, twice as large
        assertEquals(720 to 1600, Shot.Area(0, 0, 1080, 2400).size())
        val s = Shot("/9j/x", 1080, 2400, 600, 400, area = a)
        assertEquals("Close-up of x 600 to 900, y 2200 to 2400 of the 1080x2400 screen, 600x400 px. For native_tap_at and the like: x = 600 + 0.5 times the picture's x, y = 2200 + 0.5 times its y.", s.caption())
        assertEquals(s, Shot.parse(s.pack()))
        assertEquals(60, Shot.Area(5, 5, 0, 0).within(1080, 2400).w)
        assertNull(Shot.Area.of(org.json.JSONObject("""{"settled":true}""")))
    }
}
