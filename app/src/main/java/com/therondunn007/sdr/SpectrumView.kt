package com.therondunn007.sdr

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import java.util.Locale

/**
 * Live spectrum display: filled magnitude plot over the tuned band, with a
 * frequency axis and a marker line at the tuned (center) frequency.
 *
 * Threading: [updateSpectrum] may be called from the DSP thread. It copies
 * the magnitudes and uses [postInvalidate], so no caller-side locking is
 * needed. All drawing happens on the UI thread.
 */
class SpectrumView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    // dB window shown vertically. FFT magnitudes from Dsp are dBFS-ish, so
    // -110 dB is the floor and -10 dB is near full scale.
    private val dbMin = -110f
    private val dbMax = -10f

    @Volatile private var mags: FloatArray? = null
    @Volatile private var centerHz: Long = 0L
    @Volatile private var sampleRateHz: Int = 0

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

    private fun sp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    /** Push a fresh FFT magnitude frame. Safe to call from any thread. */
    fun updateSpectrum(db: FloatArray, centerFreqHz: Long, sampleRateHz: Int) {
        mags = db.copyOf()
        centerHz = centerFreqHz
        this.sampleRateHz = sampleRateHz
        postInvalidate()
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
        if (data != null && data.size >= 2) {
            val path = Path()
            path.moveTo(0f, plotH)
            for (i in data.indices) {
                val x = i.toFloat() / (data.size - 1).toFloat() * w
                path.lineTo(x, dbToY(data[i], plotH))
            }
            path.lineTo(w, plotH)
            path.close()
            canvas.drawPath(path, fillPaint)
            // Trace the top edge of the fill.
            val trace = Path()
            for (i in data.indices) {
                val x = i.toFloat() / (data.size - 1).toFloat() * w
                val y = dbToY(data[i], plotH)
                if (i == 0) trace.moveTo(x, y) else trace.lineTo(x, y)
            }
            canvas.drawPath(trace, linePaint)
        } else {
            textPaint.textAlign = Paint.Align.CENTER
            canvas.drawText("No signal — waiting for IQ data", w / 2f, plotH / 2f, textPaint)
            textPaint.textAlign = Paint.Align.LEFT
        }

        // Frequency axis: 5 ticks across the full sample-rate span.
        if (sampleRateHz > 0 && centerHz > 0) {
            val low = centerHz - sampleRateHz / 2
            textPaint.textAlign = Paint.Align.LEFT
            for (i in 0..4) {
                val f = low + sampleRateHz.toLong() * i / 4
                val x = w * i / 4f
                canvas.drawText(fmtMhz(f), x + if (i == 0) 2f else -14f, h - dp(4f), textPaint)
            }
            // Tuned-frequency marker at the center of the span.
            val cx = w / 2f
            canvas.drawLine(cx, 0f, cx, plotH, markerPaint)
            markerTextPaint.textAlign = Paint.Align.CENTER
            canvas.drawText(fmtMhz(centerHz), cx, dp(12f), markerTextPaint)
            markerTextPaint.textAlign = Paint.Align.LEFT
        }
    }

    private fun dbToY(db: Float, plotH: Float): Float {
        val t = ((db - dbMin) / (dbMax - dbMin)).coerceIn(0f, 1f)
        return plotH - t * plotH
    }

    private fun fmtMhz(hz: Long): String =
        String.format(Locale.US, "%.3f", hz / 1_000_000.0)
}
