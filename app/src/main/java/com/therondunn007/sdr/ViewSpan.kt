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
 * - Zoom anchoring (v1.7): every zoom (buttons or pinch) keeps the
 *   TUNED frequency at the same on-screen position (same fraction
 *   across the view) while the span changes. If the tuned frequency
 *   is off-screen when a zoom starts, the view re-centres on it
 *   first and then zooms around it. Zooming never moves the tuned
 *   frequency; only a tap elsewhere does (tap-to-focus). The pinch
 *   focal point no longer pins the zoom — the tuned frequency is
 *   the anchor (v1.3 pinned the focal frequency, which let the view
 *   drift away from the frequency being listened to).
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

    /**
     * v1.7 — zoom anchor: the centre that keeps [tunedFreqHz] at the
     * same fraction across the view when the span becomes
     * [newSpanHz]. The fraction is measured on the CURRENT span; if
     * the tuned frequency is off-screen, the fraction is 1/2 (the
     * view re-centres on it first, then zooms around it). The clamp
     * may shift the centre at the edges of the full span, where the
     * fraction cannot be preserved exactly.
     */
    private fun anchoredCenterHz(tunedFreqHz: Long, newSpanHz: Long): Long {
        val oldSpan = viewSpanHz()
        if (oldSpan <= 0L || newSpanHz <= 0L) return tunedFreqHz
        val frac = if (contains(tunedFreqHz)) {
            (tunedFreqHz - viewLowHz()).toFloat() / oldSpan.toFloat()
        } else 0.5f
        return (tunedFreqHz - (frac * newSpanHz).toLong() + newSpanHz / 2)
            .coerceAtLeast(0L)
    }

    /** Zoom in one step (x2), keeping the tuned frequency at the same
     *  on-screen position (v1.7 anchor). The anchored centre is
     *  computed BEFORE the factor changes — the fraction is measured
     *  on the OLD span. */
    fun zoomIn(tunedFreqHz: Long) {
        if (sampleRateHz <= 0) return
        val newFactor = min(MAX_ZOOM, zoomFactor * FOCUS_ZOOM_STEP)
        val newSpanHz = (sampleRateHz / newFactor).toLong().coerceAtLeast(1L)
        val newCenter = anchoredCenterHz(tunedFreqHz, newSpanHz)
        zoomFactor = newFactor
        zoomCenterHz = newCenter
        clampZoomCenter()
        notifyChanged()
    }

    /** Zoom out one step (/2), keeping the tuned frequency at the same
     *  on-screen position (v1.7 anchor); reaching 1x returns to the
     *  full span centred on the tuned frequency. */
    fun zoomOut(tunedFreqHz: Long) {
        if (sampleRateHz <= 0) return
        if (zoomFactor <= MIN_ZOOM) return
        val newFactor = (zoomFactor / FOCUS_ZOOM_STEP).coerceAtLeast(MIN_ZOOM)
        val newSpanHz = (sampleRateHz / newFactor).toLong().coerceAtLeast(1L)
        val newCenter = if (newFactor <= MIN_ZOOM) baseCenterHz
            else anchoredCenterHz(tunedFreqHz, newSpanHz)
        zoomFactor = newFactor
        zoomCenterHz = newCenter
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
     * Pinch zoom (v1.7): [scaleFactor] is the gesture's scale
     * multiplier applied to the current zoom factor. The zoom is
     * anchored on the TUNED frequency ([tunedFreqHz]) — it keeps its
     * on-screen position while the span changes (same rule as the
     * +/- buttons). The pinch focal point only sets the scale, not
     * the anchor: pinching anywhere must not drag the view away from
     * the frequency being listened to.
     */
    fun pinchTo(scaleFactor: Float, tunedFreqHz: Long) {
        if (sampleRateHz <= 0) return
        val newFactor = (zoomFactor * scaleFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
        val newSpanHz = (sampleRateHz / newFactor).toLong().coerceAtLeast(1L)
        val newCenter = if (newFactor <= MIN_ZOOM) baseCenterHz else
            anchoredCenterHz(tunedFreqHz, newSpanHz)
        zoomFactor = newFactor
        zoomCenterHz = newCenter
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
