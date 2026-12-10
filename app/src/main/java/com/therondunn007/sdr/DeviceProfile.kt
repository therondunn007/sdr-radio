package com.therondunn007.sdr

import android.hardware.usb.UsbDevice

/**
 * Static description of one RTL-SDR dongle model.
 *
 * The app is tuned to Theron's exact kit: the RTL-SDR Blog V4L is the
 * supported, tested configuration. Anything else is treated as a generic /
 * basic dongle — it may work, but it is not the tested path and the UI
 * should say so.
 *
 * @property gainsDb Supported total-gain steps in **tenths of a dB** — the
 *   native unit of librtlsdr's gain tables (e.g. 496 means 49.6 dB). Kept in
 *   tenths rather than whole dB so [nearestGainStepTenths] can map a request
 *   to the exact supported step instead of a rounded one.
 * @property tcxoPpm Accuracy of the dongle's reference oscillator in ppm.
 *   The V4L has a 1 PPM TCXO, so its frequency error is minimal (about
 *   1 kHz at 1090 MHz) and it normally needs no PPM correction. Generic
 *   dongles have an ordinary crystal with unknown error; 0 here means
 *   "no TCXO spec — error unknown, calibrate with [RtlSdrDriver.setFrequencyCorrectionPpm]".
 */
data class DeviceProfile(
    val name: String,
    val vid: Int,
    val pid: Int,
    val tuner: String,
    val freqMinHz: Long,
    val freqMaxHz: Long,
    val gainsDb: IntArray,
    val supported: Boolean,
    val tcxoPpm: Int,
    /**
     * Which Blog V4-family variant this is. Only meaningful for PID
     * 0x2838: the original Blog V4 and the Blog V4L share that PID and
     * differ in front-end routing (3-band vs 2-band — see
     * [RtlSdrDriver.applyV4Band]), so the driver must know which one it
     * has. UNKNOWN for non-0x2838 dongles.
     */
    val blogV4Variant: BlogV4Variant = BlogV4Variant.UNKNOWN
) {
    /** Original Blog V4 vs Blog V4L — both share USB PID 0x2838. */
    enum class BlogV4Variant { V4, V4L, UNKNOWN }
    /** True when [hz] is inside this profile's tunable range (inclusive). */
    fun allowsFrequency(hz: Long): Boolean = hz in freqMinHz..freqMaxHz

    /**
     * Nearest supported total-gain step, in tenths of a dB, for a whole-dB
     * request. The request is clamped to the table's range first.
     */
    fun nearestGainStepTenths(db: Int): Int {
        if (gainsDb.isEmpty()) return 0
        val target = (db * 10).coerceIn(gainsDb.first(), gainsDb.last())
        var best = gainsDb[0]
        var bestDist = Int.MAX_VALUE
        for (step in gainsDb) {
            val dist = kotlin.math.abs(step - target)
            if (dist < bestDist) {
                bestDist = dist
                best = step
            }
        }
        return best
    }

    // IntArray needs content-based equality, otherwise two profiles built
    // from the same values would compare unequal.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DeviceProfile) return false
        return name == other.name && vid == other.vid && pid == other.pid &&
            tuner == other.tuner && freqMinHz == other.freqMinHz &&
            freqMaxHz == other.freqMaxHz && gainsDb.contentEquals(other.gainsDb) &&
            supported == other.supported && tcxoPpm == other.tcxoPpm &&
            blogV4Variant == other.blogV4Variant
    }

    override fun hashCode(): Int {
        var result = name.hashCode()
        result = 31 * result + vid
        result = 31 * result + pid
        result = 31 * result + tuner.hashCode()
        result = 31 * result + freqMinHz.hashCode()
        result = 31 * result + freqMaxHz.hashCode()
        result = 31 * result + gainsDb.contentHashCode()
        result = 31 * result + supported.hashCode()
        result = 31 * result + tcxoPpm
        result = 31 * result + blogV4Variant.hashCode()
        return result
    }

    companion object {
        const val VID_REALTEK = 0x0BDA
        const val PID_V4L = 0x2838
        const val PID_R820T2 = 0x2832

        /**
         * R82xx total-gain steps in tenths of a dB, from librtlsdr's
         * tuner_r82xx.c (the R820T/R828D family gain table, built from the
         * LNA + mixer step tables with the VGA pinned). The R828S in the V4L
         * uses the same table as the R828D — same tuner family, same
         * register map and gain architecture.
         */
        val R82XX_GAINS_TENTHS_DB = intArrayOf(
            0, 9, 14, 27, 37, 77, 87, 125, 144, 157, 166, 197, 207, 229, 254,
            280, 297, 328, 338, 364, 372, 386, 402, 421, 434, 439, 445, 480, 496
        )

        /**
         * Theron's kit dongle: RTL-SDR Blog V4L. R828S tuner, 500 kHz –
         * 1.766 GHz (HF via the built-in upconverter), 1 PPM TCXO.
         */
        val V4L = DeviceProfile(
            name = "RTL-SDR Blog V4L",
            vid = VID_REALTEK,
            pid = PID_V4L,
            tuner = "R828S",
            freqMinHz = 500_000L,
            freqMaxHz = 1_766_000_000L,
            gainsDb = R82XX_GAINS_TENTHS_DB,
            supported = true,
            tcxoPpm = 1,
            blogV4Variant = BlogV4Variant.V4L
        )

        /** Older R820T2 dongle (PID 0x2832): works, but generic / untested. */
        val R820T2_GENERIC = DeviceProfile(
            name = "RTL-SDR (R820T2, generic)",
            vid = VID_REALTEK,
            pid = PID_R820T2,
            tuner = "R820T2",
            freqMinHz = 24_000_000L,
            freqMaxHz = 1_766_000_000L,
            gainsDb = R82XX_GAINS_TENTHS_DB,
            supported = false,
            tcxoPpm = 0
        )

        /** Fallback for any other RTL2832U-based dongle. */
        fun genericFallback(vid: Int, pid: Int) = DeviceProfile(
            name = "RTL-SDR (generic, untested)",
            vid = vid,
            pid = pid,
            tuner = "R82xx (unknown)",
            freqMinHz = 24_000_000L,
            freqMaxHz = 1_766_000_000L,
            gainsDb = R82XX_GAINS_TENTHS_DB,
            supported = false,
            tcxoPpm = 0
        )

        /**
         * Profile for a plugged-in device. The V4/V4L distinction needs
         * the USB product string: both share PID 0x2838, and upstream
         * librtlsdr tells them apart with rtlsdr_check_dongle_model()
         * ("RTLSDRBlog", "Blog V4" vs "Blog V4L", tuner_r82xx.c
         * r82xx_set_freq()).
         */
        fun profileFor(device: UsbDevice): DeviceProfile =
            profileFor(device.vendorId, device.productId, device.productName)

        /** Profile for a VID/PID pair. Kept separate so it is JVM-testable. */
        fun profileFor(vid: Int, pid: Int): DeviceProfile =
            profileFor(vid, pid, null)

        /**
         * Profile for a VID/PID pair plus the USB product string.
         * [productName] is UsbDevice.productName ("Blog V4" or "Blog V4L"
         * on a 0x2838 dongle). Exact match only — "Blog V4" is a prefix
         * of "Blog V4L", so startsWith() would misclassify a V4L as a V4.
         * A null/unknown product string defaults to the V4L branch:
         * that is Theron's hardware, and the V4L 2-band routing is the
         * safe default for a 0x2838 dongle whose string cannot be read.
         */
        fun profileFor(vid: Int, pid: Int, productName: String?): DeviceProfile = when {
            vid == VID_REALTEK && pid == PID_V4L && productName == "Blog V4" ->
                V4L.copy(name = "RTL-SDR Blog V4", blogV4Variant = BlogV4Variant.V4)
            vid == VID_REALTEK && pid == PID_V4L -> V4L
            vid == VID_REALTEK && pid == PID_R820T2 -> R820T2_GENERIC
            else -> genericFallback(vid, pid)
        }
    }
}
