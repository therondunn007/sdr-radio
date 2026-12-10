package com.therondunn007.sdr

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Side list next to the radar: every aircraft, nearest first (the order
 * given — the tracker sorts nearest first). Each row shows callsign
 * (or ICAO when no callsign has been received yet), altitude and
 * distance. Tapping a row calls [onRowTapped]; the activity uses that
 * to open the same detail view as a radar tap and to centre/highlight
 * the target on the radar.
 *
 * Row views are created once and reused across updates — the list is
 * not rebuilt from scratch on every refresh.
 */
class AircraftListView(context: Context) : LinearLayout(context) {

    var onRowTapped: ((Aircraft) -> Unit)? = null

    private val density = context.resources.displayMetrics.density
    private val rows = ArrayList<Row>()

    /** v1.2: ICAO of the row selected by a list tap (persistent until
     * another row is picked or empty radar space is tapped). */
    private var selectedIcao: String? = null

    /** v1.2: mark one row selected (amber-tinted, like the radar highlight). */
    fun setSelectedIcao(icao: String?) {
        selectedIcao = icao
        for (row in rows) {
            val a = row.root.tag as? Aircraft
            row.root.setBackgroundColor(
                if (a != null && a.icao == icao) Color.rgb(0x3A, 0x2E, 0x00)
                else Color.TRANSPARENT
            )
        }
    }

    private class Row(val root: LinearLayout, val callsign: TextView, val alt: TextView, val dist: TextView)

    init {
        orientation = VERTICAL
    }

    fun setAircraft(list: List<Aircraft>, centerLat: Double, centerLon: Double) {
        for (i in list.indices) {
            val row = if (i < rows.size) rows[i] else createRow().also {
                rows.add(it)
                addView(it.root)
            }
            bindRow(row, list[i], centerLat, centerLon)
            row.root.visibility = View.VISIBLE
        }
        for (i in list.size until rows.size) {
            rows[i].root.visibility = View.GONE
        }
    }

    private fun createRow(): Row {
        val root = LinearLayout(context).apply {
            orientation = VERTICAL
            // 12 dp padding top + bottom, plus a 48 dp minimum height,
            // so every row is at least a 48 dp touch target.
            setPadding(0, (12 * density).toInt(), 0, (12 * density).toInt())
            minimumHeight = (48 * density).toInt()
        }
        val content = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val callsign = TextView(context).apply {
            textSize = 15f
            setTextColor(Color.rgb(0xE8, 0xF1, 0xF8))
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        val alt = TextView(context).apply {
            textSize = 13f
            setTextColor(Color.rgb(0x9A, 0xB3, 0xC7))
            gravity = Gravity.END
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = (12 * density).toInt()
            }
        }
        val dist = TextView(context).apply {
            textSize = 13f
            setTextColor(Color.rgb(0x9A, 0xB3, 0xC7))
            gravity = Gravity.END
            layoutParams = LayoutParams((64 * density).toInt(), LayoutParams.WRAP_CONTENT)
        }
        content.addView(callsign)
        content.addView(alt)
        content.addView(dist)
        val divider = View(context).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, 1).apply {
                topMargin = (6 * density).toInt()
            }
            setBackgroundColor(Color.rgb(0x22, 0x30, 0x3F))
        }
        root.addView(content)
        root.addView(divider)
        root.isClickable = true
        root.setOnClickListener {
            val aircraft = it.tag as? Aircraft ?: return@setOnClickListener
            onRowTapped?.invoke(aircraft)
        }
        return Row(root, callsign, alt, dist)
    }

    private fun bindRow(row: Row, a: Aircraft, centerLat: Double, centerLon: Double) {
        row.root.tag = a
        // v1.2: rows are reused across refreshes, so the selection
        // background must be set on every bind, not just on tap.
        row.root.setBackgroundColor(
            if (a.icao == selectedIcao) Color.rgb(0x3A, 0x2E, 0x00)
            else Color.TRANSPARENT
        )
        row.callsign.text = a.callsign ?: a.icao
        row.alt.text = a.altFt?.let { "%,d ft".format(Locale.US, it) } ?: "—"
        val lat = a.lat
        val lon = a.lon
        val dist = if (lat != null && lon != null) {
            haversineNm(centerLat, centerLon, lat, lon)
        } else {
            null
        }
        row.dist.text = dist?.let { "%.1f nm".format(Locale.US, it) } ?: "—"
    }
}
