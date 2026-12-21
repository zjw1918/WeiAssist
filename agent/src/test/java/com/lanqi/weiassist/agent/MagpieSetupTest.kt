package com.lanqi.weiassist.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MagpieSetupTest {
    @Test fun `reads where the installation and the gateway stand`() {
        val on = MagpieSetup.parse("installing=0\ncode=0\nversion=magpie 0.1.6997\nrunning=1\n--- log ---\ninstalled\n--- serve ---\nmagpie gateway on 0.0.0.0:3425\n")
        assertEquals("0.1.6997", on.version)
        assertNull(on.failedCode)
        assertTrue(on.running)
        assertEquals("installed", on.log)
        assertEquals("magpie gateway on 0.0.0.0:3425", on.serveLog)

        val failed = MagpieSetup.parse("installing=0\ncode=20\n--- log ---\nno build\n--- serve ---\n")
        assertNull(failed.version)
        assertEquals(20, failed.failedCode)
        assertFalse(failed.running)
        assertEquals("", failed.serveLog)

        assertEquals(MagpieSetup.Status(), MagpieSetup.parse("installing=0\ncode=\n--- log ---\n--- serve ---\n"))
        // An earlier run's code says nothing about the one running now.
        MagpieSetup.parse("installing=1\ncode=20\n--- log ---\n--- serve ---\n").let { assertTrue(it.installing); assertNull(it.failedCode) }
    }
}
