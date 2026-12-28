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

    /**
     * The place ([x], [y]) that is waited on, as it was [before] (null: as it is first seen). It has changed once it keeps
     * another look for two pictures: an effect that flies past is none, seen in a game (Hearthstone) over the End turn
     * button. A place that goes on changing counts too, after [RESTLESS] pictures.
     */
    class Place(private var before: Look?, private val x: Int, private val y: Int) {
        private var last: Look? = null
        private var times = 0
        /** It looked different just now, and the next picture tells. */
        val unsure get() = times > 0

        fun changed(now: Look): Boolean {
            val old = before ?: now.also { before = it }
            if (old.changedAt(now, x, y) < DIFFERENT) { times = 0; last = null; return false }
            val still = last?.let { it.changedAt(now, x, y) < DIFFERENT } == true
            last = now
            return still || ++times >= RESTLESS
        }
    }

    companion object {
        private const val RESTLESS = 6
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

        /** How long a screen may take to come to rest before it is taken as it is. */
        private const val REST_MS = 2_500L
        /** Between two pictures that are compared; Android gives no more than one every third of a second. */
        private const val APART_MS = 350L
        /** How long a game may take to show the first of what a tap does. */
        private const val REACT_MS = 900L

        /**
         * The screen's picture, as [take] gets it, once it has come to rest: a game draws its moves without telling
         * accessibility. As long as it looks as it did [before] the action, the game may only be slow to begin, and is given
         * time for that. A screen that never rests is taken as it is in the end. Null when there is no picture to be had.
         */
        suspend fun <P> rested(before: Look?, clock: () -> Long, pause: suspend (Long) -> Unit, take: suspend () -> Pair<P, Look>?): Pair<P, Look>? {
            val start = clock()
            var taken = start
            var last = take() ?: return null
            while (clock() - start < REST_MS) {
                pause((taken + APART_MS - clock()).coerceAtLeast(0))
                taken = clock()
                val next = take() ?: return null
                val still = last.second.changed(next.second) <= AT_REST
                last = next
                if (still && (before == null || before.changed(next.second) > AT_REST || taken - start >= REACT_MS)) break
            }
            return last
        }

        /** The size of a look at a [screenW] x [screenH] screen. */
        fun size(screenW: Int, screenH: Int): Pair<Int, Int> =
            (LONG.toDouble() / maxOf(screenW, screenH)).let { s -> (screenW * s).toInt().coerceAtLeast(1) to (screenH * s).toInt().coerceAtLeast(1) }
    }
}
