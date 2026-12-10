package com.therondunn007.sdr

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import java.util.Locale
import kotlin.math.max

/**
 * Live spectrum display: filled magnitude plot over the tuned band, with a
 * frequency axis and a marker line at the tuned frequency.
 *
 * The span state lives in the SHARED [ViewSpan] (same object as the
 * waterfall below it), so focusing/zooming in either view shows the same
 * region in the other. The FFT data covers the FULL sample-rate span; the
 * current zoom window is applied only at draw time (the visible bin range
 * is stretched across the width), so the frequency axis and the tuned
 * marker are always computed from the same view span and stay correct at
 * every zoom level.
 *
 * Touch (v1.3, identical to the waterfall): a tap focuses the view on the
 * tapped frequency (span halves, centred on the tap) and tunes there; a
 * drag tunes without changing zoom; pinch zooms anchored on the tuned
 * frequency (v1.7 — the focal point no longer pins the zoom); a
 * long-press is quick tune & zoom; a double-tap returns to the full
 * span. A tap counts only if the finger stays within the touch slop
 * and lifts within 300 ms. v1.7: a vertical scroll never changes the
 * frequency — the tap tune is deferred to ACTION_UP and a drag only
 * tunes once it is clearly horizontal ([GestureClassify]). When the
 * tuned frequency leaves the visible span, a tappable ◀ / ▶ chevron
 * at the edge re-centres on it. v1.5: a tap within ~14 px of an
 * identified peak snaps the tune to the peak's exact frequency (same
 * as the waterfall); the activity feeds this view the identified
 * signals via [setSignals].
 *
 * Threading: [updateSpectrum] may be called from the DSP thread. It copies
 * the magnitudes and uses [postInvalidate], so no caller-side locking is
 * needed. All drawing happens on the UI thread.
 */
class SpectrumView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    companion object {
        /** A tap lifts within this (ms) — longer is a drag / long-press. */
        private const val TAP_MAX_DURATION_MS = 300L
    }

    // dB window shown vertically. FFT magnitudes from Dsp are dBFS-ish, so
    // -110 dB is the floor and -10 dB is near full scale.
    private val dbMin = -110f
    private val dbMax = -10f

    /** Called when the user taps/drags to retune. [Boolean] is true for a
     *  tap-jump (clean tap: re-centre if off-screen or near the edge)
     *  and false for a drag (tune without re-centring). */
    var onTuneRequested: ((Long, Boolean) -> Unit)? = null

    /** Called when a tap (or long-press) is confirmed: focus on [Long]. */
    var onFocusRequested: ((Long) -> Unit)? = null

    /** Called on a double-tap: reset the shared span to full span. */
    var onResetZoomRequested: (() -> Unit)? = null

    /** Tuned frequency in Hz; set by the activity. The marker follows it. */
    @Volatile var tunedFreqHz: Long = 0L

    /**
     * Shared span state with the waterfall. The activity assigns the same
     * [ViewSpan] instance to both views; the default is only so the view
     * works standalone.
     */
    var span: ViewSpan = ViewSpan()

    @Volatile private var mags: FloatArray? = null

    /** Identified signals, fed by the activity (same list as the
     *  waterfall). Used only for tap-to-peak snapping (v1.5). */
    @Volatile private var signals: List<SignalInfo> = emptyList()

    /** Replace the identified-signal list (for tap-to-peak snapping). */
    fun setSignals(list: List<SignalInfo>) {
        signals = list.toList()
        postInvalidate()
    }

    // Tap / drag / long-press tracking — same model as WaterfallView.
    // v1.7: the tap tune is deferred to ACTION_UP and a drag only
    // tunes once GestureClassify says it is clearly horizontal, so a
    // vertical scroll never changes the frequency (see WaterfallView).
    private val doubleTapTimeout = ViewConfiguration.getDoubleTapTimeout()
    private val doubleTapSlop = ViewConfiguration.get(context).scaledDoubleTapSlop
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout()
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var downX = 0f
    private var downY = 0f
    private var downTimeMs = 0L
    private var movedBeyondTap = false
    /** v1.7: gesture classification so far (see [GestureClassify]). */
    private var dragKind = GestureClassify.DragKind.UNDECIDED
    /** v1.7: true once the gesture classified as a horizontal tune drag. */
    private var dragTuning = false
    /** v1.7: true once the gesture classified as a vertical scroll. */
    private var scrollGesture = false
    private var lastTapUpTimeMs = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var suppressFocus = false
    private var chevronTap = false
    private var longPressFired = false
    private var tapFreqHz = 0L
    private val focusRunnable = Runnable { onFocusRequested?.invoke(tapFreqHz) }
    private val longPressRunnable = Runnable {
        if (!movedBeyondTap && !chevronTap) {
            longPressFired = true
            removeCallbacks(focusRunnable)
            // v1.7: the DOWN no longer tunes (deferred tune), so the
            // long-press tunes here, then focuses (quick tune & zoom).
            tuneAtFreq(tapFreqHz, jump = true)
            onFocusRequested?.invoke(tapFreqHz)
        }
    }

    private val scaleDetector = ScaleGestureDetector(context, object :
        ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            removeCallbacks(focusRunnable)
            removeCallbacks(longPressRunnable)
            // v1.7: the DOWN no longer disallows parent interception
            // (a vertical scroll must reach the ScrollView), so a
            // pinch claims the gesture here instead.
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (span.sampleRateHz <= 0 || width <= 0) return true
            removeCallbacks(focusRunnable)
            // v1.7: pinch is anchored on the TUNED frequency; the
            // focal point only sets the scale.
            span.pinchTo(detector.scaleFactor, tunedFreqHz)
            return true
        }
    })

    private val bgPaint = Paint().apply { color = Color.parseColor("#0A1226") }
    private val gridPaint = Paint().apply {
        color = Color.parseColor("#22345C")
        strokeWidth = 1f
    }
    private val fillPaint = Paint().apply {
        color = Color.argb(90, 60, 180, 255)
        style = Paint.Style.FILL
    }
    private val linePaint = Paint().apply {
        color = Color.parseColor("#3FC1FF")
        strokeWidth = 2f
        style = Paint.Style.STROKE
        isAntiAlias = true
    }
    private val markerPaint = Paint().apply {
        color = Color.parseColor("#FFD166")
        strokeWidth = 2f
    }
    private val textPaint = Paint().apply {
        color = Color.parseColor("#9FB4D8")
        isAntiAlias = true
        textSize = sp(11f)
    }
    private val markerTextPaint = Paint().apply {
        color = Color.parseColor("#FFD166")
        isAntiAlias = true
        textSize = sp(11f)
        isFakeBoldText = true
    }
    private val chevronPaint = Paint().apply {
        color = Color.parseColor("#FFD166")
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    private fun sp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    /**
     * Push a fresh FFT magnitude frame. Safe to call from any thread.
     * The magnitudes cover the FULL sample-rate span (see [Dsp]); the
     * centre/rate arguments are accepted for the old call signature but
     * the span itself is owned by the shared [ViewSpan], set by the
     * activity on every retune — a late DSP frame must never move it.
     */
    fun updateSpectrum(db: FloatArray, centerFreqHz: Long, sampleRateHz: Int) {
        mags = db.copyOf()
        postInvalidate()
    }

    // ---- touch: tap focuses + tunes, drag tunes, pinch zooms,
    //      long-press quick-tunes + zooms, chevron re-centres ----
    // v1.7: a vertical scroll never changes the frequency. The DOWN
    // does NOT tune and does NOT disallow parent interception — the
    // tap tune is deferred to a clean UP, and a drag only tunes once
    // GestureClassify says it is clearly horizontal.

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (scaleDetector.isInProgress) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                removeCallbacks(focusRunnable)
                removeCallbacks(longPressRunnable)
                val now = event.eventTime
                downX = event.x
                downY = event.y
                downTimeMs = now
                movedBeyondTap = false
                dragKind = GestureClassify.DragKind.UNDECIDED
                dragTuning = false
                scrollGesture = false
                longPressFired = false
                chevronTap = chevronRect()?.contains(event.x, event.y) == true
                if (chevronTap) {
                    suppressFocus = false
                    return true
                }
                val isDoubleTap = now - lastTapUpTimeMs <= doubleTapTimeout &&
                    kotlin.math.hypot(event.x - lastTapX, event.y - lastTapY) <= doubleTapSlop
                suppressFocus = isDoubleTap
                // v1.5: snap to a nearby identified peak first, so a tap
                // on a spike tunes to the spike's exact frequency.
                tapFreqHz = SignalIdentifier.snapToPeak(
                    span.xToFreq(event.x, width), signals,
                    span.viewLowHz(), span.viewSpanHz(), width
                )
                // A double-tap is two quick in-place contacts, never a
                // scroll: tune immediately and reset the zoom, as before.
                if (isDoubleTap) {
                    tuneAtFreq(tapFreqHz, jump = true)
                    onResetZoomRequested?.invoke()
                } else {
                    postDelayed(longPressRunnable, longPressTimeout.toLong())
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!movedBeyondTap) {
                    dragKind = GestureClassify.classify(
                        event.x - downX, event.y - downY, touchSlop
                    )
                    when (dragKind) {
                        GestureClassify.DragKind.TUNE -> {
                            movedBeyondTap = true
                            dragTuning = true
                            removeCallbacks(longPressRunnable)
                            chevronTap = false
                            parent?.requestDisallowInterceptTouchEvent(true)
                        }
                        GestureClassify.DragKind.SCROLL -> {
                            movedBeyondTap = true
                            scrollGesture = true
                            removeCallbacks(longPressRunnable)
                            chevronTap = false
                            // Hand the gesture to the parent ScrollView;
                            // the frequency is never touched.
                            parent?.requestDisallowInterceptTouchEvent(false)
                        }
                        GestureClassify.DragKind.UNDECIDED -> {
                            // Still inside the slop: wait for more movement.
                        }
                    }
                }
                if (dragTuning && !chevronTap) tuneAt(event.x, jump = false)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                removeCallbacks(longPressRunnable)
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    performClick()
                    val liftedInTime = event.eventTime - downTimeMs <= TAP_MAX_DURATION_MS
                    if (chevronTap) {
                        if (!movedBeyondTap && liftedInTime) {
                            span.followTuned(tunedFreqHz, FollowRule.HARD_CENTRE)
                        }
                    } else if (!movedBeyondTap && !longPressFired && liftedInTime) {
                        // A clean tap: tune NOW (deferred from DOWN, so
                        // a scroll that started here never retuned).
                        tuneAtFreq(tapFreqHz, jump = true)
                        lastTapUpTimeMs = event.eventTime
                        lastTapX = event.x
                        lastTapY = event.y
                        if (!suppressFocus) {
                            postDelayed(focusRunnable, doubleTapTimeout.toLong())
                        }
                    } else {
                        lastTapUpTimeMs = 0L
                    }
                }
                suppressFocus = false
                chevronTap = false
                longPressFired = false
                dragKind = GestureClassify.DragKind.UNDECIDED
                dragTuning = false
                scrollGesture = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun tuneAt(x: Float, jump: Boolean) {
        if (span.sampleRateHz > 0 && width > 0) {
            onTuneRequested?.invoke(span.xToFreq(x, width), jump)
        }
    }

    /** Tune to an exact frequency (used for the snapped tap frequency). */
    private fun tuneAtFreq(freqHz: Long, jump: Boolean) {
        if (span.sampleRateHz > 0 && width > 0) {
            onTuneRequested?.invoke(freqHz, jump)
        }
    }

    /**
     * Rect of the tappable re-centre chevron, or null when the tuned
     * frequency is on-screen. The chevron sits at the edge the tuned
     * frequency left through, vertically centred on the plot.
     */
    private fun chevronRect(): RectF? {
        val dir = span.offScreenDirection(tunedFreqHz)
        if (dir == 0 || span.sampleRateHz <= 0 || width <= 0 || height <= 0) return null
        val size = dp(56f)
        val axisH = dp(18f)
        val plotH = height.toFloat() - axisH
        val cy = plotH / 2f
        val left = if (dir < 0) 0f else width.toFloat() - size
        return RectF(left, cy - size / 2f, left + size, cy + size / 2f)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val axisH = dp(18f)
        val plotH = h - axisH
        if (plotH <= 0f) return

        // Horizontal grid lines at -30 / -60 / -90 dB.
        for (db in listOf(-30f, -60f, -90f)) {
            val y = dbToY(db, plotH)
            canvas.drawLine(0f, y, w, y, gridPaint)
        }

        val data = mags
        val spanReady = span.sampleRateHz > 0 && span.baseCenterHz > 0
        if (data != null && data.size >= 2 && spanReady) {
            // Visible bin window of the full-span FFT data.
            val baseLow = span.baseCenterHz - span.sampleRateHz / 2
            val low = span.viewLowHz()
            val viewSpan = span.viewSpanHz()
            val n = data.size
            val binFreq = { i: Int ->
                baseLow + (i + 0.5) * span.sampleRateHz.toLong() / n
            }
            val i0 = ((low - baseLow).toFloat() / span.sampleRateHz.toFloat() * n)
                .toInt().coerceIn(0, n - 1)
            val i1 = (((low + viewSpan) - baseLow).toFloat() / span.sampleRateHz.toFloat() * n)
                .toInt().coerceIn(0, n - 1)
            val xOf = { i: Int -> (binFreq(i) - low).toFloat() / viewSpan.toFloat() * w }
            val path = Path()
            path.moveTo(0f, plotH)
            for (i in i0..max(i1, i0)) {
                path.lineTo(xOf(i), dbToY(data[i], plotH))
            }
            path.lineTo(w, plotH)
            path.close()
            canvas.drawPath(path, fillPaint)
            // Trace the top edge of the fill.
            val trace = Path()
            for (i in i0..max(i1, i0)) {
                val x = xOf(i)
                val y = dbToY(data[i], plotH)
                if (i == i0) trace.moveTo(x, y) else trace.lineTo(x, y)
            }
            canvas.drawPath(trace, linePaint)
        } else {
            textPaint.textAlign = Paint.Align.CENTER
            canvas.drawText("No signal — waiting for IQ data", w / 2f, plotH / 2f, textPaint)
            textPaint.textAlign = Paint.Align.LEFT
        }

        // Frequency axis: 5 ticks across the CURRENT view span.
        if (spanReady) {
            val low = span.viewLowHz()
            val viewSpan = span.viewSpanHz()
            textPaint.textAlign = Paint.Align.LEFT
            for (i in 0..4) {
                val f = low + viewSpan * i / 4
                val x = w * i / 4f
                canvas.drawText(fmtMhz(f), x + if (i == 0) 2f else -14f, h - dp(4f), textPaint)
            }
            // Tuned-frequency marker (follows the tuned frequency).
            val tx = span.freqToX(tunedFreqHz, width)
            if (tx in 0f..w) {
                canvas.drawLine(tx, 0f, tx, plotH, markerPaint)
                markerTextPaint.textAlign = Paint.Align.CENTER
                canvas.drawText(
                    fmtMhz(tunedFreqHz),
                    tx.coerceIn(30f, maxOf(30f, w - 30f)),
                    dp(12f), markerTextPaint
                )
                markerTextPaint.textAlign = Paint.Align.LEFT
            }
            // Off-screen chevron (see WaterfallView): tappable ◀ / ▶ that
            // hard-centres on the tuned frequency.
            val chev = chevronRect()
            if (chev != null) {
                val dir = span.offScreenDirection(tunedFreqHz)
                val cy = chev.centerY()
                val tipX = if (dir < 0) chev.left + dp(6f) else chev.right - dp(6f)
                val baseX = if (dir < 0) chev.left + dp(22f) else chev.right - dp(22f)
                val halfH = dp(11f)
                val tri = Path().apply {
                    moveTo(tipX, cy)
                    lineTo(baseX, cy - halfH)
                    lineTo(baseX, cy + halfH)
                    close()
                }
                canvas.drawPath(tri, chevronPaint)
                markerTextPaint.textAlign = if (dir < 0) Paint.Align.LEFT else Paint.Align.RIGHT
                val labelX = if (dir < 0) chev.right + dp(2f) else chev.left - dp(2f)
                canvas.drawText(fmtMhz(tunedFreqHz), labelX, cy + dp(4f), markerTextPaint)
                markerTextPaint.textAlign = Paint.Align.LEFT
            }
        }
    }

    private fun dbToY(db: Float, plotH: Float): Float {
        val t = ((db - dbMin) / (dbMax - dbMin)).coerceIn(0f, 1f)
        return plotH - t * plotH
    }

    private fun fmtMhz(hz: Long): String =
        String.format(Locale.US, "%.3f", hz / 1_000_000.0)
}
