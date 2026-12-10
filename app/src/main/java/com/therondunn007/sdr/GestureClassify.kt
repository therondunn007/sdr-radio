package com.therondunn007.sdr

/**
 * v1.7 — tune-vs-scroll gesture classification (pure Kotlin, no
 * Android imports, so the JVM suite can test it directly).
 *
 * The bug: a vertical scroll starting on the spectrum or waterfall
 * changed the frequency. Two leaks stacked: the views tuned on
 * ACTION_DOWN (so even the finger landing retuned), and every
 * ACTION_MOVE tuned on the x position regardless of direction (so a
 * mostly-vertical drag jittered the frequency as the finger moved).
 *
 * The rule: a drag only becomes a tune drag once it is clearly
 * horizontal — horizontal movement past the touch slop AND
 * dominating vertical movement. A mostly-vertical movement past
 * the slop is a scroll: the parent ScrollView takes it and the
 * frequency is untouched. Below the slop the gesture is undecided
 * (a clean tap may still follow). Ties go to scroll — an ambiguous
 * gesture must never retune.
 *
 * The views use this in ACTION_MOVE: UNDECIDED waits for more
 * movement, TUNE claims the gesture (disallow parent intercept,
 * start drag-tuning), SCROLL hands it to the parent (allow
 * intercept, never tune). The tap tune is deferred to ACTION_UP
 * (a clean tap), so a scroll's DOWN never retunes either.
 */
object GestureClassify {

    /** What a movement means so far. */
    enum class DragKind {
        /** Not past the slop yet — a tap may still follow. */
        UNDECIDED,
        /** Clearly horizontal past the slop — a tune drag. */
        TUNE,
        /** Mostly vertical past the slop — a scroll, never a tune. */
        SCROLL
    }

    /**
     * Classify a movement from the touch-down point: [dx]/[dy] are
     * the finger's displacement in px, [slopPx] is the touch slop
     * (ViewConfiguration.scaledTouchSlop). Horizontal must dominate
     * vertical past the slop for a tune; anything else past the slop
     * is a scroll.
     */
    fun classify(dx: Float, dy: Float, slopPx: Float): DragKind {
        val ax = kotlin.math.abs(dx)
        val ay = kotlin.math.abs(dy)
        if (maxOf(ax, ay) <= slopPx) return DragKind.UNDECIDED
        return if (ax > ay) DragKind.TUNE else DragKind.SCROLL
    }
}
