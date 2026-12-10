package com.therondunn007.sdr

/**
 * Signal identification from a spectrum: finds peaks standing out above
 * the noise floor and labels them from a built-in allocation table.
 * Unknown signals are reported with service = null and modulation
 * UNKNOWN — never guessed.
 *
 * Bin mapping (must match [Dsp.fftMagnitudesDb]): [magnitudesDb] covers
 * the full sample-rate span, bin 0 is center - sampleRate/2, bin width is
 * sampleRate / magnitudesDb.size, and the center frequency of bin i is
 *   center - sampleRate/2 + (i + 0.5) * sampleRate / magnitudesDb.size.
 */
object SignalIdentifier {

    /** One allocation-table row: [lowHz]..[highHz] inclusive. */
    private data class Allocation(
        val lowHz: Long,
        val highHz: Long,
        val service: String,
        val isAm: Boolean = false
    )

    private val ALLOCATIONS = listOf(
        Allocation(500_000L, 1_700_000L, "AM broadcast", isAm = true),
        Allocation(3_000_000L, 30_000_000L, "Shortwave", isAm = true),
        Allocation(88_000_000L, 108_000_000L, "FM broadcast"),
        Allocation(118_000_000L, 137_000_000L, "Airband (AM)", isAm = true),
        Allocation(144_000_000L, 148_000_000L, "2m ham"),
        Allocation(156_000_000L, 157_500_000L, "Marine VHF"),
        Allocation(162_400_000L, 162_550_000L, "NOAA weather"),
        Allocation(225_000_000L, 400_000_000L, "Military airband"),
        Allocation(420_000_000L, 450_000_000L, "70cm ham"),
        // Point allocations: 978 and 1090 MHz, treated as +/-500 kHz.
        Allocation(977_500_000L, 978_500_000L, "UAT"),
        Allocation(1_089_500_000L, 1_090_500_000L, "ADS-B")
    )

    /** Peak-pick threshold above the noise floor. */
    const val PEAK_THRESHOLD_DB = 10f

    /**
     * Snap radius for tap-to-tune on a spike (v1.5): a tap within this
     * many pixels of an identified peak tunes to the peak's exact
     * frequency instead of the raw tapped frequency, so a fat finger
     * slightly off a narrow spike still lands on it.
     */
    const val SNAP_RADIUS_PX = 14f

    /**
     * Snap a tapped frequency to the nearest identified peak (v1.5).
     * Pure — the JVM suite tests it. [signals] is the thresholded list
     * from [identify] (peaks only, never noise), so a snap only ever
     * lands on a real signal. The window is [SNAP_RADIUS_PX] converted
     * to Hz at the current zoom ([viewSpanHz] across [viewWidthPx]).
     * Returns [tappedHz] unchanged when no peak is within the window,
     * when there are no signals, or when the view geometry is invalid
     * — tapping empty space keeps the exact tapped frequency.
     */
    fun snapToPeak(
        tappedHz: Long,
        signals: List<SignalInfo>,
        viewLowHz: Long,
        viewSpanHz: Long,
        viewWidthPx: Int,
        snapRadiusPx: Float = SNAP_RADIUS_PX
    ): Long {
        if (signals.isEmpty() || viewWidthPx <= 0 || viewSpanHz <= 0) return tappedHz
        val hzPerPx = viewSpanHz.toDouble() / viewWidthPx.toDouble()
        val radiusHz = (snapRadiusPx.toDouble() * hzPerPx).toLong()
        var best: SignalInfo? = null
        var bestDist = Long.MAX_VALUE
        for (sig in signals) {
            val d = kotlin.math.abs(sig.freqHz - tappedHz)
            if (d < bestDist) {
                bestDist = d
                best = sig
            }
        }
        val peak = best ?: return tappedHz
        return if (bestDist <= radiusHz) peak.freqHz else tappedHz
    }

    /** Bandwidth is measured at this many dB below the peak. */
    const val BANDWIDTH_DROP_DB = 6f

    const val MAX_RESULTS = 4

    /**
     * Find signals in [magnitudesDb]. Noise floor = median of all bins.
     * A peak is a run of adjacent bins above floor + 10 dB. Bandwidth is
     * the width of the run around the peak that stays within 6 dB of the
     * peak. Returns at most the 4 strongest, sorted by strength desc.
     * [SignalInfo.strengthDb] is dB above the measured noise floor.
     */
    fun identify(
        magnitudesDb: FloatArray,
        centerFreqHz: Long,
        sampleRateHz: Int
    ): List<SignalInfo> {
        if (magnitudesDb.isEmpty() || sampleRateHz <= 0) return emptyList()
        val binCount = magnitudesDb.size
        val binWidthHz = sampleRateHz.toDouble() / binCount

        // Noise floor = median (robust against a few strong signals).
        val sorted = magnitudesDb.copyOf()
        sorted.sort()
        val floor = sorted[binCount / 2]
        val threshold = floor + PEAK_THRESHOLD_DB

        fun binFreqHz(bin: Int): Long =
            (centerFreqHz - sampleRateHz / 2.0 +
                (bin + 0.5) * binWidthHz).toLong()

        val found = ArrayList<SignalInfo>()
        var i = 0
        while (i < binCount) {
            if (magnitudesDb[i] <= threshold) {
                i++
                continue
            }
            // One cluster: contiguous bins above threshold.
            var clusterEnd = i
            var peakBin = i
            while (clusterEnd < binCount && magnitudesDb[clusterEnd] > threshold) {
                if (magnitudesDb[clusterEnd] > magnitudesDb[peakBin]) {
                    peakBin = clusterEnd
                }
                clusterEnd++
            }
            val peakMag = magnitudesDb[peakBin]
            // Bandwidth: contiguous width around the peak staying within
            // 6 dB of it.
            val edge = peakMag - BANDWIDTH_DROP_DB
            var left = peakBin
            while (left > i && magnitudesDb[left - 1] >= edge) left--
            var right = peakBin
            while (right + 1 < clusterEnd && magnitudesDb[right + 1] >= edge) right++
            val bandwidthHz = ((right - left + 1) * binWidthHz).toInt()

            val freqHz = binFreqHz(peakBin)
            val allocation = ALLOCATIONS.firstOrNull { freqHz in it.lowHz..it.highHz }
            val service = allocation?.service
            val modulation = when {
                service == "UAT" || service == "ADS-B" -> Modulation.DIGITAL
                freqHz in 88_000_000L..108_000_000L && bandwidthHz > 100_000 ->
                    Modulation.FM
                allocation?.isAm == true && bandwidthHz < 100_000 ->
                    Modulation.AM
                else -> Modulation.UNKNOWN
            }
            found.add(
                SignalInfo(
                    freqHz = freqHz,
                    strengthDb = peakMag - floor,
                    service = service,
                    modulation = modulation,
                    bandwidthHz = bandwidthHz
                )
            )
            i = clusterEnd
        }
        found.sortByDescending { it.strengthDb }
        return if (found.size > MAX_RESULTS) found.subList(0, MAX_RESULTS) else found
    }
}
