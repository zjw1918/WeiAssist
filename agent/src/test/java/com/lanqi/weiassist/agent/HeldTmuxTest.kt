package com.lanqi.weiassist.agent

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/** The scripts that give tmux servers a parent in Termux, with a real tmux (skipped where there is none). */
class HeldTmuxTest {
    private val tmux = System.getenv("PATH").orEmpty().split(':').plus(listOf("/opt/homebrew/bin", "/usr/bin")).map { File(it, "tmux") }.firstOrNull { it.canExecute() }
    private lateinit var home: File

    @Before fun begin() {
        assumeNotNull(tmux)
        home = java.nio.file.Files.createTempDirectory(File("/tmp").toPath(), "wa").toFile() // short: a socket's path has a limit
    }

    @After fun end() {
        if (!::home.isInitialized) return
        home.walk().filter { it.name == ".tmux" }.toList().forEach { sh("tmux kill-server", "TMUX_TMPDIR" to it.path) }
        home.deleteRecursively()
    }

    private fun start(script: String, args: List<String>, env: Array<out Pair<String, String>>, path: String = "") =
        ProcessBuilder(listOf("bash", "-c", script, "bash") + args).redirectErrorStream(true).apply {
            environment().apply { put("HOME", home.path); put("PATH", "$path${tmux!!.parent}:/usr/bin:/bin"); remove("TMUX"); putAll(env) }
        }.start()

    private fun sh(script: String, vararg env: Pair<String, String>, path: String = ""): String =
        start(script, emptyList(), env, path).run { inputStream.bufferedReader().readText().trim().also { waitFor() } }

    @Test fun `a core's session runs on the task's server, each launch on a new one, and the server ends with it`() {
        fun launch(nonce: String): Pair<Process, String> {
            val task = start(Termux.holdTmux("echo stop >> \"\${d}/stops\""), listOf(".core", nonce), emptyArray())
            val server = sh(Termux.HELD_TMUX + "d=\"\$HOME/.core\"; mkdir -p \"\$d/.tmux\"; export TMUX_TMPDIR=\"\$d/.tmux\"; held_tmux $nonce\n" +
                "tmux new-session -d -s core 'sleep 60'; tmux set-option -s exit-empty on; tmux display-message -p '#{pid}'")
            // The task became the server: whoever started it is the server's parent.
            assertEquals("$nonce $server", File(home, ".core/tmux.pid").readText().trim())
            assertTrue(task.isAlive)
            return task to server
        }
        val (first, one) = launch("1")
        val (second, two) = launch("2")
        assertTrue(first.waitFor(5, TimeUnit.SECONDS))
        assertFalse(one == two)
        assertEquals(2, File(home, ".core/stops").readLines().size)
        sh("tmux kill-session -t core", "TMUX_TMPDIR" to "$home/.core/.tmux")
        assertTrue(second.waitFor(5, TimeUnit.SECONDS))
    }

    /** [am]: what stands for Termux's. */
    private fun shim(am: String): Pair<String, Pair<String, String>> {
        val bin = File(home, "sessions/.bin").apply { mkdirs() }
        File(bin, "tmux").apply { writeText(Termux.TMUX_SHIM.replaceFirst(Regex("^#!.*"), "#!/bin/bash") + "\n"); setExecutable(true) }
        File(home, "bin").mkdirs()
        File(home, "bin/am").apply { writeText("#!/bin/bash\necho am >> \"\$HOME/ams\"\n$am\n"); setExecutable(true) }
        val dir = File(home, "sessions/s1/.tmux").apply { mkdirs() }
        return "$bin:$home/bin:" to ("TMUX_TMPDIR" to dir.path)
    }

    @Test fun `a job's server is Termux's task and has the command's environment`() {
        val (path, dir) = shim("""IFS=, read -r a b c <<< "${'$'}{@: -1}"; nohup bash "${'$'}a" "${'$'}b" "${'$'}c" > /dev/null 2>&1 &""")
        val seen = File(home, "seen")
        // As a model writes it: set something up, then start the job. Quotes and lines in it arrive as they are.
        sh("export MARK=\$'a \"b\"\\nc'; tmux new -d -s web 'printf %s \"\$MARK\" > $seen; sleep 60'; tmux new -d -s two 'sleep 60'", dir, path = path)
        repeat(50) { if (!seen.exists() || seen.length() == 0L) Thread.sleep(100) }
        assertEquals("a \"b\"\nc", seen.readText())
        assertEquals("two\nweb", sh("tmux ls -F '#{session_name}'", dir, path = path))
        assertEquals("one task for both", 1, File(home, "ams").readLines().size)
        assertEquals(emptyList<String>(), File(dir.second).list()!!.filter { it.startsWith("env.") })
        // Ends with its last job; the next job gets a new one.
        val server = sh("tmux display-message -p '#{pid}'", dir)
        sh("tmux kill-session -t web; tmux kill-session -t two", dir, path = path)
        repeat(50) { if (sh("kill -0 $server 2>&1").isEmpty()) Thread.sleep(100) }
        assertTrue(sh("kill -0 $server 2>&1").isNotEmpty())
        sh("tmux new -d -s three 'sleep 60'", dir, path = path)
        assertEquals(2, File(home, "ams").readLines().size)
    }

    @Test fun `without an answer from Termux, tmux starts its server itself, and errors come through`() {
        val (path, dir) = shim("exit 1")
        assertEquals("0", sh("tmux new -d -s web 'sleep 60'; echo \$?", dir, path = path))
        assertEquals("web", sh("tmux ls -F '#{session_name}'", dir, path = path))
        assertEquals(emptyList<String>(), File(dir.second).list()!!.filter { it.startsWith("env.") })
        assertTrue(sh("tmux new -d -s web 'sleep 60'; echo \$?", dir, path = path).endsWith("1"))
        assertEquals("tmux 3", sh("tmux -V", dir, path = path).take(6))
    }
}
