package com.therondunn007.sdr

import kotlin.math.min

/**
 * Shared frequency-span state for the spectrum analyzer and the waterfall
 * (v1.3). Both views show the SAME frequency axis, so they share one span:
 * whichever view the user taps, pinches or zooms, the other view shows the
 * same focused region. The spectrum's FFT data and the waterfall's bitmap
 * both cover the FULL sample-rate span; the current zoom window is applied
 * only at draw time, so labels and the frequency scale are always computed
 * from the same view span and stay correct at every zoom level in both
 * views.
 *
 * - Tap-to-focus: [focusOn] halves the span (zoom factor x2, capped at
 *   MAX_ZOOM) and centres it on the tapped frequency. Repeated taps zoom
 *   deeper: 1x -> 2x -> 4x -> 8x -> 16x. Already at 16x, a tap just
 *   re-centres.
 * - Follow rule (three tiers, AetherSDR pattern) — the view does NOT
 *   re-centre on every tune. [followTuned] applies the rule for the tune
 *   that just happened: step/drag tuning ([FollowRule.NUDGE]) never
 *   re-centres, it only nudges the view when the tuned line gets within
 *   12% of the edge; a tap jump ([FollowRule.RECENTRE_IF_EDGE]) re-centres
 *   only if the target is off-screen or within 18% of the edge; a typed
 *   frequency, preset, bookmark or ATC jump ([FollowRule.HARD_CENTRE])
 *   hard-centres. [offScreenDirection] tells the views when to show the
 *   tappable re-centre chevron.
 * - Double-tap / zoom-out: [resetZoom] returns to the full band span.
 *
 * Threading: fields are read on the draw thread and written from the UI
 * thread (touch handlers, zoom buttons, retunes); volatile keeps them
 * coherent without a lock, as the waterfall's fields were before the
 * refactor. [onChanged] is invoked on the UI thread after every mutation
 * (all mutations happen on the UI thread); the activity uses it to
 * invalidate both views. Pure Kotlin — no Android imports — so the JVM
 * suite can test this class directly.
 */
class ViewSpan {

    companion object {
        const val MIN_ZOOM = 1f
        const val MAX_ZOOM = 16f
        /** Each tap-to-focus halves the span (zoom factor x2). */
        const val FOCUS_ZOOM_STEP = 2f
        /** NUDGE margin: the tuned line is kept this far inside the edge. */
        const val NUDGE_MARGIN_FRAC = 0.12f
        /** RECENTRE_IF_EDGE margin: targets inside this band re-centre. */
        const val RECENTRE_EDGE_FRAC = 0.18f
    }

    /** Centre of the FULL sample-rate span (the tuned frequency). */
    @Volatile var baseCenterHz: Long = 0L

    /** Full sample-rate span in Hz (e.g. 1,024,000). */
    @Volatile var sampleRateHz: Int = 0

    /** 1x = full span; 16x = span / 16. */
    @Volatile var zoomFactor: Float = 1f

    /** Centre frequency of the current (possibly zoomed) view. */
    @Volatile var zoomCenterHz: Long = 0L

    /** Called on the UI thread after any span mutation. */
    var onChanged: (() -> Unit)? = null

    /**
     * Set the base span (full sample-rate span around [centerFreqHz]).
     * This sets the base only — it does NOT move the zoom centre. The
     * centre is the [followTuned] rule's job, so a retune while zoomed in
     * never yanks the view. At 1x the clamp below snaps the centre to the
     * base centre anyway (the full span is always centred on the tuned
     * frequency).
     */
    fun setView(centerFreqHz: Long, sampleRateHz: Int) {
        baseCenterHz = centerFreqHz
        this.sampleRateHz = sampleRateHz
        clampZoomCenter()
        notifyChanged()
    }

    /**
     * Apply the three-tier follow rule after a retune to [tunedFreqHz].
     * The caller picks the rule for the tune that just happened; see
     * [FollowRule].
     */
    fun followTuned(tunedFreqHz: Long, rule: FollowRule) {
        if (sampleRateHz <= 0) return
        when (rule) {
            FollowRule.NUDGE -> followNudge(tunedFreqHz)
            FollowRule.RECENTRE_IF_EDGE -> followRecentreIfEdge(tunedFreqHz)
            FollowRule.HARD_CENTRE -> {
                if (zoomCenterHz != tunedFreqHz) {
                    zoomCenterHz = tunedFreqHz
                    clampZoomCenter()
                    notifyChanged()
                }
            }
        }
    }

    /**
     * NUDGE: never re-centre. If the tuned line is within 12% of an edge
     * (or off-screen), shift the view just enough to put it 12% inside
     * that edge. Otherwise the view does not move at all.
     */
    private fun followNudge(tunedFreqHz: Long) {
        val span = viewSpanHz()
        if (span <= 0L) return
        val low = viewLowHz()
        val margin = (span * NUDGE_MARGIN_FRAC).toLong()
        val newCenter = when {
            tunedFreqHz < low + margin -> tunedFreqHz - margin + span / 2
            tunedFreqHz > low + span - margin -> tunedFreqHz - span / 2 + margin
            else -> return
        }
        if (newCenter != zoomCenterHz) {
            zoomCenterHz = newCenter
            clampZoomCenter()
            notifyChanged()
        }
    }

    /**
     * RECENTRE_IF_EDGE: re-centre on the tuned frequency, but only when it
     * is off-screen or within 18% of an edge. Otherwise the view does not
     * move at all.
     */
    private fun followRecentreIfEdge(tunedFreqHz: Long) {
        val span = viewSpanHz()
        if (span <= 0L) return
        val low = viewLowHz()
        val edge = (span * RECENTRE_EDGE_FRAC).toLong()
        if (tunedFreqHz < low + edge || tunedFreqHz > low + span - edge) {
            if (zoomCenterHz != tunedFreqHz) {
                zoomCenterHz = tunedFreqHz
                clampZoomCenter()
                notifyChanged()
            }
        }
    }

    /**
     * -1 when [freqHz] is left of the visible span, +1 when right of it,
     * 0 when visible. The views use this to show the tappable re-centre
     * chevron (◀ / ▶) when the tuned frequency has left the screen.
     */
    fun offScreenDirection(freqHz: Long): Int {
        val span = viewSpanHz()
        if (span <= 0L) return 0
        val low = viewLowHz()
        return when {
            freqHz < low -> -1
            freqHz > low + span -> 1
            else -> 0
        }
    }

    /**
     * Tap-to-focus: narrow the span around [freqHz] and centre on it.
     * Halves the current span (zoom factor x2, capped at MAX_ZOOM).
     */
    fun focusOn(freqHz: Long) {
        if (sampleRateHz <= 0) return
        zoomFactor = min(MAX_ZOOM, zoomFactor * FOCUS_ZOOM_STEP)
        zoomCenterHz = freqHz
        clampZoomCenter()
        notifyChanged()
    }

    /** Zoom in one step (x2), centred on the tuned frequency. */
    fun zoomIn(tunedFreqHz: Long) {
        if (sampleRateHz <= 0) return
        zoomFactor = min(MAX_ZOOM, zoomFactor * FOCUS_ZOOM_STEP)
        zoomCenterHz = tunedFreqHz
        clampZoomCenter()
        notifyChanged()
    }

    /** Zoom out one step (/2); reaching 1x returns to the full span. */
    fun zoomOut() {
        if (sampleRateHz <= 0) return
        zoomFactor = (zoomFactor / FOCUS_ZOOM_STEP).coerceAtLeast(MIN_ZOOM)
        if (zoomFactor <= MIN_ZOOM) zoomCenterHz = baseCenterHz
        clampZoomCenter()
        notifyChanged()
    }

    /** Return to the full span (1x). */
    fun resetZoom() {
        zoomFactor = MIN_ZOOM
        zoomCenterHz = baseCenterHz
        notifyChanged()
    }

    /**
     * Pinch zoom: [scaleFactor] is the gesture's scale multiplier applied
     * to the current zoom factor. [focalFreqHz] is the frequency under the
     * pinch focal point, measured on the OLD span by the caller; it stays
     * pinned to the same screen x after the zoom.
     */
    fun pinchTo(scaleFactor: Float, focalFreqHz: Long, focusX: Float, width: Int) {
        if (sampleRateHz <= 0 || width <= 0) return
        val newFactor = (zoomFactor * scaleFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
        val newSpanHz = (sampleRateHz / newFactor).toLong().coerceAtLeast(1L)
        zoomFactor = newFactor
        zoomCenterHz = if (newFactor <= MIN_ZOOM) baseCenterHz else
            focalFreqHz + ((0.5f - focusX / width.toFloat()) * newSpanHz.toFloat()).toLong()
        clampZoomCenter()
        notifyChanged()
    }

    /** Current visible span in Hz. */
    fun viewSpanHz(): Long =
        if (sampleRateHz <= 0) 0L else (sampleRateHz / zoomFactor).toLong().coerceAtLeast(1L)

    /** Lowest visible frequency in Hz. */
    fun viewLowHz(): Long = zoomCenterHz - viewSpanHz() / 2

    /** True when [freqHz] is inside the current visible span. */
    fun contains(freqHz: Long): Boolean {
        val span = viewSpanHz()
        if (span <= 0L) return false
        val low = viewLowHz()
        return freqHz in low..(low + span)
    }

    private fun clampZoomCenter() {
        if (sampleRateHz <= 0) return
        val span = viewSpanHz()
        if (span >= sampleRateHz) {
            zoomCenterHz = baseCenterHz
            return
        }
        val low = baseCenterHz - sampleRateHz / 2 + span / 2
        val high = baseCenterHz + sampleRateHz / 2 - span / 2
        zoomCenterHz = zoomCenterHz.coerceIn(low, high)
    }

    /** Pixel x for a frequency in the current view span. */
    fun freqToX(freqHz: Long, width: Int): Float {
        val span = viewSpanHz()
        if (span <= 0L || width <= 0) return -1f
        return (freqHz - viewLowHz()).toFloat() / span.toFloat() * width.toFloat()
    }

    /** Frequency at pixel x in the current view span. */
    fun xToFreq(x: Float, width: Int): Long {
        val span = viewSpanHz()
        if (span <= 0L || width <= 0) return baseCenterHz
        return viewLowHz() + (x / width.toFloat() * span).toLong()
    }

    private fun notifyChanged() {
        onChanged?.invoke()
    }
}

/** How the view follows a retune (three-tier rule, v1.3). */
enum class FollowRule {
    /** Step buttons / fine slider / drag: never re-centre, nudge at the edge. */
    NUDGE,
    /** Tap jump: re-centre only if the target is off-screen or near the edge. */
    RECENTRE_IF_EDGE,
    /** Typed frequency / preset / bookmark / ATC jump: hard-centre. */
    HARD_CENTRE
}
