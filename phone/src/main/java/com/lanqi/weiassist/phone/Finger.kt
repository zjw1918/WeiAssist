package com.lanqi.weiassist.phone

import org.json.JSONObject

/**
 * One finger of a `gesture`: down at [points]' first after [startMs], through the others at an even speed over [moveMs], still
 * for [holdMs], up. Several together zoom, or hold a joystick while another one fires.
 */
data class Finger(val points: List<Pair<Float, Float>>, val startMs: Long, val moveMs: Long, val holdMs: Long) {
    val movedMs get() = startMs + moveMs
    val endMs get() = movedMs + holdMs

    private val lengths = points.zipWithNext { a, b -> kotlin.math.hypot(b.first - a.first, b.second - a.second) }

    /** Where it is at [ms], and the points it has passed by then. */
    private fun at(ms: Long): Pair<Pair<Float, Float>, Int> {
        val total = lengths.sum()
        if (total == 0f || ms >= movedMs) return points.last() to points.size
        var left = total * (ms - startMs).coerceAtLeast(0) / moveMs
        for ((i, l) in lengths.withIndex()) {
            if (left < l) return points[i].let { (x, y) -> (x + (points[i + 1].first - x) * left / l) to (y + (points[i + 1].second - y) * left / l) } to i + 1
            left -= l
        }
        return points.last() to points.size
    }

    /** Its way from [from] to [to], corners included; one point while it is still. */
    fun between(from: Long, to: Long): List<Pair<Float, Float>> {
        val (start, passed) = at(from)
        val (end, then) = at(to)
        return (listOf(start) + points.subList(passed, maxOf(passed, then)) + end).fold(emptyList()) { way, p -> if (way.lastOrNull() == p) way else way + p }
    }

    /** It stays within a finger's width of where it came down: that clicks. */
    fun taps(slop: Double): Boolean = points.all { (x, y) -> kotlin.math.hypot((x - points[0].first).toDouble(), (y - points[0].second).toDouble()) <= slop }

    companion object {
        const val MAX_FINGERS = 5
        const val MAX_POINTS = 30
        const val MAX_MS = 10_000L
        /** Times are multiples of this, so that no part of a gesture is too short to be done. */
        private const val GRAIN = 20L

        /** A gesture's arguments as fingers; a failure's message says what is wrong with them. */
        fun parse(args: JSONObject): Result<List<Finger>> = runCatching {
            val list = args.optJSONArray("fingers")
            require(list != null && list.length() in 1..MAX_FINGERS) { "Give fingers: 1 to $MAX_FINGERS of them, each {points: [{x, y}, …]}." }
            (0 until list.length()).map { i ->
                val f = requireNotNull(list.optJSONObject(i)) { "finger ${i + 1} is no object" }
                val p = f.optJSONArray("points")
                require(p != null && p.length() in 1..MAX_POINTS) { "finger ${i + 1} needs points: 1 to $MAX_POINTS of them, each {x, y}" }
                val points = (0 until p.length()).map { n ->
                    val o = p.optJSONObject(n)
                    require(o != null && o.has("x") && o.has("y")) { "point ${n + 1} of finger ${i + 1} needs x and y" }
                    o.optDouble("x").toFloat().coerceAtLeast(0f) to o.optDouble("y").toFloat().coerceAtLeast(0f)
                }
                fun ms(key: String, default: Long, min: Long) = (f.optLong(key, default).coerceIn(min, MAX_MS) + GRAIN - 1) / GRAIN * GRAIN
                Finger(points, ms("start_ms", 0, 0), ms("duration_ms", if (points.size > 1) 300 else 60, GRAIN * 2), ms("hold_ms", 0, 0))
            }
        }

        /** The moments between which no finger changes its speed: from the start to the end, and where one that moved then stays. */
        fun cuts(fingers: List<Finger>): List<Long> =
            (listOf(0L, fingers.maxOf { it.endMs }) + fingers.filter { it.points.size > 1 && it.holdMs > 0 }.map { it.movedMs }).distinct().sorted()

        /** For the shell helper: each finger's start, move and hold time, how many points, and those. */
        fun pack(fingers: List<Finger>): FloatArray = fingers.flatMap { f ->
            listOf(f.startMs.toFloat(), f.moveMs.toFloat(), f.holdMs.toFloat(), f.points.size.toFloat()) + f.points.flatMap { listOf(it.first, it.second) }
        }.toFloatArray()
    }
}
