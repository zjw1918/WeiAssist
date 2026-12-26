package com.lanqi.weiassist.phone

/**
 * A screenshot for the model, with the sizes it needs to tap what it sees: the screen's (what tap_at takes) and
 * the picture's. A virtual display may be 720 px wide while the phone's own screen is 1080, so a fixed factor
 * sends taps off the screen.
 */
data class Shot(
    val jpegBase64: String, val screenW: Int, val screenH: Int, val imageW: Int, val imageH: Int,
    /** The same picture's colours, to tell later whether the screen still looks so; not part of [pack]. */
    val look: Look? = null,
    /** The part of the screen it shows, or null: all of it. */
    val area: Area? = null,
) {
    /** A part of the screen, in its pixels. */
    data class Area(val x: Int, val y: Int, val w: Int, val h: Int) {
        /** What of it is on a screen of this size; never so small that nothing could be seen. */
        fun within(screenW: Int, screenH: Int): Area {
            val w = w.coerceIn(minOf(MIN_AREA, screenW), screenW)
            val h = h.coerceIn(minOf(MIN_AREA, screenH), screenH)
            return Area(x.coerceIn(0, screenW - w), y.coerceIn(0, screenH - h), w, h)
        }

        /** The size of its picture: small print is easier to read enlarged. */
        fun size(): Pair<Int, Int> =
            minOf(2f, MAX_SHORT.toFloat() / minOf(w, h), MAX_LONG.toFloat() / maxOf(w, h)).let { (w * it).toInt().coerceAtLeast(1) to (h * it).toInt().coerceAtLeast(1) }

        companion object {
            /** From two corners, in any order; null if [a] names none. */
            fun of(a: org.json.JSONObject): Area? {
                if (listOf("x1", "y1", "x2", "y2").any { !a.has(it) }) return null
                val (x1, y1) = a.optInt("x1") to a.optInt("y1")
                val (x2, y2) = a.optInt("x2") to a.optInt("y2")
                return Area(minOf(x1, x2), minOf(y1, y2), kotlin.math.abs(x2 - x1), kotlin.math.abs(y2 - y1))
            }
        }
    }

    /** As the phone tool's string answer: one header line, then the base64 JPEG. */
    fun pack(): String = "$HEADER ${screenW}x$screenH ${imageW}x$imageH${area?.let { " ${it.x},${it.y},${it.w},${it.h}" }.orEmpty()}\n$jpegBase64"

    /** What the model reads with the picture. */
    fun caption(): String =
        if (area != null) "Close-up of x ${area.x} to ${area.x + area.w}, y ${area.y} to ${area.y + area.h} of the ${screenW}x$screenH screen, ${imageW}x$imageH px. " +
            "For native_tap_at and the like: x = ${area.x} + ${factor(area.w)} times the picture's x, y = ${area.y} + ${factor(area.w)} times its y."
        else if (screenW == imageW && screenH == imageH) "Screenshot of the whole screen, ${imageW}x$imageH px: native_tap_at, native_drag and native_steps take these pixels as they are."
        else "Screenshot scaled to ${imageW}x$imageH px; the screen is ${screenW}x$screenH. For native_tap_at, native_drag and native_steps, multiply x and y by ${factor(screenW)}."

    private fun factor(shown: Int): String = (shown.toDouble() / imageW).let { f -> "%.3f".format(java.util.Locale.ROOT, f).trimEnd('0').trimEnd('.') }

    companion object {
        private const val HEADER = "@shot"

        /** The model's picture: short side at most this, so a phone held upright stays 720 wide as before. */
        const val MAX_SHORT = 720
        /** And long side at most this: a landscape phone (a game, an editor) gets 1600x720, not 720x324. */
        const val MAX_LONG = 1600
        private const val MIN_AREA = 60

        /**
         * The size of the model's picture of a [screenW] x [screenH] screen: within [MAX_SHORT] and [MAX_LONG] in
         * either orientation (phone, tablet, landscape), scaled down, never up. A fixed width made a landscape
         * screen so small that a game's score couldn't be read.
         */
        fun forModel(screenW: Int, screenH: Int): Pair<Int, Int> =
            fit(screenW, screenH, minOf(MAX_SHORT.toFloat() / minOf(screenW, screenH), MAX_LONG.toFloat() / maxOf(screenW, screenH)))

        /** [maxWidth] wide at most (previews), scaled down, never up. */
        fun scaled(screenW: Int, screenH: Int, maxWidth: Int): Pair<Int, Int> = fit(screenW, screenH, maxWidth.toFloat() / screenW)

        private fun fit(w: Int, h: Int, scale: Float): Pair<Int, Int> =
            minOf(1f, scale).let { s -> (w * s).toInt().coerceAtLeast(1) to (h * s).toInt().coerceAtLeast(1) }

        /** An answer of the phone tools as its words and the picture that may follow them, see [PhoneTools]. */
        fun split(answer: String): Pair<String, Shot?> {
            // No line of a screen as read starts so: elements are listed as "[id] …", without line breaks.
            val at = if (answer.startsWith("$HEADER ")) 0 else answer.indexOf("\n$HEADER ").let { if (it < 0) return answer to null else it + 1 }
            return parse(answer.substring(at))?.let { answer.substring(0, at).trimEnd() to it } ?: (answer to null)
        }

        /** A packed shot, or null for anything else (an error or other message for the model). */
        fun parse(s: String): Shot? {
            if (!s.startsWith("$HEADER ")) return null
            val nl = s.indexOf('\n').takeIf { it > 0 } ?: return null
            val parts = s.substring(HEADER.length + 1, nl).split(' ')
            val (sw, sh) = parts.getOrNull(0)?.split('x')?.mapNotNull { it.toIntOrNull() }?.takeIf { it.size == 2 } ?: return null
            val (iw, ih) = parts.getOrNull(1)?.split('x')?.mapNotNull { it.toIntOrNull() }?.takeIf { it.size == 2 } ?: return null
            val area = parts.getOrNull(2)?.split(',')?.mapNotNull { it.toIntOrNull() }?.takeIf { it.size == 4 }?.let { (x, y, w, h) -> Area(x, y, w, h) }
            return Shot(s.substring(nl + 1), sw, sh, iw, ih, area = area)
        }
    }
}
