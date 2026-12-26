package com.lanqi.weiassist.phone

/** The user's own touches come first: when a task on the phone's own screen has to wait for them, and what it is told. */
object UserTouch {
    /** Without a touch for this long, the user is done. Only that a finger comes down is known, not when it is lifted. */
    const val QUIET_MS = 3_000L
    /** What they touched may still move: a long drag, a list that glides. For so long after the touch that is taken for theirs. */
    private const val MOVING_MS = 10_000L
    private const val STILL_MS = 500L
    /** The longest a call waits; after that its agent decides. */
    const val WAIT_MS = 30_000L

    const val IN_USE = "Not done: the user is using the phone themselves right now. Wait with native_wait, then look at the screen again. If it goes on, stop and tell them how far you got."
    const val CHANGED = "Not done: the user touched the screen after you last saw it, and it is not the same now. Go on with the task from the screen as it is now. Keep what they seem to have meant (something typed, chosen or opened); a stray touch you may put right yourself. Ask only if you can't tell and it matters."
    const val CUT = "the user touched the screen meanwhile, which ends a gesture. Look at the screen before you go on"

    /** Whether the user is busy with the screen: [sinceTouch] ms after a finger came down, [sinceChange] after the app last changed. */
    fun busy(sinceTouch: Long, sinceChange: Long): Boolean = sinceTouch < QUIET_MS || sinceTouch < MOVING_MS && sinceChange < STILL_MS

    /**
     * Wait until the user is done. Null when they are, or why the action isn't to be done: [interrupted]'s reason, or [IN_USE].
     * The times [touched] and [changed] are [clock]'s.
     */
    suspend fun await(clock: () -> Long, pause: suspend (Long) -> Unit, touched: () -> Long, changed: () -> Long, interrupted: () -> String?): String? {
        val start = clock()
        while (true) {
            val now = clock()
            if (!busy(now - touched(), now - changed())) return null
            interrupted()?.let { return it }
            if (now - start >= WAIT_MS) return IN_USE
            pause(200)
        }
    }
}
