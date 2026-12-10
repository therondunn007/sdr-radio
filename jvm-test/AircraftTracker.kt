package com.therondunn007.sdr

import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Keeps the live set of aircraft seen via ADS-B, keyed by ICAO address.
 * Merges fields across frames (callsign, position, altitude, velocity,
 * squawk arrive in separate messages), keeps a short position trail per
 * aircraft, and sorts nearest-first from the radar centre.
 *
 * All distances are great-circle (haversine) nautical miles from the
 * centre; bearings are initial bearings, degrees clockwise from north.
 * Nothing is ever invented: fields not yet received stay null and are
 * shown as "—" by [aircraftDetailText].
 *
 * THREADING: the tracker is touched from three threads — the ADS-B
 * decode loop ([onFrame]), the demo thread ([onFrame] + [prune]) and
 * the UI thread ([aircraft], [prune], detail). Every method below
 * takes [lock], and [aircraft] hands out snapshot copies (fields plus
 * a copy of the trail), so a reader can never see a latitude from one
 * fix paired with a longitude from the next. Callers must use the
 * snapshots from [aircraft] — never hold on to the live objects.
 */
class AircraftTracker(var centerLat: Double, var centerLon: Double) {

    /** Single lock guarding [byIcao] and every mutable Aircraft field. */
    private val lock = Any()

    private val byIcao = LinkedHashMap<String, Aircraft>()

    /** Merge one decoded frame into the aircraft with that ICAO. */
    fun onFrame(f: AdsbDecoder.AdsbFrame) {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val a = byIcao.getOrPut(f.icao) { Aircraft(icao = f.icao, lastSeenMs = now) }
            f.callsign?.let { a.callsign = it }
            if (f.lat != null && f.lon != null) {
                val last = a.trail.lastOrNull()
                if (last == null ||
                    haversineNm(last.first, last.second, f.lat, f.lon) > TRAIL_MIN_MOVE_NM
                ) {
                    a.trail.add(Pair(f.lat, f.lon))
                    if (a.trail.size > MAX_TRAIL_POINTS) a.trail.removeAt(0)
                }
                a.lat = f.lat
                a.lon = f.lon
            }
            f.altitudeFt?.let { a.altFt = it }
            f.speedKts?.let { a.speedKts = it }
            f.headingDeg?.let { a.headingDeg = it }
            f.verticalRateFpm?.let { a.verticalRateFpm = it }
            f.squawk?.let { a.squawk = it }
            a.lastSeenMs = now
        }
    }

    /**
     * All aircraft, nearest first (no position sorts last). Returns
     * snapshot copies taken under [lock] — the UI thread may read
     * their fields freely; the live objects keep changing underneath.
     */
    fun aircraft(): List<Aircraft> =
        synchronized(lock) {
            byIcao.values
                .map { it.copy(trail = it.trail.toMutableList()) }
                .sortedWith(compareBy { distanceNmLocked(it) ?: Double.MAX_VALUE })
        }

    /** Drop aircraft not heard from in more than 60 seconds. */
    fun prune(nowMs: Long) {
        synchronized(lock) {
            byIcao.values.removeAll { nowMs - it.lastSeenMs > PRUNE_AFTER_MS }
        }
    }

    fun setCenter(lat: Double, lon: Double) {
        synchronized(lock) {
            centerLat = lat
            centerLon = lon
        }
    }

    /** Distance from the centre in nautical miles, null with no position. */
    fun distanceNm(a: Aircraft): Double? = synchronized(lock) { distanceNmLocked(a) }

    /** Initial bearing from the centre in degrees (0-360), null with no position. */
    fun bearingDeg(a: Aircraft): Double? = synchronized(lock) { bearingDegLocked(a) }

    private fun distanceNmLocked(a: Aircraft): Double? {
        val lat = a.lat ?: return null
        val lon = a.lon ?: return null
        return haversineNm(centerLat, centerLon, lat, lon)
    }

    private fun bearingDegLocked(a: Aircraft): Double? {
        val lat = a.lat ?: return null
        val lon = a.lon ?: return null
        val lat1 = Math.toRadians(centerLat)
        val lat2 = Math.toRadians(lat)
        val dLon = Math.toRadians(lon - centerLon)
        val y = sin(dLon) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    /**
     * Estimated ATC frequency for this aircraft from its position and
     * altitude (bundled database, [AtcLookup]). Null when the aircraft
     * has no position or no estimate exists for it. Always an estimate —
     * never presented as certain.
     */
    fun atcEstimateFor(a: Aircraft): AtcLookup.AtcEstimate? =
        synchronized(lock) {
            val lat = a.lat ?: return@synchronized null
            val lon = a.lon ?: return@synchronized null
            AtcLookup.estimate(lat, lon, a.altFt)
        }

    companion object {
        const val PRUNE_AFTER_MS = 60_000L
        const val MAX_TRAIL_POINTS = 120
        /** New trail point only after the aircraft moved this far. */
        const val TRAIL_MIN_MOVE_NM = 0.05
    }
}

/** Haversine great-circle distance in nautical miles. */
fun haversineNm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val earthRadiusNm = 3440.065
    val dLat = Math.toRadians(lat2 - lat1)
    val dLon = Math.toRadians(lon2 - lon1)
    val a = sin(dLat / 2) * sin(dLat / 2) +
        cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
        sin(dLon / 2) * sin(dLon / 2)
    return 2.0 * earthRadiusNm * Math.asin(min(1.0, sqrt(a)))
}

private fun formatMhz(freqHz: Long): String {
    // 118950000 -> "118.95", 125175000 -> "125.175"
    val text = "%.3f".format(Locale.US, freqHz / 1_000_000.0)
    return text.trimEnd('0').trimEnd('.')
}

/**
 * Full detail text for one aircraft — every broadcast field on its own
 * line, plus distance/bearing from the given centre and the estimated
 * ATC frequency (clearly labelled as an estimate, with the bundled-data
 * date). Missing fields are shown as "—", never invented.
 *
 * [a] must be a snapshot from [AircraftTracker.aircraft] (or any
 * Aircraft no other thread mutates): the fields are copied to locals
 * up front so the detail view can never show a latitude from one fix
 * paired with a longitude from the next.
 */
fun aircraftDetailText(a: Aircraft, centerLat: Double, centerLon: Double): String {
    // Snapshot the mutable fields to locals first (smart-cast needs
    // locals, and a snapshot guarantees the pair stays consistent).
    val callsign = a.callsign
    val icao = a.icao
    val lat = a.lat
    val lon = a.lon
    val altFt = a.altFt
    val speedKts = a.speedKts
    val headingDeg = a.headingDeg
    val verticalRateFpm = a.verticalRateFpm
    val squawk = a.squawk
    val lastSeenMs = a.lastSeenMs
    val distance = if (lat != null && lon != null) {
        haversineNm(centerLat, centerLon, lat, lon)
    } else {
        null
    }
    val bearing = if (lat != null && lon != null) {
        val lat1 = Math.toRadians(centerLat)
        val lat2 = Math.toRadians(lat)
        val dLon = Math.toRadians(lon - centerLon)
        val y = sin(dLon) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
        (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    } else {
        null
    }
    val lastSeenSec = max(0L, (System.currentTimeMillis() - lastSeenMs) / 1000L)
    val sb = StringBuilder()
    sb.appendLine("Callsign: ${callsign ?: "—"}")
    sb.appendLine("ICAO: $icao")
    val pos = if (lat != null && lon != null) {
        "%.5f, %.5f".format(Locale.US, lat, lon)
    } else {
        "—"
    }
    sb.appendLine("Position: $pos")
    sb.appendLine("Altitude: ${altFt?.let { "%,d ft".format(Locale.US, it) } ?: "—"}")
    sb.appendLine(
        "Ground speed: ${speedKts?.let { "%.0f kt".format(Locale.US, it) } ?: "—"}"
    )
    sb.appendLine(
        "Heading: ${headingDeg?.let { "%.0f°".format(Locale.US, it) } ?: "—"}"
    )
    val vr = verticalRateFpm
    sb.appendLine(
        "Vertical rate: " + when {
            vr == null -> "—"
            vr == 0 -> "level"
            vr > 0 -> "+%,d fpm".format(Locale.US, vr)
            else -> "%,d fpm".format(Locale.US, vr)
        }
    )
    sb.appendLine("Squawk: ${squawk ?: "—"}")
    val distText = if (distance != null && bearing != null) {
        "%.1f nm, bearing %.0f°".format(Locale.US, distance, bearing)
    } else {
        "—"
    }
    sb.appendLine("Distance: $distText")
    sb.appendLine("Last seen: $lastSeenSec s ago")
    val atc = if (lat != null && lon != null) {
        AtcLookup.estimate(lat, lon, altFt)
    } else {
        null
    }
    if (atc != null) {
        sb.appendLine(
            "ATC (ESTIMATE): ${formatMhz(atc.freqHz)} MHz — ${atc.facility} " +
                "(${atc.kind}). The aircraft does not broadcast its frequency; " +
                "sectors split/combine and handoffs happen, so this is an estimate. " +
                "Data as of ${AtcLookup.DATA_AS_OF}."
        )
    } else {
        sb.appendLine("ATC: no estimate for this position")
    }
    return sb.toString().trimEnd()
}
