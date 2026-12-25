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

    /** With a real tmux where there is one: the launch script is the server's parent, and stays exactly as long as the gateway. */
    @Test fun `the gateway's tmux has a parent, and both end with it`() {
        val tmux = System.getenv("PATH").orEmpty().split(':').plus(listOf("/opt/homebrew/bin", "/usr/bin")).map { java.io.File(it, "tmux") }.firstOrNull { it.canExecute() }
        org.junit.Assume.assumeNotNull(tmux)
        val home = java.nio.file.Files.createTempDirectory(java.io.File("/tmp").toPath(), "wa").toFile()
        val d = java.io.File(home, ".weiassist-magpie").apply { mkdirs() }
        java.io.File(d, "run.sh").apply { writeText("#!/bin/sh\nexec sleep 60\n"); setExecutable(true) }
        java.io.File(d, "launch.sh").writeText(MagpieSetup.LAUNCH + "\n")
        fun sh(vararg c: String) = ProcessBuilder(*c).redirectErrorStream(true).apply {
            environment().apply { put("HOME", home.path); put("PATH", "${tmux!!.parent}:/usr/bin:/bin"); remove("TMUX") }
        }
        fun tmux(vararg a: String) = sh("tmux", *a).apply { environment()["TMUX_TMPDIR"] = "$d/.tmux" }.start().run { inputStream.bufferedReader().readText().trim().also { waitFor() } }
        val launch = sh("bash", "$d/launch.sh").start()
        try {
            val launched = java.io.File(d, "launched")
            repeat(100) { if (!launched.exists()) Thread.sleep(100) }
            assertTrue(launched.exists())
            val server = tmux("display-message", "-p", "#{pid}")
            fun ps(what: String, pid: String) = sh("ps", "-o", "$what=", "-p", pid).start().inputStream.bufferedReader().readText().trim()
            assertTrue(ps("command", ps("ppid", server)).endsWith("$d/launch.sh"))
            assertTrue(launch.isAlive)
            tmux("kill-session", "-t", "magpie")
            assertTrue(launch.waitFor(5, java.util.concurrent.TimeUnit.SECONDS))
        } finally {
            tmux("kill-server"); launch.destroy(); home.deleteRecursively()
        }
    }
}
