package com.lanqi.weiassist.phone

/**
 * The screen as a few thousand colours, to tell cheaply whether it changed: no model has to look for that. [w] x [h]
 * cells, row by row, as 0xRRGGBB, of a [screenW] x [screenH] screen (the pixels of tap_at).
 */
class Look(val w: Int, val h: Int, private val cells: IntArray, val screenW: Int, val screenH: Int) {
    init { require(w > 0 && h > 0 && cells.size == w * h) { "a look of $w x $h needs as many cells" } }

    /** The share of cells that look different in [other], 0 to 1; a screen of another shape is all different. */
    fun changed(other: Look): Double = changedIn(other, 0 until w, 0 until h)

    /** Likewise for what is around the point ([x], [y]) of the screen: about a button's size. */
    fun changedAt(other: Look, x: Int, y: Int): Double {
        val cx = (x.toLong() * w / screenW).toInt().coerceIn(0, w - 1)
        val cy = (y.toLong() * h / screenH).toInt().coerceIn(0, h - 1)
        val r = (maxOf(w, h) * AROUND).toInt().coerceAtLeast(1)
        return changedIn(other, maxOf(0, cx - r)..minOf(w - 1, cx + r), maxOf(0, cy - r)..minOf(h - 1, cy + r))
    }

    private fun changedIn(other: Look, xs: IntRange, ys: IntRange): Double {
        if (other.w != w || other.h != h) return 1.0
        var n = 0
        for (y in ys) for (x in xs) if (differ(cells[y * w + x], other.cells[y * w + x])) n++
        return n.toDouble() / (xs.count() * ys.count())
    }

    private fun differ(a: Int, b: Int): Boolean =
        listOf(16, 8, 0).any { s -> kotlin.math.abs((a shr s and 0xff) - (b shr s and 0xff)) > COLOUR }

    companion object {
        /** Cells along the screen's long side. */
        const val LONG = 160
        /** Half the side of the square looked at around a point, as a share of the long side. */
        private const val AROUND = 0.025
        /** A colour channel may move this much (of 255) and count as the same: light effects, JPEG noise. */
        private const val COLOUR = 40

        /**
         * This share of the cells around a point changed: it is something else now. From a real match (Hearthstone's End
         * turn button): 0.49 or more between the two players' turns, 0.28 at most within one.
         */
        const val DIFFERENT = 0.38
        /** At most this share of the whole screen still changes: it has come to rest, but for its ambient effects. */
        const val AT_REST = 0.005

        /** The size of a look at a [screenW] x [screenH] screen. */
        fun size(screenW: Int, screenH: Int): Pair<Int, Int> =
            (LONG.toDouble() / maxOf(screenW, screenH)).let { s -> (screenW * s).toInt().coerceAtLeast(1) to (screenH * s).toInt().coerceAtLeast(1) }
    }
}
