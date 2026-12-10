package com.therondunn007.sdr

/** Shared contracts between the driver/DSP, UI, and ADS-B modules.
 *  Do not change these signatures without coordinating all three owners. */

enum class Modulation { AM, FM, DIGITAL, UNKNOWN }

/** One signal found standing out above the noise floor. */
data class SignalInfo(
    val freqHz: Long,
    /** Peak level in dB above the measured noise floor. */
    val strengthDb: Float,
    /** Likely service from the built-in allocation table, or null = unknown. Never guess. */
    val service: String?,
    val modulation: Modulation,
    /** Estimated occupied bandwidth in Hz, 0 when it cannot be measured. */
    val bandwidthHz: Int
)

/** Interleaved unsigned 8-bit I/Q bytes from a sample source. */
interface IqSource {
    fun start(onSamples: (ByteArray, Int) -> Unit)
    fun stop()
}

data class Aircraft(
    val icao: String, // 24-bit hex, uppercase
    var callsign: String? = null,
    var lat: Double? = null,
    var lon: Double? = null,
    var altFt: Int? = null,
    var speedKts: Double? = null,
    var headingDeg: Double? = null,
    var verticalRateFpm: Int? = null,
    var squawk: String? = null,
    var lastSeenMs: Long = 0L,
    /** Recent lat/lon fixes, oldest first, for position trails. */
    val trail: MutableList<Pair<Double, Double>> = mutableListOf()
)

object SdrConfig {
    /** Theron's home (Panama City, FL) — default radar center when GPS is unavailable. */
    const val HOME_LAT = 30.2139
    const val HOME_LON = -85.6721
    const val RADIO_SAMPLE_RATE = 1024000
    /** Wide voice span (v1.3): 2.4 MSPS, the RTL-SDR's stable maximum. */
    const val RADIO_SAMPLE_RATE_WIDE = 2400000
    const val ADSB_SAMPLE_RATE = 2400000
    const val ADSB_FREQ_HZ = 1090000000L
    const val UAT_FREQ_HZ = 978000000L
}
