package com.therondunn007.sdr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Scrolling waterfall: newest spectrum row at the top, history scrolling
 * down. The bitmap stores rows across the FULL sample-rate span; the current
 * zoom window is applied only at draw time (source rect), so the frequency
 * scale, tuned marker and signal labels are always computed from the same
 * view span and stay correct at every zoom level.
 *
 * The span state lives in the SHARED [ViewSpan] (same object as the
 * spectrum analyzer above it), so focusing/zooming in either view shows the
 * same region in the other.
 *
 * - Zoom: pinch (ScaleGestureDetector) or [zoomIn]/[zoomOut] (1x–16x).
 *   v1.7: every zoom is anchored on the TUNED frequency — it keeps
 *   its on-screen position while the span changes. Zooming out to
 *   1x returns to the full span.
 * - Tap-to-focus (v1.3): a tap focuses the view on the tapped frequency
 *   (span halves, centred on the tap) and tunes there. The focus is
 *   confirmed after the double-tap timeout, so a double-tap can cancel it
 *   and reset to the full span instead. A drag tunes without changing zoom.
 * - v1.7: a vertical scroll never changes the frequency. The tap tune
 *   is deferred to ACTION_UP (a clean tap), and a drag only tunes
 *   once it is clearly horizontal ([GestureClassify]) — a mostly-
 *   vertical gesture is handed to the parent ScrollView and never
 *   touches the frequency. Pinch zoom stays; a horizontal drag
 *   still tunes.
 * - Tap on a spike (v1.5): a tap within ~14 px of an identified peak
 *   SNAPS the tune to the peak's exact frequency, so a finger slightly
 *   off a narrow spike still lands on it. Tapping empty space tunes to
 *   the exact tapped frequency, as before. A long-press on a spike is
 *   quick tune & zoom to that spike (same snap applies).
 * - Fine-tune: tap/drag moves the tuned frequency to that x position via
 *   [onTuneRequested]. The tuned marker follows the tuned frequency, and
 *   the view re-centres on it (via [ViewSpan.setView]) so fine-tuning can
 *   never walk the marker off-screen.
 * - Signal labels: chips along the bottom edge (max 4), showing frequency +
 *   service (or "Unknown") + modulation + strength. A null service is never
 *   replaced with a guess.
 *
 * Threading: [pushRow]/[setSignals] may be called from the DSP thread. Rows
 * are kept in a synchronized deque and drawn on the UI thread.
 */
class WaterfallView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    companion object {
        private const val COLS = 512
        private const val ROWS = 200
        private const val MAX_LABELS = 4
        /** A tap lifts within this (ms) — longer is a drag / long-press. */
        private const val TAP_MAX_DURATION_MS = 300L
    }

    /** Called when the user taps/drags the waterfall to retune. [Boolean]
     *  is true for a tap-jump (clean tap: re-centre if off-screen or
     *  near the edge) and false for a drag (tune without re-centring). */
    var onTuneRequested: ((Long, Boolean) -> Unit)? = null

    /**
     * Called when a tap is confirmed (not a drag, not the second tap of a
     * double-tap, not a long-press): the activity focuses the shared span
     * on [Long], the frequency that was tapped. Fired after the double-tap
     * timeout so a double-tap can cancel it. A long-press fires this
     * immediately instead (quick tune & zoom).
     */
    var onFocusRequested: ((Long) -> Unit)? = null

    /** Called on a double-tap: the activity resets the shared span to full span. */
    var onResetZoomRequested: (() -> Unit)? = null

    /** Tuned frequency in Hz; set by the activity. The marker follows it. */
    @Volatile var tunedFreqHz: Long = 0L

    /**
     * Shared span state with the spectrum analyzer. The activity assigns
     * the same [ViewSpan] instance to both views; the default is only so
     * the view works standalone.
     */
    var span: ViewSpan = ViewSpan()

    // Tap / drag / long-press tracking (v1.3 research refinements).
    // A tap counts only if the finger stays within the touch slop and
    // lifts within TAP_MAX_DURATION_MS; anything further/longer is a
    // drag (tune only, never a focus jump). v1.7: the tap tune is
    // DEFERRED to ACTION_UP — tuning on DOWN retuned even when the
    // gesture turned out to be a vertical scroll. A drag only tunes
    // once GestureClassify says it is clearly horizontal; a mostly-
    // vertical gesture is a scroll (handed to the parent ScrollView,
    // never tunes). The focus is scheduled on UP and confirmed after
    // the double-tap timeout, so a second tap in time can cancel it
    // and reset the zoom instead. A long-press (~500 ms, still within
    // the tap movement) is quick tune & zoom: it tunes + focuses
    // immediately.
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

    // Plot bounds from the last draw, for the re-centre chevron rect.
    private var plotTopF = 0f
    private var plotBottomF = 0f

    private val rows = ArrayDeque<IntArray>()
    private val rowsLock = Any()
    private val bitmap = Bitmap.createBitmap(COLS, ROWS, Bitmap.Config.ARGB_8888)
    private val flatPixels = IntArray(COLS * ROWS)

    @Volatile private var signals: List<SignalInfo> = emptyList()

    private val bgPaint = Paint().apply { color = Color.parseColor("#05080F") }
    private val bitmapPaint = Paint().apply { isFilterBitmap = true }
    private val markerPaint = Paint().apply {
        color = Color.parseColor("#FFD166")
        strokeWidth = 2f
    }
    private val tickPaint = Paint().apply {
        color = Color.parseColor("#5A7DB8")
        strokeWidth = 1f
    }
    private val axisPaint = Paint().apply {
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
    private val chipBgPaint = Paint().apply {
        color = Color.parseColor("#1B2B4A")
        style = Paint.Style.FILL
        isAntiAlias = true
    }
    private val chipBorderPaint = Paint().apply {
        color = Color.parseColor("#3A5A8C")
        style = Paint.Style.STROKE
        strokeWidth = 1f
        isAntiAlias = true
    }
    private val chipTextPaint = Paint().apply {
        color = Color.WHITE
        isAntiAlias = true
        textSize = sp(11f)
    }

    private val scaleDetector = ScaleGestureDetector(context, object :
        ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            // A pinch supersedes any pending tap focus / long-press.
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
            // v1.7: pinch is anchored on the TUNED frequency (ViewSpan
            // keeps it at the same on-screen position); the focal
            // point only sets the scale, it no longer pins the zoom.
            removeCallbacks(focusRunnable)
            span.pinchTo(detector.scaleFactor, tunedFreqHz)
            return true
        }
    })

    private fun sp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    /** Set the base span (full sample-rate span around [centerFreqHz]). */
    fun setView(centerFreqHz: Long, sampleRateHz: Int) {
        span.setView(centerFreqHz, sampleRateHz)
    }

    /** Push one new spectrum row (full-span magnitudes, dB). Any thread. */
    fun pushRow(db: FloatArray) {
        val row = IntArray(COLS)
        val per = maxOf(1, db.size / COLS)
        for (c in 0 until COLS) {
            var peak = -120f
            val start = c * per
            val end = min(db.size, start + per)
            for (i in start until end) {
                if (db[i] > peak) peak = db[i]
            }
            row[c] = colorForDb(peak)
        }
        synchronized(rowsLock) {
            rows.addFirst(row)
            while (rows.size > ROWS) rows.removeLast()
        }
        postInvalidate()
    }

    /** Replace the identified-signal list. Any thread. */
    fun setSignals(list: List<SignalInfo>) {
        signals = list.toList()
        postInvalidate()
    }

    /** Zoom in one step (x2), centered on the tuned frequency. */
    fun zoomIn() {
        span.zoomIn(tunedFreqHz)
    }

    /** Zoom out one step (/2); reaching 1x returns to the full span. */
    fun zoomOut() {
        span.zoomOut(tunedFreqHz)
    }

    /** Return to the full span (1x). */
    fun resetZoom() {
        span.resetZoom()
    }

    /** Current zoom factor (1x = full span). */
    fun zoomFactor(): Float = span.zoomFactor

    // ---- span math: delegated to the shared ViewSpan ----

    private fun viewSpanHz(): Long = span.viewSpanHz()

    private fun viewLowHz(): Long = span.viewLowHz()

    /** Pixel x for a frequency in the current view span. */
    private fun freqToX(freqHz: Long): Float = span.freqToX(freqHz, width)

    /** Frequency at pixel x in the current view span. */
    private fun xToFreq(x: Float): Long = span.xToFreq(x, width)

    // ---- touch: tap focuses + tunes, drag tunes, pinch zooms,
    //      long-press quick-tunes + zooms, chevron re-centres ----
    // v1.7: a vertical scroll never changes the frequency. The DOWN
    // does NOT tune and does NOT disallow parent interception — the
    // tap tune is deferred to a clean UP, and a drag only tunes once
    // GestureClassify says it is clearly horizontal. A mostly-
    // vertical gesture is handed to the parent ScrollView.

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (scaleDetector.isInProgress) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // A pending focus / long-press from an earlier tap is
                // superseded by this new gesture.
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
                // The re-centre chevron (shown when the tuned frequency is
                // off-screen) eats the tap: no tune, no focus, no long-press.
                chevronTap = chevronRect()?.contains(event.x, event.y) == true
                if (chevronTap) {
                    suppressFocus = false
                    return true
                }
                val isDoubleTap = now - lastTapUpTimeMs <= doubleTapTimeout &&
                    kotlin.math.hypot(event.x - lastTapX, event.y - lastTapY) <= doubleTapSlop
                suppressFocus = isDoubleTap
                // Capture the tapped frequency: this is the frequency a
                // clean tap (UP) or a long-press tunes to. v1.5: snap to
                // a nearby identified peak first, so a tap on a spike
                // tunes to the spike's exact frequency.
                tapFreqHz = SignalIdentifier.snapToPeak(
                    xToFreq(event.x), signals, viewLowHz(), viewSpanHz(), width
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
                            // Dragging off the chevron turns the gesture
                            // into a normal drag-tune.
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
                        // Tapped the re-centre chevron: hard-centre on the
                        // tuned frequency. Never counts toward double-tap.
                        if (!movedBeyondTap && liftedInTime) {
                            span.followTuned(tunedFreqHz, FollowRule.HARD_CENTRE)
                        }
                    } else if (!movedBeyondTap && !longPressFired && liftedInTime) {
                        // A clean tap: tune NOW (deferred from DOWN, so
                        // a scroll that started here never retuned),
                        // record it so a quick second tap counts as a
                        // double-tap, and schedule the focus after the
                        // double-tap timeout so a double-tap can cancel it.
                        tuneAtFreq(tapFreqHz, jump = true)
                        lastTapUpTimeMs = event.eventTime
                        lastTapX = event.x
                        lastTapY = event.y
                        if (!suppressFocus) {
                            postDelayed(focusRunnable, doubleTapTimeout.toLong())
                        }
                    } else {
                        // A drag, a scroll or a long-press is never the
                        // first half of a double-tap.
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
            onTuneRequested?.invoke(xToFreq(x), jump)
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
        if (dir == 0 || span.sampleRateHz <= 0 || width <= 0) return null
        val size = dp(56f)
        val cy = (plotTopF + plotBottomF) / 2f
        if (cy <= 0f) return null
        val left = if (dir < 0) 0f else width.toFloat() - size
        return RectF(left, cy - size / 2f, left + size, cy + size / 2f)
    }

    // ---- drawing ----

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val axisH = dp(20f)
        val plotTop = axisH

        // Visible signals first: the label strip grows to fit every chip
        // (M13), laid out in a horizontal flow that wraps to more rows.
        val span0 = viewSpanHz()
        val low0 = viewLowHz()
        val visible = if (span.sampleRateHz > 0 && span.baseCenterHz > 0) {
            signals.filter { it.freqHz in low0..(low0 + span0) }
                .sortedByDescending { it.strengthDb }
                .take(MAX_LABELS)
        } else emptyList()
        val pad = dp(6f)
        val chipH = dp(22f)
        val chipGap = dp(4f)
        // Measure each chip; elide a single over-wide chip instead of
        // overflowing the view (m5: the coerceIn upper bound can never go
        // below the lower bound now).
        val chips = visible.map { sig ->
            val service = sig.service ?: "Unknown"
            var text = "${fmtMhz(sig.freqHz)} $service · ${sig.modulation} · " +
                "${String.format(Locale.US, "%+.0f", sig.strengthDb)} dB"
            var tw = chipTextPaint.measureText(text)
            val maxW = (w - dp(8f) - pad * 2f).coerceAtLeast(0f)
            while (tw > maxW && text.length > 4) {
                text = text.dropLast(2) + "…"
                tw = chipTextPaint.measureText(text)
            }
            Pair(text, tw + pad * 2f)
        }
        var chipRows = 1
        if (chips.isNotEmpty()) {
            var x = dp(4f)
            for (c in chips) {
                if (x + c.second > w - dp(4f) && x > dp(4f)) {
                    chipRows++
                    x = dp(4f)
                }
                x += c.second + chipGap
            }
        }
        val labelH = if (chips.isEmpty()) dp(30f) else dp(4f) + chipRows * (chipH + dp(2f))
        val plotBottom = h - labelH
        plotTopF = plotTop
        plotBottomF = plotBottom
        if (plotBottom <= plotTop) return

        // Flatten the row deque (newest first) into the bitmap, top = newest.
        synchronized(rowsLock) {
            var idx = 0
            for (row in rows) {
                row.copyInto(flatPixels, idx * COLS)
                idx++
            }
            // Empty (not yet filled) rows stay black.
            for (r in idx until ROWS) {
                flatPixels.fill(Color.BLACK, r * COLS, (r + 1) * COLS)
            }
        }
        bitmap.setPixels(flatPixels, 0, COLS, 0, 0, COLS, ROWS)

        if (span.sampleRateHz > 0 && span.baseCenterHz > 0) {
            // Source window = current view span within the full-span bitmap.
            val baseLow = span.baseCenterHz - span.sampleRateHz / 2
            val spanHz = viewSpanHz()
            val x0 = ((viewLowHz() - baseLow).toFloat() / span.sampleRateHz.toFloat() * COLS)
                .coerceIn(0f, COLS - 1f).roundToInt()
            val x1 = (x0 + spanHz.toFloat() / span.sampleRateHz.toFloat() * COLS)
                .coerceIn((x0 + 1).toFloat(), COLS.toFloat()).roundToInt()
            val src = Rect(x0, 0, x1, ROWS)
            val dst = RectF(0f, plotTop, w, plotBottom)
            canvas.drawBitmap(bitmap, src, dst, bitmapPaint)

            // Frequency axis across the CURRENT view span (correct at any zoom).
            val low = viewLowHz()
            for (i in 0..4) {
                val f = low + spanHz * i / 4
                val x = w * i / 4f
                canvas.drawText(fmtMhz(f), x + if (i == 0) 2f else -14f, dp(14f), axisPaint)
            }

            // Tuned-frequency marker (follows the tuned frequency).
            val tx = freqToX(tunedFreqHz)
            if (tx in 0f..w) {
                canvas.drawLine(tx, plotTop, tx, plotBottom, markerPaint)
                markerTextPaint.textAlign = Paint.Align.CENTER
                canvas.drawText(fmtMhz(tunedFreqHz), tx.coerceIn(30f, maxOf(30f, w - 30f)), dp(14f), markerTextPaint)
                markerTextPaint.textAlign = Paint.Align.LEFT
            }

            // Off-screen chevron: when the tuned frequency has left the
            // visible span (e.g. after pinch-zooming away from it), show a
            // tappable ◀ / ▶ at the edge it left through. Tapping it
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

            // Small ticks at the top of the plot for each identified signal.
            for (sig in visible) {
                val sx = freqToX(sig.freqHz)
                if (sx in 0f..w) {
                    canvas.drawLine(sx, plotTop, sx, plotTop + dp(6f), markerPaint)
                }
            }

            // Signal-ID chips along the bottom, in a horizontal flow that
            // wraps: all MAX_LABELS signals get a label (M13).
            var chipX = dp(4f)
            var chipY = plotBottom + dp(4f)
            for (chip in chips) {
                if (chipX + chip.second > w - dp(4f) && chipX > dp(4f)) {
                    chipX = dp(4f)
                    chipY += chipH + dp(2f)
                }
                val rect = RectF(chipX, chipY, chipX + chip.second, chipY + chipH)
                canvas.drawRoundRect(rect, dp(5f), dp(5f), chipBgPaint)
                canvas.drawRoundRect(rect, dp(5f), dp(5f), chipBorderPaint)
                canvas.drawText(chip.first, chipX + pad, chipY + chipH - dp(7f), chipTextPaint)
                chipX += chip.second + chipGap
            }
        } else {
            axisPaint.textAlign = Paint.Align.CENTER
            canvas.drawText("Waterfall — waiting for IQ data", w / 2f, (plotTop + plotBottom) / 2f, axisPaint)
            axisPaint.textAlign = Paint.Align.LEFT
        }
    }

    // ---- color mapping: dB -> heat color ----

    // Gradient stops: (t, color) with t = 0 at -110 dB, 1 at -20 dB.
    private val stops = arrayOf(
        0.00f to Color.BLACK,
        0.15f to Color.parseColor("#000080"),
        0.35f to Color.parseColor("#0000FF"),
        0.50f to Color.parseColor("#00BFFF"),
        0.65f to Color.parseColor("#00C853"),
        0.80f to Color.parseColor("#FFEB3B"),
        0.92f to Color.parseColor("#FF9800"),
        1.00f to Color.parseColor("#FF1744")
    )

    private fun colorForDb(db: Float): Int {
        val t = ((db + 110f) / 90f).coerceIn(0f, 1f)
        var lo = stops[0]
        var hi = stops[stops.size - 1]
        for (i in 0 until stops.size - 1) {
            if (t >= stops[i].first && t <= stops[i + 1].first) {
                lo = stops[i]
                hi = stops[i + 1]
                break
            }
        }
        val span = (hi.first - lo.first).coerceAtLeast(0.0001f)
        val f = ((t - lo.first) / span).coerceIn(0f, 1f)
        return Color.rgb(
            lerp(Color.red(lo.second), Color.red(hi.second), f),
            lerp(Color.green(lo.second), Color.green(hi.second), f),
            lerp(Color.blue(lo.second), Color.blue(hi.second), f)
        )
    }

    private fun lerp(a: Int, b: Int, f: Float): Int = (a + (b - a) * f).roundToInt()

    private fun fmtMhz(hz: Long): String = String.format(Locale.US, "%.3f", hz / 1_000_000.0)
}
