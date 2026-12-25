package com.lanqi.weiassist.agent

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.util.Log
import com.lanqi.weiassist.core.Http
import com.lanqi.weiassist.core.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Gets the Termux app onto the phone and lets this app use it, with nothing to choose or type: [download] fetches the one
 * build that fits, and [allowCommands] sets what the user would otherwise paste into Termux.
 *
 * The build is fixed, with its checksum, so what is offered to Android's installer is exactly the file this app was tested
 * with, wherever it came from. Termux's own updates go on from there.
 */
class TermuxApp(context: Context) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = app.getSharedPreferences("termux", Context.MODE_PRIVATE)

    sealed interface Download {
        data object None : Download
        /** [percent]: null until the size is known. */
        data class Running(val percent: Int?) : Download
        data class Ready(val file: File) : Download
        data class Failed(val why: String) : Download
    }

    private val _state = MutableStateFlow<Download>(Download.None)
    val state: StateFlow<Download> = _state.asStateFlow()

    /** The user installed Termux from here, so it is new and nothing of theirs is in it yet. */
    val fresh get() = prefs.getBoolean(KEY_FRESH, false)

    @Volatile private var offered = true
    /** True once per download: hand the file to Android's installer without another tap. */
    @Synchronized fun offer() = !offered.also { offered = true }

    /** Fetch Termux: from GitHub, or else, or first with [mirror], F-Droid's build from a mirror in China. Goes on when the screen is left. */
    @Synchronized fun download(mirror: Boolean) {
        if (_state.value is Download.Running) return
        offered = false
        _state.value = Download.Running(null)
        scope.launch {
            _state.value = try {
                Download.Ready(fetch(sources(Build.SUPPORTED_ABIS.toList(), mirror)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "download failed", e)
                Download.Failed(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /** Handed to Android's installer. */
    fun onInstalling() = prefs.edit().putBoolean(KEY_FRESH, true).putBoolean(KEY_REFUSES, true).apply()

    /**
     * A Termux from here refuses every command until [allowCommands], which needs no asking to know. Asking has it show the
     * user an error notification each time. [askAnyway] ends this, for who allowed it by hand.
     */
    val refuses get() = prefs.getBoolean(KEY_REFUSES, false)
    fun askAnyway() { if (refuses) prefs.edit().putBoolean(KEY_REFUSES, false).apply() }

    /**
     * ColorOS and realme UI freeze an app after ten quiet seconds, its foreground service and Android's battery exemption
     * notwithstanding, unless their own switch for it is on (measured on a Realme, 2026-12-25). Apps can neither read nor open
     * that switch, so the user says that it is on ([backgroundSwitchOn]).
     */
    val needsBackgroundSwitch get() = hasBackgroundSwitch(Build.MANUFACTURER) && !prefs.getBoolean(KEY_SWITCH_ON, false)
    fun backgroundSwitchOn() = prefs.edit().putBoolean(KEY_SWITCH_ON, true).apply()

    /** Termux is there: the file isn't needed any more. */
    fun onInstalled() {
        if (_state.value is Download.Running) return
        _state.value = Download.None
        scope.launch { folder().deleteRecursively() }
    }

    private fun folder() = File(app.cacheDir, "termux")

    private suspend fun fetch(sources: List<Source>): File {
        var last: Exception? = null
        for (s in sources) {
            try {
                return fetch(s)
            } catch (e: IOException) {
                Log.w(TAG, "${s.url}: ${e.message}")
                last = e
            }
        }
        throw last ?: IOException("no build of Termux for this phone")
    }

    private suspend fun fetch(s: Source): File {
        val file = File(folder().apply { mkdirs() }, "termux.apk")
        val part = File(file.path + ".part")
        val sum = MessageDigest.getInstance("SHA-256")
        _state.value = Download.Running(null)
        Http.with(connectMs = 15_000, readMs = 30_000).newCall(Http.get(s.url)).await { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            val total = r.body.contentLength()
            var got = 0L
            r.body.byteStream().use { from ->
                part.outputStream().use { to ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = from.read(buffer)
                        if (n < 0) break
                        to.write(buffer, 0, n); sum.update(buffer, 0, n)
                        got += n
                        if (total > 0) _state.value = Download.Running((got * 100 / total).toInt())
                    }
                }
            }
        }
        val hex = sum.digest().joinToString("") { "%02x".format(it) }
        if (hex != s.sha256) { part.delete(); throw IOException("the file is damaged or not the expected one") }
        if (!part.renameTo(file)) throw IOException("the file could not be saved")
        return file
    }

    /**
     * Where Android's folder picker starts, so that the user only has to agree: Termux's home. As a root: with a document's
     * address the picker first asks the provider for its path, which Termux's can't tell, and then shows the phone's storage.
     */
    val home: Uri get() = DocumentsContract.buildRootUri(DOCUMENTS, HOME)

    sealed interface Allowed {
        data object Yes : Allowed
        /** The user picked another folder. */
        data object OtherFolder : Allowed
        data class Failed(val why: String) : Allowed
    }

    /**
     * Have Termux accept commands from other apps ("allow-external-apps" in its settings file). [tree] is what the user
     * picked in Android's folder picker; only that one file is touched, and the rest of it stays as it is.
     */
    suspend fun allowCommands(tree: Uri): Allowed = withContext(Dispatchers.IO) {
        if (tree.authority != DOCUMENTS || DocumentsContract.getTreeDocumentId(tree) != HOME) return@withContext Allowed.OtherFolder
        val r = app.contentResolver
        fun uri(path: String) = DocumentsContract.buildDocumentUriUsingTree(tree, path)
        // Termux's provider throws FileNotFoundException, or gives no cursor, for what isn't there.
        fun there(path: String) = runCatching { r.query(uri(path), null, null, null, null)?.use { it.moveToFirst() } == true }.getOrDefault(false)
        try {
            if (!there(SETTINGS_DIR)) DocumentsContract.createDocument(r, uri(HOME), DocumentsContract.Document.MIME_TYPE_DIR, ".termux")
            val file = "$SETTINGS_DIR/termux.properties"
            // Read before anything is written: a file that can't be read is not replaced.
            val old = if (there(file)) r.openInputStream(uri(file))?.use { it.readBytes().decodeToString() } ?: throw IOException("Termux's settings can't be read")
            else { DocumentsContract.createDocument(r, uri(SETTINGS_DIR), "application/octet-stream", "termux.properties"); "" }
            val new = withCommandsAllowed(old)
            if (new != old) (r.openOutputStream(uri(file), "wt") ?: throw IOException("Termux's settings can't be written")).use { it.write(new.encodeToByteArray()) }
            askAnyway()
            Allowed.Yes
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "allowCommands", e)
            Allowed.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    internal data class Source(val url: String, val sha256: String)

    companion object {
        private const val TAG = "TermuxApp"
        private const val KEY_FRESH = "installedHere"
        private const val KEY_REFUSES = "refuses"
        private const val KEY_SWITCH_ON = "backgroundSwitchOn"
        private const val DOCUMENTS = "com.termux.documents"
        private const val HOME = "/data/data/com.termux/files/home"
        private const val SETTINGS_DIR = "$HOME/.termux"

        // Termux 0.118.3 (versionCode 1002). GitHub's checksums are the release's own sha256sums file.
        private const val GITHUB = "https://github.com/termux/termux-app/releases/download/v0.118.3/termux-app_v0.118.3%2Bgithub-debug_"
        private val BUILDS = mapOf(
            "arm64-v8a" to "72fdb596045116bf5ba1b5bdf5b26fddb9acc0bd074ad9f2da9eb0ae85e83a4e",
            "armeabi-v7a" to "89416397b70f9ff67a0044e8abe6ef82487cd48fcf543e2d23e02688cc541cf0",
            "x86_64" to "3550e61f4d9eb49b712fd1bd9519dc37085a4d8eb597c57a340f0a64859b7144",
            "x86" to "b6a980ac2fbda1c61edc7be389ce69da9a90af8444d27164b5e20b7a22442570",
        )
        /** F-Droid's build, for every processor. */
        private val MIRROR = Source(
            "https://mirrors.tuna.tsinghua.edu.cn/fdroid/repo/com.termux_1002.apk",
            "e6265a57eb5ca363808488e3b01955958bed93bc0c8a0d281849b363b11027ec",
        )

        internal fun hasBackgroundSwitch(maker: String) = maker.lowercase() in setOf("oppo", "realme", "oneplus")

        /** Where to get Termux for a phone with these processors ([abis], the best first), in the order to try. Pure, for tests. */
        internal fun sources(abis: List<String>, mirror: Boolean): List<Source> {
            val github = abis.firstOrNull { it in BUILDS }?.let { Source("$GITHUB$it.apk", BUILDS.getValue(it)) }
            return if (mirror) listOfNotNull(MIRROR, github) else listOfNotNull(github, MIRROR)
        }

        private val SETTING = Regex("""^[ \t]*allow-external-apps[ \t]*[=: \t].*$""", RegexOption.MULTILINE)

        /** Termux's settings file [old] with allow-external-apps on; everything else, comments included, as it was. Pure, for tests. */
        internal fun withCommandsAllowed(old: String): String {
            val line = "allow-external-apps=true"
            // The last one counts, so all of them are set.
            if (SETTING.containsMatchIn(old)) return SETTING.replace(old, line)
            return old + (if (old.isEmpty() || old.endsWith("\n")) "" else "\n") + line + "\n"
        }
    }
}
