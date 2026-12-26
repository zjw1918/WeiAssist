package com.lanqi.weiassist.agy

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.ByteArrayOutputStream

/**
 * A tool's picture in the form agy hands to its model. agy passes on a picture of up to [MAX_BYTES] and puts a bigger one in
 * a file, which the model then has to open: another question to it for every look at the screen (upstream: antigravity-cli
 * #1828, and #2547 for a setting). The limit is for each picture, not for the answer, so a screenshot goes in [GRID] x [GRID]
 * parts. Gemini reads the Chinese names on a game's cards from them, and points as well as in the whole picture.
 */
object AgyPicture {
    /** agy's limit is 10 KiB (seen in 1.6.4). */
    const val MAX_BYTES = 10_000
    /** More parts are sharper, but each costs the model about 1200 tokens, and agy keeps them all. */
    const val GRID = 2
    /** The picture's long side, over all its parts. */
    const val LONG = 1200

    /** [parts] as base64, row by row, all of type [type]; [note] tells the model how they fit together. */
    class Parts(val parts: List<String>, val type: String, val note: String)

    /** [base64]'s parts, or null: it is small enough as it is, or no picture Android can read. */
    fun split(base64: String): Parts? {
        if (base64.length / 4 * 3 <= MAX_BYTES) return null
        val bytes = Base64.decode(base64, Base64.DEFAULT)
        val whole = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val scale = minOf(1.0, LONG.toDouble() / maxOf(whole.width, whole.height))
        // Of a size all parts share, so that they meet without a gap.
        val w = (whole.width * scale / GRID).toInt().coerceAtLeast(1)
        val h = (whole.height * scale / GRID).toInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(whole, w * GRID, h * GRID, true)
        val parts = (0 until GRID * GRID).map { i ->
            Base64.encodeToString(fit(Bitmap.createBitmap(small, i % GRID * w, i / GRID * h, w, h)) ?: return null, Base64.NO_WRAP)
        }
        return Parts(parts, "image/webp", note(whole.width, whole.height))
    }

    /** agy names a file for each part all the same. In the whole picture's own pixels: the app's caption, which says how those become the screen's, stays true. */
    fun note(w: Int, h: Int) = "(The picture comes in ${GRID * GRID} parts: $GRID columns, $GRID rows; left to right, then down. " +
        "Each part shows ${w / GRID}x${h / GRID} px of the ${w}x$h. You see them here already: don't open their files.)"

    /** As good as fits. A part too busy for any quality is made smaller. */
    private fun fit(part: Bitmap): ByteArray? {
        var b = part
        repeat(4) {
            for (q in QUALITIES) encode(b, q).let { if (it.size <= MAX_BYTES) return it }
            b = Bitmap.createScaledBitmap(b, maxOf(1, b.width * 3 / 4), maxOf(1, b.height * 3 / 4), true)
        }
        return null
    }

    @Suppress("DEPRECATION") // WEBP is what there is before Android 11; below quality 100 it is lossy too.
    private fun encode(b: Bitmap, quality: Int): ByteArray = ByteArrayOutputStream().also {
        b.compress(if (android.os.Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP, quality, it)
    }.toByteArray()

    private val QUALITIES = listOf(70, 45, 30, 20, 14, 8)
}
