package com.therondunn007.sdr

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import java.util.Locale
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Radar-type ADS-B display: dark background, range rings, north-up.
 * Aircraft are small triangles rotated to heading (a diamond with a
 * heading tick when no heading is known yet). The highlighted aircraft
 * (tapped in the list, or tapped here) is drawn larger with its
 * callsign label. Tapping a marker calls [onAircraftTapped].
 *
 * The radar is normally centred on the tracker's centre (phone GPS or
 * home), but [setCenterOverride] re-centres it on one aircraft (used
 * when a list row is tapped); [clearCenterOverride] goes back to the
 * tracker centre. Redraws happen only when data or state changes.
 */
class RadarView(context: Context) : View(context) {

    /** Displayed range in nautical miles (outermost ring). */
    var rangeNm: Double = 50.0
        set(value) {
            field = value
            invalidate()
        }

    var onAircraftTapped: ((Aircraft) -> Unit)? = null

    /** v1.2: invoked when the user taps radar space with no aircraft in it. */
    var onEmptySpaceTapped: (() -> Unit)? = null

    private var aircraft: List<Aircraft> = emptyList()
    private var centerLat: Double = SdrConfig.HOME_LAT
    private var centerLon: Double = SdrConfig.HOME_LON
    private var centerOverride: Pair<Double, Double>? = null
    private var highlightedIcao: String? = null

    /** Screen positions of the markers drawn last, for tap hit-testing. */
    private val markers = ArrayList<Marker>()
    private data class Marker(val x: Float, val y: Float, val aircraft: Aircraft)

    private val density = context.resources.displayMetrics.density

    private val bgPaint = Paint().apply { color = Color.rgb(0x0A, 0x10, 0x18) }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0x2A, 0x3B, 0x4D)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0x3A, 0x4A, 0x5A)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0x7A, 0x8F, 0xA3)
        textSize = 12f * density
    }
    private val northPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0x9A, 0xB3, 0xC7)
        textSize = 13f * density
        isFakeBoldText = true
    }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0x7F, 0xD4, 0xFF)
        style = Paint.Style.FILL
    }
    private val markerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0x0A, 0x10, 0x18)
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0xFF, 0xC1, 0x07)
        style = Paint.Style.FILL
    }
    private val highlightLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0xFF, 0xC1, 0x07)
        textSize = 13f * density
        isFakeBoldText = true
    }
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0x7F, 0xD4, 0xFF)
        alpha = 110 // faint so the trail sits under the markers
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }

    fun setAircraft(list: List<Aircraft>, centerLat: Double, centerLon: Double, rangeNm: Double) {
        aircraft = list
        this.centerLat = centerLat
        this.centerLon = centerLon
        this.rangeNm = rangeNm
        invalidate()
    }

    /** Re-centre the radar on one aircraft (list-row tap). */
    fun setCenterOverride(lat: Double, lon: Double) {
        centerOverride = Pair(lat, lon)
        invalidate()
    }

    /** Back to the tracker centre. */
    fun clearCenterOverride() {
        centerOverride = null
        invalidate()
    }

    fun highlight(icao: String?) {
        highlightedIcao = icao
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        val cx = w / 2f
        val cy = h / 2f
        val radius = (minOf(w, h) / 2f) - 8f * density
        if (radius <= 0f) return

        // 4 range rings with nm labels.
        for (i in 1..4) {
            val r = radius * i / 4f
            canvas.drawCircle(cx, cy, r, ringPaint)
            val label = "%.0f nm".format(Locale.US, rangeNm * i / 4.0)
            canvas.drawText(label, cx + 4f * density, cy - r + 14f * density, labelPaint)
        }
        // Centre cross + north marker.
        val tick = 8f * density
        canvas.drawLine(cx - tick, cy, cx + tick, cy, crossPaint)
        canvas.drawLine(cx, cy - tick, cx, cy + tick, crossPaint)
        canvas.drawText("N", cx - 5f * density, cy - radius + 14f * density, northPaint)

        val (cLat, cLon) = centerOverride ?: Pair(centerLat, centerLon)
        val scale = radius / rangeNm.toFloat() // px per nm
        val cosLat = cos(Math.toRadians(cLat))
        // Position trails: one polyline per aircraft, using the same
        // centre/scale math as the markers below. A segment is drawn
        // only between two consecutive fixes that are both inside the
        // displayed range, so a trail never streaks across the scope
        // when the aircraft flies out of range.
        for (a in aircraft) {
            val trail = a.trail
            if (trail.size < 2) continue
            val path = Path()
            var penDown = false
            for ((tLat, tLon) in trail) {
                val eastNm = (tLon - cLon) * 60.0 * cosLat
                val northNm = (tLat - cLat) * 60.0
                if (hypot(eastNm, northNm) > rangeNm) {
                    penDown = false
                    continue
                }
                val x = cx + (eastNm * scale).toFloat()
                val y = cy - (northNm * scale).toFloat()
                if (penDown) path.lineTo(x, y) else path.moveTo(x, y)
                penDown = true
            }
            canvas.drawPath(path, trailPaint)
        }
        markers.clear()
        for (a in aircraft) {
            val lat = a.lat ?: continue
            val lon = a.lon ?: continue
            val eastNm = (lon - cLon) * 60.0 * cosLat
            val northNm = (lat - cLat) * 60.0
            val distNm = hypot(eastNm, northNm)
            if (distNm > rangeNm) continue // outside the displayed range
            val x = cx + (eastNm * scale).toFloat()
            val y = cy - (northNm * scale).toFloat()
            markers.add(Marker(x, y, a))
            drawMarker(canvas, x, y, a)
        }
    }

    private fun drawMarker(canvas: Canvas, x: Float, y: Float, a: Aircraft) {
        val highlighted = a.icao == highlightedIcao
        val size = (if (highlighted) 13f else 9f) * density
        val paint = if (highlighted) highlightPaint else markerPaint
        val heading = a.headingDeg
        val path = Path()
        if (heading != null) {
            // Triangle pointing along the heading (0 deg = north = up).
            val rad = Math.toRadians(heading)
            val dx = sin(rad).toFloat()
            val dy = -cos(rad).toFloat()
            val px = -dy // perpendicular
            val py = dx
            path.moveTo(x + dx * size, y + dy * size)
            path.lineTo(x - dx * size * 0.7f + px * size * 0.7f, y - dy * size * 0.7f + py * size * 0.7f)
            path.lineTo(x - dx * size * 0.7f - px * size * 0.7f, y - dy * size * 0.7f - py * size * 0.7f)
            path.close()
        } else {
            // Diamond + a small north tick when no heading is known yet.
            path.moveTo(x, y - size)
            path.lineTo(x + size * 0.7f, y)
            path.lineTo(x, y + size)
            path.lineTo(x - size * 0.7f, y)
            path.close()
        }
        canvas.drawPath(path, paint)
        canvas.drawPath(path, markerStrokePaint)
        if (heading == null) {
            canvas.drawLine(x, y - size, x, y - size * 1.6f, paint)
        }
        if (highlighted) {
            val label = a.callsign ?: a.icao
            canvas.drawText(label, x + size + 4f * density, y + 5f * density, highlightLabelPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP) {
            val slop = 48f * density // generous touch target
            var best: Marker? = null
            var bestDist = Float.MAX_VALUE
            for (m in markers) {
                val d = hypot((event.x - m.x).toDouble(), (event.y - m.y).toDouble()).toFloat()
                if (d < bestDist) {
                    bestDist = d
                    best = m
                }
            }
            if (best != null && bestDist <= slop) {
                onAircraftTapped?.invoke(best.aircraft)
                return true
            }
            // v1.2: a tap on empty radar space clears the persistent
            // selection (the activity's onEmptySpaceTapped clears the
            // highlight, the centre override and the list selection).
            onEmptySpaceTapped?.invoke()
            return true
        }
        // Return true on DOWN so we receive the matching UP.
        return event.action == MotionEvent.ACTION_DOWN || super.onTouchEvent(event)
    }
}
