package com.lanqi.weiassist.phone

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FingerTest {
    private fun fingers(json: String) = Finger.parse(JSONObject(json)).getOrThrow()
    private fun wrong(json: String) = Finger.parse(JSONObject(json)).exceptionOrNull()?.message.orEmpty()

    @Test fun `a joystick is held while another finger taps`() {
        val f = fingers("""{"fingers":[{"points":[{"x":100,"y":100},{"x":200,"y":100}],"duration_ms":200,"hold_ms":800},{"points":[{"x":900,"y":500}],"start_ms":500}]}""")
        assertEquals("the hold is a part of its own, the tap falls within it", listOf(0L, 200L, 1000L), Finger.cuts(f))
        assertEquals(listOf(100f to 100f, 200f to 100f), f[0].between(0, 200))
        assertEquals(listOf(200f to 100f), f[0].between(500, 560)) // still there, still
        assertEquals(listOf(false, true), f.map { it.taps(30.0) })
        assertEquals(listOf(0f, 200f, 800f, 2f, 100f, 100f, 200f, 100f, 500f, 60f, 0f, 1f, 900f, 500f), Finger.pack(f).toList())
    }

    @Test fun `a path is followed at one speed, corners included, also when it is cut in parts`() {
        val f = fingers("""{"fingers":[{"points":[{"x":0,"y":0},{"x":300,"y":0},{"x":300,"y":100}],"duration_ms":400}]}""")[0]
        assertEquals(listOf(0f to 0f, 200f to 0f), f.between(0, 200))
        assertEquals(listOf(200f to 0f, 300f to 0f, 300f to 100f), f.between(200, 400))
        assertEquals(listOf(0f to 0f, 300f to 0f, 300f to 100f), f.between(0, 400))
    }

    @Test fun `a finger that only stays, or only moves, is not cut`() {
        val f = fingers("""{"fingers":[{"points":[{"x":350,"y":1170}],"hold_ms":2000},{"points":[{"x":750,"y":1170}],"start_ms":800},{"points":[{"x":1,"y":1},{"x":9,"y":9}],"start_ms":900}]}""")
        assertEquals(listOf(0L, 2060L), Finger.cuts(f))
    }

    @Test fun `what is wrong is said`() {
        assertTrue("Give fingers" in wrong("{}"))
        assertTrue("finger 1 needs points" in wrong("""{"fingers":[{}]}"""))
        assertTrue("point 1 of finger 1 needs x and y" in wrong("""{"fingers":[{"points":[{"x":1}]}]}"""))
        assertTrue("Give fingers" in wrong("""{"fingers":[${List(6) { """{"points":[{"x":1,"y":1}]}""" }.joinToString(",")}]}"""))
        // Never off the screen's edge to the left or top (Android refuses such a path), nor for longer than allowed.
        val f = fingers("""{"fingers":[{"points":[{"x":-5,"y":3}],"hold_ms":99999}]}""")[0]
        assertEquals(0f to 3f, f.points[0])
        assertEquals(Finger.MAX_MS, f.holdMs)
    }
}
