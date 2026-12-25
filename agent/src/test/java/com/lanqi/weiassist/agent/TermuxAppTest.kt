package com.lanqi.weiassist.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class TermuxAppTest {
    @Test fun `a new settings file gets the one line`() =
        assertEquals("allow-external-apps=true\n", TermuxApp.withCommandsAllowed(""))

    @Test fun `the user's own settings stay`() = assertEquals(
        "# mine\nbell-character=ignore\nallow-external-apps=true\n",
        TermuxApp.withCommandsAllowed("# mine\nbell-character=ignore"),
    )

    @Test fun `Termux's example comment doesn't count as set`() = assertEquals(
        "# allow-external-apps = true\nallow-external-apps=true\n",
        TermuxApp.withCommandsAllowed("# allow-external-apps = true\n"),
    )

    @Test fun `one that is off is turned on in its place`() = assertEquals(
        "a=1\nallow-external-apps=true\nb=2\n",
        TermuxApp.withCommandsAllowed("a=1\n  allow-external-apps = false\nb=2\n"),
    )

    @Test fun `what is right already is not changed`() {
        val s = "allow-external-apps=true\nb=2\n"
        assertEquals(s, TermuxApp.withCommandsAllowed(s))
    }

    @Test fun `the phone's best processor picks the build, and the mirror is the way out`() {
        val s = TermuxApp.sources(listOf("arm64-v8a", "armeabi-v7a"), mirror = false)
        assertTrue(s[0].url.endsWith("_arm64-v8a.apk"))
        assertTrue("tuna.tsinghua" in s[1].url)
    }

    @Test fun `the mirror first when the user wants it, and alone for an unknown processor`() {
        assertTrue("tuna.tsinghua" in TermuxApp.sources(listOf("arm64-v8a"), mirror = true).first().url)
        assertEquals(1, TermuxApp.sources(listOf("riscv64"), mirror = false).size)
    }

    @Test fun `only phones with a background switch of their own ask for it`() {
        assertTrue(TermuxApp.hasBackgroundSwitch("realme"))
        assertTrue(TermuxApp.hasBackgroundSwitch("OPPO"))
        assertFalse(TermuxApp.hasBackgroundSwitch("Google"))
        assertFalse(TermuxApp.hasBackgroundSwitch("Xiaomi"))
    }
}
