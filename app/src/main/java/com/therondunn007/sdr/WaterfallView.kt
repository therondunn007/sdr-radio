package com.therondunn007.sdr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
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
 * - Zoom: pinch (ScaleGestureDetector) or [zoomIn]/[zoomOut] (1x–16x).
 *   Zooming re-centers on the pinch focal point, or on the tuned frequency
 *   for the buttons. Zooming out to 1x returns to the full span.
 * - Fine-tune: tap/drag moves the tuned frequency to that x position via
 *   [onTuneRequested]. The tuned marker follows the tuned frequency.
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
        private const val MIN_ZOOM = 1f
        private const val MAX_ZOOM = 16f
    }

    /** Called when the user taps/drags the waterfall to retune. */
    var onTuneRequested: ((Long) -> Unit)? = null

    /** Tuned frequency in Hz; set by the activity. The marker follows it. */
    @Volatile var tunedFreqHz: Long = 0L

    // View-span state. All of these are read on the draw thread and written
    // from the UI thread (setView / zoom / pinch); volatile keeps them
    // coherent without a lock.
    @Volatile private var baseCenterHz: Long = 0L
    @Volatile private var sampleRateHz: Int = 0
    @Volatile private var zoomFactor: Float = 1f
    @Volatile private var zoomCenterHz: Long = 0L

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
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean = true

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (sampleRateHz <= 0 || width <= 0) return true
            val newFactor = (zoomFactor * detector.scaleFactor)
                .coerceIn(MIN_ZOOM, MAX_ZOOM)
            // M12: keep the pinch focal point pinned to the same frequency.
            // The focal frequency is measured on the OLD span; the new
            // centre is computed with the NEW span, then clamped.
            val focalFreq = xToFreq(detector.focusX)
            val newSpanHz = (sampleRateHz / newFactor).toLong().coerceAtLeast(1L)
            zoomFactor = newFactor
            zoomCenterHz = if (newFactor <= MIN_ZOOM) baseCenterHz else
                focalFreq + ((0.5f - detector.focusX / width.toFloat()) * newSpanHz.toFloat()).toLong()
            clampZoomCenter()
            invalidate()
            return true
        }
    })

    private fun sp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    /** Set the base span (full sample-rate span around [centerFreqHz]). */
    fun setView(centerFreqHz: Long, sampleRateHz: Int) {
        baseCenterHz = centerFreqHz
        this.sampleRateHz = sampleRateHz
        // Retuning follows the tuned frequency so the marker stays visible
        // even while zoomed in.
        zoomCenterHz = centerFreqHz
        clampZoomCenter()
        invalidate()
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
        if (sampleRateHz <= 0) return
        zoomFactor = min(MAX_ZOOM, zoomFactor * 2f)
        zoomCenterHz = tunedFreqHz
        clampZoomCenter()
        invalidate()
    }

    /** Zoom out one step (/2); reaching 1x returns to the full span. */
    fun zoomOut() {
        if (sampleRateHz <= 0) return
        zoomFactor = (zoomFactor / 2f).coerceAtLeast(MIN_ZOOM)
        if (zoomFactor <= MIN_ZOOM) zoomCenterHz = baseCenterHz
        clampZoomCenter()
        invalidate()
    }

    /** Return to the full span (1x). */
    fun resetZoom() {
        zoomFactor = MIN_ZOOM
        zoomCenterHz = baseCenterHz
        invalidate()
    }

    /** Current zoom factor (1x = full span). */
    fun zoomFactor(): Float = zoomFactor

    // ---- span math: everything is derived from the current view span ----

    private fun viewSpanHz(): Long =
        if (sampleRateHz <= 0) 0L else (sampleRateHz / zoomFactor).toLong().coerceAtLeast(1L)

    private fun viewLowHz(): Long = zoomCenterHz - viewSpanHz() / 2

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
    private fun freqToX(freqHz: Long): Float {
        val span = viewSpanHz()
        if (span <= 0L || width <= 0) return -1f
        return (freqHz - viewLowHz()).toFloat() / span.toFloat() * width.toFloat()
    }

    /** Frequency at pixel x in the current view span. */
    private fun xToFreq(x: Float): Long {
        val span = viewSpanHz()
        if (span <= 0L || width <= 0) return baseCenterHz
        return viewLowHz() + (x / width.toFloat() * span).toLong()
    }

    // ---- touch: tap/drag tunes, pinch zooms ----

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (scaleDetector.isInProgress) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                tuneAt(event.x)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                tuneAt(event.x)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun tuneAt(x: Float) {
        if (sampleRateHz > 0 && width > 0) {
            onTuneRequested?.invoke(xToFreq(x))
        }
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
        val visible = if (sampleRateHz > 0 && baseCenterHz > 0) {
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

        if (sampleRateHz > 0 && baseCenterHz > 0) {
            // Source window = current view span within the full-span bitmap.
            val baseLow = baseCenterHz - sampleRateHz / 2
            val span = viewSpanHz()
            val x0 = ((viewLowHz() - baseLow).toFloat() / sampleRateHz.toFloat() * COLS)
                .coerceIn(0f, COLS - 1f).roundToInt()
            val x1 = (x0 + span.toFloat() / sampleRateHz.toFloat() * COLS)
                .coerceIn((x0 + 1).toFloat(), COLS.toFloat()).roundToInt()
            val src = Rect(x0, 0, x1, ROWS)
            val dst = RectF(0f, plotTop, w, plotBottom)
            canvas.drawBitmap(bitmap, src, dst, bitmapPaint)

            // Frequency axis across the CURRENT view span (correct at any zoom).
            val low = viewLowHz()
            for (i in 0..4) {
                val f = low + span * i / 4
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
