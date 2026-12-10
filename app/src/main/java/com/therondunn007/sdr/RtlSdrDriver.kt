package com.therondunn007.sdr

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.util.Locale

/**
 * Pure-Kotlin, receive-only driver for RTL2832U dongles (RTL-SDR Blog V4L
 * and older R820T2 sticks) over the Android USB Host API.
 *
 * Protocol reference: osmocom librtlsdr (src/librtlsdr.c,
 * src/tuner_r82xx.c) and the RTL-SDR Blog fork for the V4. Register values
 * and sequencing below are ported from those sources; see the inline notes
 * for where each block comes from.
 *
 * DUAL-DONGLE: this class holds NO shared mutable static state. Every
 * instance owns its own [UsbDeviceConnection], its own bulk buffer, its own
 * control-transfer buffer, its own tuner shadow registers and its own read
 * thread. The only things shared between instances are immutable tables in
 * [Companion] (never written) and the [UsbManager] system service, which is
 * thread-safe. Two instances can stream concurrently from two dongles on a
 * USB hub with no interference. Identify each instance by [usbDevice] /
 * [label] / [profile].
 *
 * HF BELOW 30 MHz — V4L BUILT-IN UPCONVERTER (not direct sampling):
 * The V4L has an SA612 mixer upconverter in front of the tuner, driven by
 * the same 28.8 MHz oscillator as the RTL2832U. HF signals are shifted up
 * by exactly 28.8 MHz, so the driver just tunes the tuner to
 * (requested + 28.8 MHz) for any request below 28.8 MHz, switches the
 * front-end input bank to the HF path and drives the upconverter relay on
 * GPIO5. No direct-sampling mode is used on the V4L: direct sampling would
 * fold the spectrum around 14.4 MHz, lose the tuner's gain control, and
 * disconnect the antenna (on the V4 the antenna reaches the receiver
 * through the tuner). A generic older dongle (PID 0x2832, R820T2) has no
 * upconverter, so its profile floor is 24 MHz and HF requests are refused
 * by [DeviceProfile.allowsFrequency]. Direct sampling for such dongles is
 * NOT implemented — it needs a hardware Q-branch mod on most sticks.
 *
 * V4 GOTCHAS (found by the RTL-SDR Blog fork and by GopherTrunk #264):
 *  1. The V4's R828S runs from the 28.8 MHz reference, NOT the 16 MHz
 *     crystal a generic R828D uses. Using 16 MHz mistunes every LO by
 *     28.8/16 = 1.8x. This driver forces 28.8 MHz for PID 0x2838.
 *  2. The stock R828D init leaves every V4 input off (reg 0x05 = 0x83),
 *     so the dongle is deaf until the per-band input bank is switched in
 *     [applyV4Band].
 *
 * NOT VERIFIED ON REAL HARDWARE: there is no dongle in this environment.
 * The register sequences are ported from librtlsdr, but the first run on
 * Theron's phone is the real test. The Dec 2026 audit fixes made the
 * gain-mode auto bits, the V4/V4L band routing + GPIO5 polarity, the PLL
 * VCO fine-tune read-back, the IF-filter calibration and the PPM sign
 * follow upstream librtlsdr verbatim (see the inline citations); they
 * still need a real-dongle run to confirm. If open() fails on the phone,
 * [lastError] names the step that failed.
 *
 * Threading: [open]/[close]/tuning run on the caller's thread (call them
 * off the UI thread — open() takes ~300 ms). All control transfers are
 * serialized on [usbLock]. The read thread only does bulk transfers and
 * invokes the sample callback; it never touches control registers.
 * [stop]/[close] are safe to call from any thread, including the callback.
 */
class RtlSdrDriver(
    private val manager: UsbManager,
    val usbDevice: UsbDevice
) : IqSource {

    companion object {
        const val VID_REALTEK = 0x0BDA
        const val PID_V4L = 0x2838
        const val PID_R820T2 = 0x2832

        /** Bulk-IN endpoint address the RTL2832U streams I/Q on. */
        const val BULK_IN_ADDRESS = 0x81

        /** Read buffer size (librtlsdr uses 256 KB-class async buffers). */
        const val READ_BUFFER_BYTES = 256 * 1024

        const val CTRL_TIMEOUT_MS = 1000
        const val BULK_TIMEOUT_MS = 1000

        /** RTL2832U reference crystal. The V4L TCXO is 1 PPM. */
        const val RTL_XTAL_HZ = 28_800_000L

        /** R82xx intermediate frequency the tuner mixes down to. */
        const val IF_FREQ_HZ = 3_570_000L

        /** V4L upconverter local oscillator (= the 28.8 MHz reference). */
        const val V4_UPCONVERT_HZ = 28_800_000L

        const val DEFAULT_SAMPLE_RATE_HZ = 1_024_000
        const val DEFAULT_CENTER_FREQ_HZ = 100_000_000L

        const val MIN_TUNABLE_FREQ_HZ = 500_000L
        const val MAX_TUNABLE_FREQ_HZ = 1_766_000_000L

        // ---- USB control-transfer request types (vendor, request 0) ----
        const val CTRL_OUT = 0x40 // host-to-device
        const val CTRL_IN = 0xC0 // device-to-host

        // ---- RTL2832U register blocks (high byte of wIndex) ----
        const val BLOCK_DEMOD = 0
        const val BLOCK_USB = 1
        const val BLOCK_SYS = 2
        const val BLOCK_IIC = 6

        // ---- USB / system register addresses ----
        const val USB_SYSCTL = 0x2000
        const val USB_EPA_CTL = 0x2148
        const val USB_EPA_MAXPKT = 0x2158
        const val SYS_DEMOD_CTL = 0x3000
        const val SYS_GPO = 0x3001 // GPIO output values
        const val SYS_GPOE = 0x3003 // GPIO output enable (1 = output)
        const val SYS_GPD = 0x3004 // GPIO direction (0 = output)
        const val SYS_DEMOD_CTL1 = 0x300B

        // ---- R82xx tuner ----
        const val R820T_I2C_ADDR = 0x34
        const val R828_I2C_ADDR = 0x74
        const val R82XX_CHIP_ID = 0x69
        const val R820T_XTAL_HZ = 28_800_000L
        const val R828_XTAL_HZ = 16_000_000L // generic R828D only; V4 uses 28.8 MHz
        const val R828_UHF_SWITCH_HZ = 345_000_000L
        const val V4_VHF_MAX_HZ = 250_000_000L
        const val TUNER_REG_START = 0x05
        const val TUNER_REG_COUNT = 27 // regs 0x05..0x1F

        /** Default FIR coefficients, librtlsdr rtlsdr_set_fir(). */
        val FIR_COEFFS = intArrayOf(
            -54, -36, -41, -40, -32, -14, 14, 53,
            101, 156, 215, 273, 327, 372, 404, 421
        )

        /**
         * R82xx power-on register values (regs 0x05..0x1F), verbatim from
         * librtlsdr tuner_r82xx.c r82xx_init_array[].
         */
        val TUNER_INIT_ARRAY = byteArrayOf(
            0x83.toByte(), 0x32, 0x75, 0xC0.toByte(), 0x40, 0xD6.toByte(), 0x6C,
            0xF5.toByte(), 0x63, 0x75, 0x68, 0x6C, 0x83.toByte(), 0x80.toByte(),
            0x00, 0x0F, 0x00, 0xC0.toByte(), 0x30, 0x48, 0xCC.toByte(), 0x60,
            0x00, 0x54, 0xAE.toByte(), 0x4A, 0xC0.toByte()
        )

        /** One row of librtlsdr's freq_ranges[] table (tuner_r82xx.c). */
        data class FreqRange(
            val startMhz: Int,
            val openD: Int,
            val rfMuxPloy: Int,
            val tfC: Int,
            val xtalCap20p: Int,
            val xtalCap10p: Int,
            val xtalCap0p: Int
        )

        val FREQ_RANGES = arrayOf(
            FreqRange(0, 0x08, 0x02, 0xDF, 2, 1, 0),
            FreqRange(50, 0x08, 0x02, 0xBE, 2, 1, 0),
            FreqRange(55, 0x08, 0x02, 0x8B, 2, 1, 0),
            FreqRange(60, 0x08, 0x02, 0x7B, 2, 1, 0),
            FreqRange(65, 0x08, 0x02, 0x69, 2, 1, 0),
            FreqRange(70, 0x08, 0x02, 0x58, 2, 1, 0),
            FreqRange(75, 0x00, 0x02, 0x44, 2, 1, 0),
            FreqRange(80, 0x00, 0x02, 0x44, 2, 1, 0),
            FreqRange(90, 0x00, 0x02, 0x34, 1, 1, 0),
            FreqRange(100, 0x00, 0x02, 0x34, 1, 1, 0),
            FreqRange(110, 0x00, 0x02, 0x24, 1, 1, 0),
            FreqRange(120, 0x00, 0x02, 0x24, 1, 1, 0),
            FreqRange(140, 0x00, 0x02, 0x14, 1, 1, 0),
            FreqRange(180, 0x00, 0x02, 0x13, 0, 0, 0),
            FreqRange(220, 0x00, 0x02, 0x13, 0, 0, 0),
            FreqRange(250, 0x00, 0x02, 0x11, 0, 0, 0),
            FreqRange(280, 0x00, 0x02, 0x00, 0, 0, 0),
            FreqRange(310, 0x00, 0x41, 0x00, 0, 0, 0),
            FreqRange(450, 0x00, 0x41, 0x00, 0, 0, 0),
            FreqRange(588, 0x00, 0x40, 0x00, 0, 0, 0),
            FreqRange(650, 0x00, 0x40, 0x00, 0, 0, 0)
        )

        /** LNA gain steps (tenths of dB), librtlsdr tuner_r82xx.c. */
        val LNA_GAIN_STEPS = intArrayOf(
            0, 9, 13, 40, 38, 13, 31, 22, 26, 31, 26, 14, 19, 5, 35, 13
        )

        /** Mixer gain steps (tenths of dB), librtlsdr tuner_r82xx.c. */
        val MIXER_GAIN_STEPS = intArrayOf(
            0, 5, 10, 10, 19, 9, 10, 25, 17, 10, 8, 16, 13, 6, 3, -8
        )

        /**
         * Pure PPM correction, kept here so the JVM self-test can check it
         * without USB hardware.
         *
         * Sign convention (librtlsdr, librtlsdr.c rtlsdr_get_xtal_freq /
         * APPLY_PPM_CORR): PPM is applied to the CRYSTAL, not to the
         * requested frequency — the corrected crystal is
         * xtal * (1 + ppm / 1e6), and the tuner PLL is then computed off
         * that corrected crystal. A larger assumed crystal makes the PLL
         * program a LOWER LO for the same requested frequency, so a
         * positive ppm programs the tuner LOWER:
         * correctedHz = hz - hz * ppm / 1_000_000.
         * (The previous version here had the sign backwards: it added
         * the PPM to the requested frequency, tuning higher for a
         * positive ppm.) Measure the sign on the real dongle against a
         * known signal (e.g. a NOAA weather station on 162.4 MHz): if
         * the station only appears when you tune below its listed
         * frequency, the dongle's crystal is running fast and needs a
         * positive ppm, and vice versa. The V4L's 1 PPM TCXO normally
         * needs no correction at all (about 1 kHz at 1090 MHz).
         */
        fun applyPpm(hz: Long, ppm: Int): Long =
            hz - hz * ppm / 1_000_000L

        /** True for the VID/PIDs this driver knows (RTL2832U family). */
        fun isSupportedDevice(vid: Int, pid: Int): Boolean =
            vid == VID_REALTEK && (pid == PID_V4L || pid == PID_R820T2)
    }

    // ---- Public identity (dual-dongle: the UI labels dongles by these) ----

    /** Static profile for this exact dongle (V4L = supported, else generic). */
    val profile: DeviceProfile = DeviceProfile.profileFor(usbDevice)

    /**
     * True only for a confirmed ORIGINAL Blog V4 (USB product string
     * "Blog V4"). Both V4 and V4L share PID 0x2838 ([isBlogV4] covers the
     * whole family); only a confirmed V4 gets the 3-band routing in
     * [applyV4Band]. A null/unknown product string defaults to the V4L
     * branch (Theron's hardware) — see [DeviceProfile.profileFor].
     */
    val isOriginalBlogV4: Boolean =
        profile.blogV4Variant == DeviceProfile.BlogV4Variant.V4

    /**
     * Display label, e.g. "RTL-SDR Blog V4L (2838) · /dev/bus/usb/001/003".
     * The USB device name (bus address) is what distinguishes two identical
     * dongles on a hub.
     */
    val label: String = run {
        val model = when (usbDevice.productId) {
            PID_V4L -> "RTL-SDR Blog V4L (2838)"
            PID_R820T2 -> "RTL-SDR (2832)"
            else -> "RTL-SDR (%04x)".format(Locale.US, usbDevice.productId)
        }
        "$model · ${usbDevice.deviceName}"
    }

    // ---- Public state ----

    @Volatile
    var lastError: String? = null
        private set

    val isOpen: Boolean get() = openFlag

    /** Requested (display) center frequency, before PPM correction. */
    @Volatile
    var centerFrequencyHz: Long = 0L
        private set

    @Volatile
    var sampleRateHz: Int = 0
        private set

    // ---- Per-instance USB state (never shared between instances) ----

    private val usbLock = Any()
    private val stateLock = Any()

    @Volatile
    private var openFlag = false

    private var connection: UsbDeviceConnection? = null
    private var usbInterface: UsbInterface? = null
    private var bulkIn: UsbEndpoint? = null

    /** Control-transfer scratch buffer. Only touched under [usbLock]. */
    private val ctrlBuf = ByteArray(64)

    /** Bulk-read buffer, owned by this instance and reused by its thread. */
    private val bulkBuffer = ByteArray(READ_BUFFER_BYTES)

    @Volatile
    private var streaming = false
    private var readThread: Thread? = null
    @Volatile
    private var sampleCallback: ((ByteArray, Int) -> Unit)? = null

    // ---- Per-instance tuner state ----

    private var tunerI2cAddr = R820T_I2C_ADDR
    private var isR828 = false
    private var isBlogV4 = false
    private var tunerXtalHz = R820T_XTAL_HZ
    private var intFreqHz = IF_FREQ_HZ

    /** Shadow copy of tuner regs 0x05..0x1F (they cannot be read back). */
    private val tunerShadow = ByteArray(TUNER_REG_COUNT)

    private var v4Band = -1 // V4: 0 = HF, 1 = VHF, 2 = UHF; V4L: 0 = HF, 1 = UHF; -1 = unset
    private var gpio5IsOutput = false

    /**
     * IF-filter calibration code measured in [tunerCalibrateIfFilter]
     * (low nibble of tuner reg 0x0A), -1 = not yet measured. Upstream
     * r82xx_set_bandwidth() touches only bit 4 of reg 0x0A, so this code
     * must survive bandwidth changes — see [tunerSetBw].
     */
    private var filCalCode = -1

    @Volatile
    private var autoGain = true

    @Volatile
    private var gainDb = 0

    @Volatile
    private var freqCorrectionPpm = 0

    // ============================ lifecycle ============================

    /**
     * Claim the interface and bring up the demodulator + tuner.
     * Call off the UI thread (takes ~300 ms: tuner init has a settle delay).
     * Sane defaults on success: 1.024 Msps, tuner AGC on, 100 MHz.
     */
    fun open(): Boolean {
        synchronized(stateLock) {
            if (openFlag) return true
            lastError = null
            if (!isSupportedDevice(usbDevice.vendorId, usbDevice.productId)) {
                return fail("Not an RTL-SDR dongle (VID ${usbDevice.vendorId}, PID ${usbDevice.productId})")
            }
            val conn = try {
                manager.openDevice(usbDevice)
            } catch (e: Exception) {
                null
            } ?: return fail(
                "Could not open USB device — grant USB permission for ${label} and retry"
            )
            connection = conn
            try {
                val iface = usbDevice.getInterface(0)
                var bulk: UsbEndpoint? = null
                for (i in 0 until iface.endpointCount) {
                    val ep = iface.getEndpoint(i)
                    if (ep.address == BULK_IN_ADDRESS &&
                        ep.direction == UsbConstants.USB_DIR_IN &&
                        ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK
                    ) {
                        bulk = ep
                    }
                }
                if (bulk == null) {
                    return fail("No bulk-IN endpoint 0x81 on ${label}")
                }
                if (!conn.claimInterface(iface, true)) {
                    return fail("Could not claim USB interface on ${label}")
                }
                usbInterface = iface
                bulkIn = bulk

                if (!initBaseband()) return fail(openCleanup("Baseband init failed"))
                if (!detectTuner()) return fail(openCleanup("No R820T/R828D tuner detected"))
                isBlogV4 = usbDevice.productId == PID_V4L
                if (isBlogV4) {
                    // V4 FIX: the R828S runs from the 28.8 MHz reference, not
                    // the 16 MHz crystal of a generic R828D. 16 MHz would
                    // mistune every LO by 1.8x (GopherTrunk #264).
                    tunerXtalHz = RTL_XTAL_HZ
                    setGpioOutput(5)
                }
                if (!initTuner()) return fail(openCleanup("Tuner init failed"))
                if (!setSampleRateHzInternal(DEFAULT_SAMPLE_RATE_HZ)) {
                    return fail(openCleanup("Default sample rate failed"))
                }
                sampleRateHz = DEFAULT_SAMPLE_RATE_HZ
                setAutoGainInternal(true)
                autoGain = true
                if (!setCenterFrequencyHzInternal(DEFAULT_CENTER_FREQ_HZ)) {
                    return fail(openCleanup("Default tune to 100 MHz failed"))
                }
                centerFrequencyHz = DEFAULT_CENTER_FREQ_HZ
                openFlag = true
                return true
            } catch (e: Exception) {
                return fail(openCleanup("open() failed: ${e.message}"))
            }
        }
    }

    /** Stop streaming (if any) and release the USB device. Idempotent. */
    fun close() {
        synchronized(stateLock) {
            if (!openFlag && connection == null) return
            stop()
            val conn = connection
            try {
                // Power the demodulator down (librtlsdr deinit_baseband).
                try {
                    writeReg(BLOCK_SYS, SYS_DEMOD_CTL, 0, 1)
                } catch (_: Exception) {
                }
            } finally {
                try {
                    usbInterface?.let { conn?.releaseInterface(it) }
                } catch (_: Exception) {
                }
                try {
                    conn?.close()
                } catch (_: Exception) {
                }
                connection = null
                usbInterface = null
                bulkIn = null
                openFlag = false
                v4Band = -1
                gpio5IsOutput = false
            }
        }
    }

    // ============================ tuning ============================

    /**
     * Tune the receiver. Enforces the device profile's frequency range and
     * applies the per-dongle PPM correction. Returns false (and sets
     * [lastError]) when closed or out of range. While streaming, retunes
     * live — the read thread is not disturbed.
     */
    fun setCenterFrequencyHz(hz: Long): Boolean {
        if (!openFlag) {
            lastError = "setCenterFrequencyHz: device not open"
            return false
        }
        if (!profile.allowsFrequency(hz)) {
            lastError = "Frequency $hz Hz outside ${profile.name} range " +
                "${profile.freqMinHz}–${profile.freqMaxHz} Hz"
            return false
        }
        synchronized(usbLock) {
            if (!setCenterFrequencyHzInternal(hz)) return false
        }
        centerFrequencyHz = hz
        return true
    }

    /** Same as [setCenterFrequencyHz] but assumes [usbLock] is held. */
    private fun setCenterFrequencyHzInternal(hz: Long): Boolean {
        val corrected = applyPpm(hz, freqCorrectionPpm)
        setI2cRepeater(true)
        try {
            if (!tunerSetFreq(corrected)) {
                lastError = "Tuner failed to tune to $hz Hz (corrected $corrected Hz)"
                return false
            }
            return true
        } finally {
            setI2cRepeater(false)
        }
    }

    /**
     * Set the sample rate. Valid ranges (librtlsdr): 225001–300000 Hz and
     * 900001–3200000 Hz. The 300–900 kHz gap is a resampler dead zone.
     * 1,024,000 is the radio default; 2,400,000 is the ADS-B rate.
     */
    fun setSampleRateHz(hz: Int): Boolean {
        if (!openFlag) {
            lastError = "setSampleRateHz: device not open"
            return false
        }
        synchronized(usbLock) {
            if (!setSampleRateHzInternal(hz)) return false
        }
        sampleRateHz = hz
        return true
    }

    private fun setSampleRateHzInternal(hz: Int): Boolean {
        if (!((hz in 225_001..300_000) || (hz in 900_001..3_200_000))) {
            lastError = "Sample rate $hz Hz not supported (use 225001–300000 or 900001–3200000)"
            return false
        }
        // Resampler ratio, librtlsdr rtlsdr_set_sample_rate().
        var ratio = (RTL_XTAL_HZ * (1L shl 22)) / hz
        ratio = ratio and 0x0FFFFFC
        if (!demodWrite(1, 0x9F, ((ratio shr 16) and 0xFFFF).toInt(), 2)) return false
        if (!demodWrite(1, 0xA1, (ratio and 0xFFFF).toInt(), 2)) return false
        // Soft-reset the demod so the new rate takes effect.
        if (!demodWrite(1, 0x01, 0x14, 1)) return false
        if (!demodWrite(1, 0x01, 0x10, 1)) return false
        // The IF stays at 3.57 MHz in tuner mode (no direct sampling here),
        // so re-assert it after the reset.
        if (!setIfFreq(IF_FREQ_HZ)) return false
        // Match the tuner's IF filter to the new rate.
        setI2cRepeater(true)
        try {
            tunerSetBw(hz)
        } finally {
            setI2cRepeater(false)
        }
        return true
    }

    /**
     * Manual gain in whole dB. Snaps to the nearest step in the profile's
     * gain table ([DeviceProfile.nearestGainStepTenths]) and switches the
     * tuner out of AGC. The distribution across LNA/mixer follows
     * librtlsdr's r82xx_set_gain (VGA pinned, alternating LNA/mixer steps).
     */
    fun setGainDb(db: Int) {
        if (!openFlag) {
            lastError = "setGainDb: device not open"
            return
        }
        synchronized(usbLock) {
            setI2cRepeater(true)
            try {
                tunerSetGain(profile.nearestGainStepTenths(db))
            } finally {
                setI2cRepeater(false)
            }
        }
        gainDb = db
        autoGain = false
    }

    /** Tuner AGC on/off. AGC is the default; it is also the safe fallback. */
    fun setAutoGain(enabled: Boolean) {
        if (!openFlag) {
            lastError = "setAutoGain: device not open"
            return
        }
        synchronized(usbLock) {
            setI2cRepeater(true)
            try {
                setAutoGainInternal(enabled)
            } finally {
                setI2cRepeater(false)
            }
        }
        autoGain = enabled
        if (!enabled) setGainDb(gainDb)
    }

    private fun setAutoGainInternal(enabled: Boolean) {
        // librtlsdr tuner_r82xx.c r82xx_set_gain(): the LNA/mixer auto
        // bits are NOT symmetric. Reg 0x05 bit 4 (0x10) is the LNA auto
        // bit and reg 0x07 bit 4 is the mixer auto bit, but upstream
        // sets them in opposite directions:
        //   AGC (auto)   : 0x05 = 0x00 (LNA auto ON),  0x07 = 0x10
        //                  (mixer auto ON),  0x0C = 0x0B (VGA 26.5 dB).
        //   Manual       : 0x05 = 0x10 (LNA auto OFF), 0x07 = 0x00
        //                  (mixer auto OFF), 0x0C = 0x08 (VGA 16.3 dB).
        // (The previous version had the 0x05 bit inverted in both
        // branches and omitted the manual-mode 0x0C write.)
        if (enabled) {
            tunerWriteRegMask(0x05, 0x00, 0x10)
            tunerWriteRegMask(0x07, 0x10, 0x10)
            tunerWriteRegMask(0x0C, 0x0B, 0x9F)
        } else {
            tunerWriteRegMask(0x05, 0x10, 0x10)
            tunerWriteRegMask(0x07, 0x00, 0x10)
            tunerWriteRegMask(0x0C, 0x08, 0x9F)
        }
    }

    /**
     * Per-dongle frequency-correction offset in ppm. Applied to every tune
     * via [Companion.applyPpm] (see its sign convention). If the dongle is
     * already tuned, it is retuned immediately so the correction takes
     * effect at once. The UI exposes one PPM setting per dongle role.
     */
    fun setFrequencyCorrectionPpm(ppm: Int) {
        // Clamped to ±100 to match the UI steppers (MainActivity
        // PPM_MIN/PPM_MAX); the previous ±1000 clamp let the driver hold
        // a correction the UI could never display or set.
        freqCorrectionPpm = ppm.coerceIn(-100, 100)
        if (openFlag && centerFrequencyHz != 0L) {
            setCenterFrequencyHz(centerFrequencyHz)
        }
    }

    // ============================ streaming (IqSource) ============================

    /**
     * Start streaming I/Q into [onSamples]. The callback receives this
     * instance's own reused [bulkBuffer] — process or copy the bytes
     * synchronously; the buffer is overwritten by the next read. Runs on a
     * dedicated thread named after this dongle's label, so two dongles'
     * threads are distinguishable in a debugger / crash report.
     */
    override fun start(onSamples: (ByteArray, Int) -> Unit) {
        synchronized(stateLock) {
            if (!openFlag) {
                lastError = "start: device not open"
                return
            }
            if (streaming) return
            // librtlsdr start: reset the bulk endpoint FIFO, then enable it.
            synchronized(usbLock) {
                writeReg(BLOCK_USB, USB_EPA_CTL, 0x1002, 2)
                writeReg(BLOCK_USB, USB_EPA_CTL, 0x0000, 2)
            }
            sampleCallback = onSamples
            streaming = true
            val t = Thread(::readLoop, "sdr-read-$label")
            t.isDaemon = true
            readThread = t
            t.start()
        }
    }

    override fun stop() {
        val t: Thread?
        synchronized(stateLock) {
            if (!streaming) return
            streaming = false
            t = readThread
        }
        // bulkTransfer times out after ~1 s, so the thread exits promptly.
        // Never join ourselves (stop() may be called from the callback,
        // which runs on the read thread).
        try {
            if (t !== Thread.currentThread()) t?.join(3000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        synchronized(stateLock) {
            readThread = null
            sampleCallback = null
            // Park the endpoint FIFO again (librtlsdr stop).
            try {
                synchronized(usbLock) {
                    writeReg(BLOCK_USB, USB_EPA_CTL, 0x1002, 2)
                }
            } catch (_: Exception) {
            }
        }
    }

    /** Bulk-read loop. Never throws: a vanishing device ends the stream. */
    private fun readLoop() {
        val conn = connection
        val ep = bulkIn
        if (conn == null || ep == null) {
            streaming = false
            lastError = "Read thread started with no USB connection"
            return
        }
        var consecutiveErrors = 0
        while (streaming) {
            val n: Int = try {
                conn.bulkTransfer(ep, bulkBuffer, bulkBuffer.size, BULK_TIMEOUT_MS)
            } catch (e: Exception) {
                lastError = "USB bulk read failed on $label: ${e.message}"
                -1
            }
            if (!streaming) break
            if (n < 0) {
                // Timeouts happen; only give up after repeated failures,
                // which means the dongle is gone or stalled.
                if (++consecutiveErrors >= 5) {
                    lastError = "USB read failed repeatedly on $label — dongle disconnected?"
                    break
                }
                continue
            }
            if (n == 0) continue
            consecutiveErrors = 0
            // I/Q comes in pairs; drop a trailing odd byte, if any.
            val even = n and 1.inv()
            if (even <= 0) continue
            try {
                sampleCallback?.invoke(bulkBuffer, even)
            } catch (e: Exception) {
                lastError = "Sample callback failed: ${e.message}"
                break
            }
        }
        streaming = false
    }

    // ============================ RTL2832U baseband ============================

    /**
     * Demodulator bring-up, ported from librtlsdr rtlsdr_init_baseband().
     * The order is load-bearing: FIR upload sits between the demod reset
     * and SDR-mode enable. Every demod write is followed by a dummy read
     * (see [demodWrite]) or the write silently never latches.
     */
    private fun initBaseband(): Boolean {
        // USB FIFO / endpoint A setup.
        if (!writeReg(BLOCK_USB, USB_SYSCTL, 0x09, 1)) return false
        if (!writeReg(BLOCK_USB, USB_EPA_MAXPKT, 0x0002, 2)) return false
        if (!writeReg(BLOCK_USB, USB_EPA_CTL, 0x1002, 2)) return false
        // Power on the demod.
        if (!writeReg(BLOCK_SYS, SYS_DEMOD_CTL1, 0x22, 1)) return false
        if (!writeReg(BLOCK_SYS, SYS_DEMOD_CTL, 0xE8, 1)) return false
        // Demod soft-reset (bit 3) + release.
        if (!demodWrite(1, 0x01, 0x14, 1)) return false
        if (!demodWrite(1, 0x01, 0x10, 1)) return false
        // Disable spectrum inversion, clear DDC shift / IF registers.
        if (!demodWrite(1, 0x15, 0x00, 1)) return false
        if (!demodWrite(1, 0x16, 0x0000, 2)) return false
        for (i in 0..5) {
            if (!demodWrite(1, 0x16 + i, 0x00, 1)) return false
        }
        if (!setFir()) return false
        if (!demodWrite(0, 0x19, 0x05, 1)) return false // SDR mode, DAGC off
        if (!demodWrite(1, 0x93, 0xF0, 1)) return false
        if (!demodWrite(1, 0x94, 0x0F, 1)) return false
        if (!demodWrite(1, 0x11, 0x00, 1)) return false // disable AGC loop
        if (!demodWrite(1, 0x04, 0x00, 1)) return false
        if (!demodWrite(0, 0x61, 0x60, 1)) return false // disable PID filter
        if (!demodWrite(0, 0x06, 0x80, 1)) return false // default ADC I/Q path
        // Zero-IF + DC cancellation + IQ estimation/compensation.
        if (!demodWrite(1, 0xB1, 0x1B, 1)) return false
        if (!demodWrite(0, 0x0D, 0x83, 1)) return false // no clock on TP_CK0
        return true
    }

    /** Default 16-tap FIR, librtlsdr rtlsdr_set_fir(). */
    private fun setFir(): Boolean {
        val buf = ByteArray(20)
        for (i in 0..7) buf[i] = (FIR_COEFFS[i] and 0xFF).toByte()
        for (i in 0..3) {
            val v0 = FIR_COEFFS[8 + i * 2]
            val v1 = FIR_COEFFS[8 + i * 2 + 1]
            buf[8 + i * 3] = (v0 shr 4).toByte()
            buf[8 + i * 3 + 1] = ((v0 shl 4) or ((v1 shr 8) and 0x0F)).toByte()
            buf[8 + i * 3 + 2] = (v1 and 0xFF).toByte()
        }
        for (i in 0..19) {
            if (!demodWrite(1, 0x1C + i, buf[i].toInt() and 0xFF, 1)) return false
        }
        return true
    }

    /** Program the demod's digital-downconversion IF frequency. */
    private fun setIfFreq(freqHz: Long): Boolean {
        val ifv = (-(freqHz * (1L shl 22) / RTL_XTAL_HZ)).toInt()
        if (!demodWrite(1, 0x19, (ifv shr 16) and 0x3F, 1)) return false
        if (!demodWrite(1, 0x1A, (ifv shr 8) and 0xFF, 1)) return false
        if (!demodWrite(1, 0x1B, ifv and 0xFF, 1)) return false
        return true
    }

    // ============================ tuner detection / init ============================

    /** Probe I2C 0x34 (R820T) then 0x74 (R828D/S) for the 0x69 chip ID. */
    private fun detectTuner(): Boolean {
        setI2cRepeater(true)
        try {
            for ((addr, r828) in listOf(R820T_I2C_ADDR to false, R828_I2C_ADDR to true)) {
                val id = tunerReadReg(addr, 0x00)
                if (id == R82XX_CHIP_ID) {
                    tunerI2cAddr = addr
                    isR828 = r828
                    // Generic R828D runs from a 16 MHz crystal; the V4
                    // override to 28.8 MHz happens in open().
                    tunerXtalHz = if (r828) R828_XTAL_HZ else R820T_XTAL_HZ
                    return true
                }
            }
            return false
        } finally {
            setI2cRepeater(false)
        }
    }

    /**
     * Tuner bring-up: init flood + DVB-T system parameters + IF filter,
     * ported from librtlsdr r82xx_init() / r82xx_init_tv_standard() /
     * r82xx_sysfreq_sel(). Ends in the low-IF receive path (zero-IF off,
     * I-ADC only, 3.57 MHz IF, spectrum inversion on).
     */
    private fun initTuner(): Boolean {
        setI2cRepeater(true)
        try {
            TUNER_INIT_ARRAY.copyInto(tunerShadow)
            if (!tunerWrite(TUNER_REG_START, TUNER_INIT_ARRAY)) return false
            if (!tunerWriteRegMask(0x0C, 0x00, 0x0F)) return false
            // Version tag (tuner_r82xx.h VER_NUM).
            if (!tunerWriteRegMask(0x13, 0x49, 0x3F)) return false
            if (!tunerWriteRegMask(0x1D, 0x00, 0x38)) return false // LNA TOP lowest
            // IF-filter calibration (librtlsdr r82xx_set_tv_standard):
            // runs here, between the pre-cal writes above and the
            // post-cal writes below, exactly where upstream puts it.
            if (!tunerCalibrateIfFilter()) return false
            if (!tunerWriteRegMask(0x07, 0x00, 0x80)) return false // image negative
            if (!tunerWriteRegMask(0x06, 0x10, 0x30)) return false // filt +3 dB
            if (!tunerWriteRegMask(0x1E, 0x60, 0x60)) return false // filter ext.
            if (!tunerWriteRegMask(0x05, 0x00, 0x80)) return false // loop-through off
            if (!tunerWriteRegMask(0x1F, 0x00, 0x80)) return false
            if (!tunerWriteRegMask(0x0F, 0x00, 0x80)) return false
            if (!tunerWriteRegMask(0x19, 0x60, 0x60)) return false // polyfil min
            if (!sysfreqSelDvbt()) return false
            // IF filter at the narrow default here; setSampleRateHzInternal
            // re-asserts it with the actual stream rate (voice span or
            // ADS-B 2.4 MSPS) whenever the rate is set.
            tunerSetBw(DEFAULT_SAMPLE_RATE_HZ)
        } finally {
            setI2cRepeater(false)
        }
        // Demod path for the low-IF tuner.
        if (!demodWrite(1, 0xB1, 0x1A, 1)) return false // zero-IF off
        if (!demodWrite(0, 0x08, 0x4D, 1)) return false // In-phase ADC only
        if (!setIfFreq(IF_FREQ_HZ)) return false
        if (!demodWrite(1, 0x15, 0x01, 1)) return false // spectrum inversion
        return true
    }

    /**
     * IF-filter calibration, ported verbatim from librtlsdr
     * tuner_r82xx.c r82xx_set_tv_standard() (the `need_calibration`
     * loop; upstream forces it on the single init call). Called from
     * [initTuner] with the I2C repeater already on.
     *
     * Per attempt: set the filter cap (reg 0x0B, hp_cor 0x6B), turn the
     * calibration clock on (reg 0x0F bit 0x04), set the crystal cap to
     * 0 pF for the PLL (reg 0x10), tune the PLL to the 56 MHz
     * calibration LO, trigger the calibration (reg 0x0B bit 0x10 on
     * then off), turn the cal clock off, and read back the result
     * (data[4] low nibble). A code of 0 or 0x0F means "not calibrated"
     * and retries once; 0x0F after both attempts means "narrowest" and
     * is stored as 0, exactly as upstream. The measured code is then
     * written into reg 0x0A (filt_q 0x10 | code) and reg 0x0B is set to
     * hp_cor — upstream's post-calibration writes.
     *
     * Deviations from upstream, documented rather than skipped:
     *  - Upstream's 1–2 ms settle after the Start Trigger is commented
     *    out in the upstream source itself (`// usleep_range(1000,
     *    2000);`), so no sleep is added here either.
     *  - Upstream checks `!priv->has_lock` after the PLL tune; here
     *    [tunerSetPll] already returns false when the PLL fails to lock,
     *    which is the same gate.
     */
    private fun tunerCalibrateIfFilter(): Boolean {
        val hpCor = 0x6B // 1.7m disable, +2cap, 1.0 MHz (upstream)
        var code = 0
        for (attempt in 0 until 2) {
            // Set filt_cap.
            if (!tunerWriteRegMask(0x0B, hpCor, 0x60)) return false
            // Set cali clk = on.
            if (!tunerWriteRegMask(0x0F, 0x04, 0x04)) return false
            // X'tal cap 0pF for PLL.
            if (!tunerWriteRegMask(0x10, 0x00, 0x03)) return false
            // Tune the PLL to the 56 MHz calibration LO (filt_cal_lo).
            // Upstream calls r82xx_set_pll() directly with 56 MHz here
            // — no IF offset is added, unlike a normal tune.
            if (!tunerSetPll(56_000_000L)) return false
            // Start Trigger.
            if (!tunerWriteRegMask(0x0B, 0x10, 0x10)) return false
            // Stop Trigger.
            if (!tunerWriteRegMask(0x0B, 0x00, 0x10)) return false
            // Set cali clk = off.
            if (!tunerWriteRegMask(0x0F, 0x00, 0x04)) return false
            // Check if calibration worked.
            val data = tunerRead(0x00, 5) ?: return false
            code = data[4].toInt() and 0x0F
            if (code != 0 && code != 0x0F) break
        }
        // Narrowest: a 0x0F code after both attempts is stored as 0.
        if (code == 0x0F) code = 0
        filCalCode = code
        // Set BW / filter gain / HP corner from the calibration result.
        if (!tunerWriteRegMask(0x0A, 0x10 or code, 0x1F)) return false
        if (!tunerWriteRegMask(0x0B, hpCor, 0xEF)) return false
        return true
    }

    /**
     * DVB-T system parameters, librtlsdr r82xx_sysfreq_sel() SYS_DVBT
     * branch. The 250 ms settle in librtlsdr lets the tuner AGC find its
     * level after the LNA TOP change; kept here (open() is off-UI-thread).
     */
    private fun sysfreqSelDvbt(): Boolean {
        if (!tunerWriteRegMask(0x06, 0x40, 0x40)) return false // pre-detect
        if (!tunerWriteRegMask(0x1D, 0xE5, 0xC7)) return false // LNA TOP
        if (!tunerWriteRegMask(0x1C, 0x24, 0xF8)) return false // mixer TOP
        if (!tunerWriteReg(0x0D, 0x53)) return false // LNA Vth
        if (!tunerWriteReg(0x0E, 0x75)) return false // mixer Vth
        if (!tunerWriteRegMask(0x05, 0x00, 0x60)) return false // Air/Cable1
        if (!tunerWriteRegMask(0x06, 0x00, 0x08)) return false // Cable2 off
        if (!tunerWriteRegMask(0x11, 0x38, 0x38)) return false // charge pump
        if (!tunerWriteRegMask(0x17, 0x30, 0x30)) return false // divider buf
        if (!tunerWriteRegMask(0x0A, 0x40, 0x60)) return false // filter current
        if (!tunerWriteRegMask(0x1D, 0x00, 0x38)) return false // LNA TOP lowest
        if (!tunerWriteRegMask(0x1C, 0x00, 0x04)) return false
        if (!tunerWriteRegMask(0x06, 0x00, 0x40)) return false // pre-detect off
        if (!tunerWriteRegMask(0x1A, 0x30, 0x30)) return false // AGC clk 250 Hz
        try {
            Thread.sleep(250)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
        if (!tunerWriteRegMask(0x1D, 0x18, 0x38)) return false // LNA TOP = 3
        if (!tunerWriteRegMask(0x1C, 0x24, 0x04)) return false
        if (!tunerWriteRegMask(0x1E, 14, 0x1F)) return false // LNA discharge
        if (!tunerWriteRegMask(0x1A, 0x20, 0x30)) return false // AGC clk 60 Hz
        return true
    }

    // ============================ tuner tuning ============================

    /**
     * Tune the tuner to [freqHz] (already PPM-corrected, already the
     * frequency the tuner input actually sees — i.e. upconverted for V4 HF).
     * Assumes the I2C repeater is on. Ported from librtlsdr
     * r82xx_set_freq() plus the RTL-SDR Blog fork's V4 block.
     */
    private fun tunerSetFreq(freqHz: Long): Boolean {
        var target = freqHz
        if (isBlogV4) {
            if (freqHz <= V4_UPCONVERT_HZ) {
                // HF reaches the mixer through the upconverter.
                target = freqHz + V4_UPCONVERT_HZ
            }
        }
        // Upstream r82xx_set_freq() order: mux + PLL FIRST, and only
        // then the per-band input switching ([applyV4Band]). The band
        // switch must come last — tunerSetMux rewrites regs 0x1A/0x1B
        // underneath it, so an HF tracking-filter bypass applied before
        // the mux would be undone on every tune.
        if (!tunerSetMux(target)) return false
        if (!tunerSetPll(target + intFreqHz)) return false
        if (isBlogV4) {
            if (!applyV4Band(freqHz)) return false
        } else if (isR828) {
            // Generic R828D: Air-In / Cable-1 switch at 345 MHz.
            val v = if (freqHz < R828_UHF_SWITCH_HZ) 0x00 else 0x20
            if (!tunerWriteRegMask(0x05, v, 0x60)) return false
        }
        return true
    }

    /**
     * V4-family per-band input switching, ported verbatim from upstream
     * librtlsdr tuner_r82xx.c r82xx_set_freq() — called AFTER
     * tunerSetMux + tunerSetPll, as upstream does. Which branch runs
     * depends on the USB product string ([isOriginalBlogV4]):
     *
     *  V4L (Theron's dongle, default for PID 0x2838): only TWO bands.
     *   HF  (<= 28.8 MHz): reg 0x05 bit 0x40 set (Cable-1 on) and bit
     *                      0x20 set (Air-In — active-low, so off),
     *                      GPIO5 LOW (upconverter relay on).
     *   UHF (> 28.8 MHz):  reg 0x05 bits 0x40 and 0x20 both clear,
     *                      GPIO5 HIGH.
     *   Upstream: cable_1_in = (band == HF) ? 0x40 : 0x00, then
     *   rtlsdr_set_bias_tee_gpio(dev, 5, !cable_1_in) — GPIO5 is LOW
     *   exactly when Cable-1 is on — then air_in = (band == UHF)
     *   ? 0x00 : 0x20, each written to reg 0x05 under its own mask.
     *
     *  Original V4 (confirmed productName "Blog V4" only): THREE bands.
     *   HF  (<= 28.8 MHz): Cable-2 on (reg 0x06 bit 0x08), GPIO5 LOW.
     *   VHF (28.8–250 MHz): Cable-1 on (reg 0x05 bit 0x40), GPIO5 HIGH.
     *   UHF (>= 250 MHz): Air-In (reg 0x05 bits 0x40/0x20 both clear),
     *                      GPIO5 HIGH.
     *   Upstream also drives the notch-filter open_d (reg 0x17 bit
     *   0x08): 0x00 inside a notch band (<= 2.2 MHz, 85–112 MHz,
     *   172–242 MHz), 0x08 outside it.
     *
     *  In both branches the HF tracking-filter bypass (reg 0x1A mask
     *  0x40/0xC3, reg 0x1B = 0x00) sits OUTSIDE the band-change guard:
     *  tunerSetMux re-applies the tracking filter on every tune, so the
     *  bypass must be re-applied on every HF tune, not only when the
     *  band changes. The input switches themselves are only rewritten
     *  on a band change, as upstream does.
     */
    private fun applyV4Band(freqHz: Long): Boolean {
        if (isOriginalBlogV4) return applyV4BandOriginal(freqHz)
        return applyV4LBand(freqHz)
    }

    /** V4L branch of upstream r82xx_set_freq(): two bands, HF / UHF. */
    private fun applyV4LBand(freqHz: Long): Boolean {
        // Band values here are V4L-local: 0 = HF, 1 = UHF (no VHF band).
        val band = if (freqHz <= V4_UPCONVERT_HZ) 0 else 1
        // Bypass tracking filter for HF to reduce insertion loss; the
        // upconverter path doesn't benefit from it. Must be outside the
        // band-change guard since r82xx_set_mux re-applies the tracking
        // filter on every frequency change.
        if (band == 0) {
            if (!tunerWriteRegMask(0x1A, 0x40, 0xC3)) return false
            if (!tunerWriteReg(0x1B, 0x00)) return false
        }
        if (band == v4Band) return true
        val cable1In = if (band == 0) 0x40 else 0x00
        // Activate cable 1 (HF input).
        if (!tunerWriteRegMask(0x05, cable1In, 0x40)) return false
        // Activate air_in (UHF input): 0x00 for UHF, 0x20 otherwise
        // (Air-In is active-low, so 0x20 means off).
        val airIn = if (band == 1) 0x00 else 0x20
        if (!tunerWriteRegMask(0x05, airIn, 0x20)) return false
        // Only after the switch writes succeed do the cached band and
        // the GPIO follow, so they can never claim a switch that failed.
        // Control upconverter GPIO switch: GPIO5 = !cable_1_in, i.e.
        // LOW for HF, HIGH above 28.8 MHz.
        setGpioBit(5, band != 0)
        v4Band = band
        return true
    }

    /** Original Blog V4 branch of upstream r82xx_set_freq(): 3 bands. */
    private fun applyV4BandOriginal(freqHz: Long): Boolean {
        // Notch filters OFF inside a notch band, ON outside it.
        val openD = if (freqHz <= 2_200_000L ||
            (freqHz in 85_000_000L..112_000_000L) ||
            (freqHz in 172_000_000L..242_000_000L)
        ) 0x00 else 0x08
        if (!tunerWriteRegMask(0x17, openD, 0x08)) return false
        val band = when {
            freqHz <= V4_UPCONVERT_HZ -> 0 // HF
            freqHz < V4_VHF_MAX_HZ -> 1 // VHF
            else -> 2 // UHF
        }
        // Bypass tracking filter for HF to reduce insertion loss; the
        // upconverter path doesn't benefit from it. Must be outside the
        // band-change guard since r82xx_set_mux re-applies the tracking
        // filter on every frequency change.
        if (band == 0) {
            if (!tunerWriteRegMask(0x1A, 0x40, 0xC3)) return false
            if (!tunerWriteReg(0x1B, 0x00)) return false
        }
        if (band == v4Band) return true
        // Activate cable 2 (HF input).
        val cable2In = if (band == 0) 0x08 else 0x00
        if (!tunerWriteRegMask(0x06, cable2In, 0x08)) return false
        // Activate cable 1 (VHF input).
        val cable1In = if (band == 1) 0x40 else 0x00
        if (!tunerWriteRegMask(0x05, cable1In, 0x40)) return false
        // Activate air_in (UHF input): 0x00 for UHF, 0x20 otherwise
        // (Air-In is active-low, so 0x20 means off).
        val airIn = if (band == 2) 0x00 else 0x20
        if (!tunerWriteRegMask(0x05, airIn, 0x20)) return false
        // Only after the switch writes succeed do the cached band and
        // the GPIO follow, so they can never claim a switch that failed.
        // Control upconverter GPIO switch: GPIO5 = !cable_2_in, i.e.
        // LOW for HF, HIGH for VHF/UHF.
        setGpioBit(5, band != 0)
        v4Band = band
        return true
    }

    /** Frequency-range mux, librtlsdr r82xx_set_mux(). */
    private fun tunerSetMux(freqHz: Long): Boolean {
        val mhz = (freqHz / 1_000_000L).toInt()
        var range = FREQ_RANGES[0]
        for (candidate in FREQ_RANGES) {
            if (mhz >= candidate.startMhz) range = candidate else break
        }
        if (!tunerWriteRegMask(0x17, range.openD, 0x08)) return false
        if (!tunerWriteRegMask(0x1A, range.rfMuxPloy, 0xC3)) return false
        if (!tunerWriteReg(0x1B, range.tfC)) return false
        // Crystal capacitor: librtlsdr default is XTAL_HIGH_CAP_0P.
        val cap = range.xtalCap0p
        if (!tunerWriteRegMask(0x10, cap, 0x0B)) return false
        if (!tunerWriteRegMask(0x08, 0x00, 0x3F)) return false
        if (!tunerWriteRegMask(0x09, 0x00, 0x3F)) return false
        return true
    }

    /**
     * Fractional-N PLL, ported from librtlsdr r82xx_set_pll(). Sweeps the
     * mixer divider to land the VCO in 1770–3540 MHz, then programs the
     * integer + sigma-delta fractional division off the tuner crystal.
     * Every division here uses [tunerXtalHz] — 28.8 MHz on the V4, 16 MHz
     * on a generic R828D — which is why the V4 crystal override matters.
     */
    private fun tunerSetPll(freqHz: Long): Boolean {
        val freqKhz = ((freqHz + 500) / 1000).toInt()
        var vcoMin = 1_770_000 // kHz
        var vcoMax = vcoMin * 2 // kHz
        if (freqKhz < vcoMin / 64) vcoMin /= 2
        if (freqKhz >= vcoMax / 2) vcoMax *= 2

        if (!tunerWriteRegMask(0x10, 0x00, 0x10)) return false // refdiv2 = 0
        if (!tunerWriteRegMask(0x1A, 0x00, 0x0C)) return false // autotune 128 kHz
        if (!tunerWriteRegMask(0x12, 0x80, 0xE0)) return false // VCO current 100

        // VCO fine-tune, upstream r82xx_set_pll(): read the tuner
        // status (5 bytes) and take data[4] bits 5:4. The read is
        // independent of the divider sweep, so it is done up front — a
        // failed read aborts before any divider is programmed (the three
        // setup writes above it are harmless configuration, not divider
        // programming). (Upstream performs the same read after the sweep,
        // before the fine-tune comparison below; the value is identical
        // either way. The previous version hardcoded this to 2, which
        // mistunes the divider whenever the chip reports anything else.)
        val pllStatus = tunerRead(0x00, 5) ?: return false
        val vcoFineTune = (pllStatus[4].toInt() and 0x30) shr 4

        var mixDiv = 2
        var divNum = 0
        var found = false
        while (mixDiv <= 64) {
            if (freqKhz * mixDiv >= vcoMin && freqKhz * mixDiv < vcoMax) {
                var divBuf = mixDiv
                divNum = 0
                while (divBuf > 2) {
                    divBuf = divBuf shr 1
                    divNum++
                }
                found = true
                break
            }
            mixDiv = mixDiv shl 1
        }
        if (!found) {
            lastError = "No valid PLL divider for $freqHz Hz"
            return false
        }
        val vcoPowerRef = if (isR828) 1 else 2 // upstream: R828D uses 1
        if (vcoFineTune > vcoPowerRef) divNum-- else if (vcoFineTune < vcoPowerRef) divNum++
        if (!tunerWriteRegMask(0x10, divNum shl 5, 0xE0)) return false

        val pllRef = tunerXtalHz
        val vcoFreq = freqHz * mixDiv
        val vcoDiv = (pllRef + 65536L * vcoFreq) / (2L * pllRef)
        val nint = (vcoDiv / 65536L).toInt()
        val sdm = (vcoDiv % 65536L).toInt()
        val nintMax = if (isR828) 127 else 76
        if (nint < 13 || nint > nintMax) {
            lastError = "PLL integer divider $nint out of range for $freqHz Hz"
            return false
        }
        val ni = (nint - 13) / 4
        val si = nint - 4 * ni - 13
        if (!tunerWriteReg(0x14, ni + (si shl 6))) return false
        val pwSdm = if (sdm == 0) 0x08 else 0x00
        if (!tunerWriteRegMask(0x12, pwSdm, 0x18)) return false
        if (!tunerWriteReg(0x16, sdm shr 8)) return false
        if (!tunerWriteReg(0x15, sdm and 0xFF)) return false

        // PLL lock check (status byte 2, bit 0x40). Retry once with more
        // VCO current, exactly like librtlsdr.
        repeat(2) { attempt ->
            val status = tunerRead(0x00, 3) ?: return false
            if (status.size >= 3 && (status[2].toInt() and 0x40) != 0) {
                tunerWriteRegMask(0x1A, 0x08, 0x08) // autotune 8 kHz
                return true
            }
            if (attempt == 0) {
                if (!tunerWriteRegMask(0x12, 0x60, 0xE0)) return false
            }
        }
        lastError = "Tuner PLL did not lock at $freqHz Hz"
        return false
    }

    /**
     * IF filter for a given tuner bandwidth, librtlsdr
     * r82xx_set_if_filter(). [bwHz] is normally the sample rate.
     */
    private fun tunerSetBw(bwHz: Int) {
        val hpf = ((intFreqHz - bwHz / 2) / 1000).toInt()
        val lpf = ((intFreqHz + bwHz / 2) / 1000).toInt()
        var hpCor: Int
        val cal: Int
        when {
            lpf <= 2500 -> { hpCor = 0xE0; cal = 16 * (2500 - lpf) / 500 }
            lpf <= 3100 -> { hpCor = 0xA0; cal = 16 * (3100 - lpf) / 900 }
            lpf <= 3900 -> { hpCor = 0x80; cal = 16 * (3900 - lpf) / 1300 }
            lpf <= 7100 -> { hpCor = 0x60; cal = 16 * (7100 - lpf) / 1800 }
            lpf <= 8700 -> { hpCor = 0x20; cal = 16 * (8700 - lpf) / 2400 }
            else -> { hpCor = 0x00; cal = 16 * (11000 - lpf) / 3500 }
        }
        hpCor = hpCor or when {
            hpf >= 4700 -> 0x00
            hpf >= 3800 -> 0x01
            hpf >= 3000 -> 0x02
            hpf >= 2800 -> 0x03
            hpf >= 2600 -> 0x04
            hpf >= 2400 -> 0x05
            hpf >= 2200 -> 0x06
            hpf >= 2000 -> 0x07
            hpf >= 1800 -> 0x08
            hpf >= 1600 -> 0x09
            hpf >= 1400 -> 0x0A
            else -> 0x0B
        }
        val calClamped = cal.coerceIn(0, 15)
        // Reg 0x0A low nibble: upstream r82xx_set_bandwidth() touches
        // only bit 4 of this register (mask 0x10) — the low nibble holds
        // the filter-calibration code measured in tunerCalibrateIfFilter
        // (r82xx_set_tv_standard), so it must survive a bandwidth change.
        // Use the measured code once init has run; before that (never in
        // practice — tunerSetBw is only called after a successful init),
        // fall back to the bandwidth-derived cal.
        val calNibble = if (filCalCode >= 0) filCalCode else calClamped
        tunerWriteRegMask(0x0A, 0x10 or calNibble, 0x1F)
        tunerWriteRegMask(0x0B, hpCor, 0xEF)
    }

    /**
     * Manual gain in tenths of a dB (already snapped to a table step).
     * VGA pinned at index 8; the rest is distributed alternately across
     * the LNA and mixer step tables, replaying the cumulative sums that
     * make up librtlsdr's total-gain table — so the (lna, mixer) pair for
     * a requested total is the pair librtlsdr would land on.
     * AUDIT: the LNA/mixer register encodings (low nibbles of regs 0x05 /
     * 0x07) match the r820tweak register map; confirm on hardware that
     * raising setGainDb raises the noise floor monotonically.
     */
    private fun tunerSetGain(targetTenths: Int) {
        // Manual mode (librtlsdr tuner_r82xx.c r82xx_set_gain(),
        // set_manual_gain branch): LNA auto OFF means reg 0x05 bit 4
        // SET (0x10), mixer auto OFF means reg 0x07 bit 4 CLEAR (0x00)
        // — the two auto bits go in opposite directions. Clear them the
        // wrong way and the indices below are ignored by the tuner's AGC.
        tunerWriteRegMask(0x05, 0x10, 0x10)
        tunerWriteRegMask(0x07, 0x00, 0x10)
        tunerWriteRegMask(0x0C, 0x08, 0x9F) // VGA fixed
        var lnaIdx = 0
        var mixIdx = 0
        var total = 0
        var turnLna = true
        while (total < targetTenths) {
            var advanced = false
            if (turnLna && lnaIdx < 15) {
                val step = LNA_GAIN_STEPS[lnaIdx + 1]
                if (total + step <= targetTenths) {
                    lnaIdx++
                    total += step
                    advanced = true
                }
            } else if (!turnLna && mixIdx < 15) {
                val step = MIXER_GAIN_STEPS[mixIdx + 1]
                if (total + step <= targetTenths) {
                    mixIdx++
                    total += step
                    advanced = true
                }
            }
            if (!advanced) {
                // This side cannot advance without overshooting; try the
                // other side once, then stop if neither fits.
                turnLna = !turnLna
                val otherStep = if (turnLna) {
                    if (lnaIdx < 15) LNA_GAIN_STEPS[lnaIdx + 1] else Int.MAX_VALUE
                } else {
                    if (mixIdx < 15) MIXER_GAIN_STEPS[mixIdx + 1] else Int.MAX_VALUE
                }
                if (total + otherStep > targetTenths) break
                continue
            }
            turnLna = !turnLna
        }
        tunerWriteRegMask(0x05, lnaIdx, 0x0F)
        tunerWriteRegMask(0x07, mixIdx, 0x0F)
    }

    // ============================ USB register transport ============================

    private fun fail(message: String): Boolean {
        lastError = message
        return false
    }

    /** Release a half-opened connection after an open() failure. */
    private fun openCleanup(message: String): String {
        try {
            usbInterface?.let { connection?.releaseInterface(it) }
        } catch (_: Exception) {
        }
        try {
            connection?.close()
        } catch (_: Exception) {
        }
        connection = null
        usbInterface = null
        bulkIn = null
        openFlag = false
        return message
    }

    private fun controlOut(value: Int, index: Int, data: ByteArray, len: Int): Boolean {
        val conn = connection ?: return false
        return try {
            conn.controlTransfer(CTRL_OUT, 0, value, index, data, len, CTRL_TIMEOUT_MS) == len
        } catch (_: Exception) {
            false
        }
    }

    private fun controlIn(value: Int, index: Int, len: Int): ByteArray? {
        val conn = connection ?: return null
        val buf = ByteArray(len)
        return try {
            val n = conn.controlTransfer(CTRL_IN, 0, value, index, buf, len, CTRL_TIMEOUT_MS)
            if (n == len) buf else null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Write a block register. 2-byte values go big-endian, reads come back
     * little-endian (librtlsdr rtlsdr_write_reg / rtlsdr_read_reg).
     * Must be called under [usbLock].
     */
    private fun writeReg(block: Int, addr: Int, value: Int, len: Int): Boolean {
        ctrlBuf[0] = if (len == 1) (value and 0xFF).toByte() else ((value shr 8) and 0xFF).toByte()
        if (len == 2) ctrlBuf[1] = (value and 0xFF).toByte()
        val index = (block shl 8) or 0x10
        return controlOut(addr, index, ctrlBuf, len)
    }

    private fun readReg(block: Int, addr: Int, len: Int): Int {
        val buf = controlIn(addr, block shl 8, len) ?: return -1
        return if (len == 1) {
            buf[0].toInt() and 0xFF
        } else {
            (buf[0].toInt() and 0xFF) or ((buf[1].toInt() and 0xFF) shl 8)
        }
    }

    /**
     * Demod-register write. Every write is followed by a dummy read of
     * page 0x0A reg 0x01 — without it the chip does not latch the write.
     * Must be called under [usbLock].
     */
    private fun demodWrite(page: Int, addr: Int, value: Int, len: Int): Boolean {
        val wValue = (addr shl 8) or 0x20
        val wIndex = 0x10 or page
        ctrlBuf[0] = if (len == 1) (value and 0xFF).toByte() else ((value shr 8) and 0xFF).toByte()
        if (len == 2) ctrlBuf[1] = (value and 0xFF).toByte()
        val ok = controlOut(wValue, wIndex, ctrlBuf, len)
        // Commit read; errors here are non-fatal (the write may have landed).
        try {
            controlIn((0x01 shl 8) or 0x20, 0x10 or 0x0A, 1)
        } catch (_: Exception) {
        }
        return ok
    }

    /**
     * I2C repeater switch (demod page 1 reg 0x01). Always issued as a fresh
     * wire write — caching it away broke tuner init on some dongles
     * (GopherTrunk #248). Must be called under [usbLock].
     */
    private fun setI2cRepeater(on: Boolean): Boolean =
        demodWrite(1, 0x01, if (on) 0x18 else 0x10, 1)

    // ============================ tuner I2C bridge ============================

    /**
     * Write tuner registers starting at [startReg]. Split into small
     * chunks (8 data bytes each): some dongle firmware stalls on the
     * 17-byte bursts librtlsdr sends (GopherTrunk #248). Each chunk
     * restarts with its own register address byte.
     */
    private fun tunerWrite(startReg: Int, values: ByteArray): Boolean {
        var offset = 0
        while (offset < values.size) {
            val chunk = minOf(8, values.size - offset)
            val payload = ByteArray(chunk + 1)
            payload[0] = (startReg + offset).toByte()
            values.copyInto(payload, 1, offset, offset + chunk)
            if (!i2cWriteRaw(payload)) return false
            // Keep the shadow in step with what went on the wire.
            payload.copyInto(
                tunerShadow, startReg + offset - TUNER_REG_START,
                1, chunk + 1
            )
            offset += chunk
        }
        return true
    }

    private fun tunerWriteReg(reg: Int, value: Int): Boolean {
        if (reg < TUNER_REG_START || reg >= TUNER_REG_START + TUNER_REG_COUNT) return false
        if (tunerShadow[reg - TUNER_REG_START] == value.toByte()) return true
        // Shadow updated ONLY when the I2C write succeeds: updating it
        // first would leave the cache claiming a value the chip never
        // received, and every later masked write would compute from a lie.
        val ok = i2cWriteRaw(byteArrayOf(reg.toByte(), value.toByte()))
        if (ok) tunerShadow[reg - TUNER_REG_START] = value.toByte()
        return ok
    }

    private fun tunerWriteRegMask(reg: Int, value: Int, mask: Int): Boolean {
        if (reg < TUNER_REG_START || reg >= TUNER_REG_START + TUNER_REG_COUNT) return false
        val idx = reg - TUNER_REG_START
        val cur = tunerShadow[idx].toInt() and 0xFF
        val next = (cur and mask.inv()) or (value and mask)
        if (cur == next) return true
        // Shadow updated ONLY when the I2C write succeeds (see above).
        val ok = i2cWriteRaw(byteArrayOf(reg.toByte(), next.toByte()))
        if (ok) tunerShadow[idx] = next.toByte()
        return ok
    }

    /** Raw I2C write through the RTL2832U bridge (block 6, wValue = addr). */
    private fun i2cWriteRaw(payload: ByteArray): Boolean {
        val index = (BLOCK_IIC shl 8) or 0x10
        return controlOut(tunerI2cAddr, index, payload, payload.size)
    }

    /**
     * Read [count] tuner bytes starting at [startReg]. The tuner returns
     * bit-reversed bytes; they are corrected here (librtlsdr r82xx_read).
     */
    private fun tunerRead(startReg: Int, count: Int): ByteArray? {
        // Address phase: write the register address, then read.
        if (!i2cWriteRaw(byteArrayOf(startReg.toByte()))) return null
        val raw = controlIn(tunerI2cAddr, BLOCK_IIC shl 8, count) ?: return null
        for (i in raw.indices) raw[i] = bitReverse(raw[i])
        return raw
    }

    private fun tunerReadReg(addr: Int, reg: Int): Int {
        val saved = tunerI2cAddr
        tunerI2cAddr = addr
        try {
            val data = tunerRead(reg, 1) ?: return -1
            return data[0].toInt() and 0xFF
        } finally {
            tunerI2cAddr = saved
        }
    }

    private fun bitReverse(b: Byte): Byte {
        var v = b.toInt() and 0xFF
        v = ((v and 0x55) shl 1) or ((v ushr 1) and 0x55)
        v = ((v and 0x33) shl 2) or ((v ushr 2) and 0x33)
        v = ((v and 0x0F) shl 4) or ((v ushr 4) and 0x0F)
        return v.toByte()
    }

    // ============================ GPIO ============================

    /** Configure a GPIO pin as an output (librtlsdr rtlsdr_set_gpio_output). */
    private fun setGpioOutput(gpio: Int) {
        val bit = 1 shl gpio
        val gpd = readReg(BLOCK_SYS, SYS_GPD, 1)
        if (gpd >= 0) writeReg(BLOCK_SYS, SYS_GPD, gpd and bit.inv(), 1)
        val gpoe = readReg(BLOCK_SYS, SYS_GPOE, 1)
        if (gpoe >= 0) writeReg(BLOCK_SYS, SYS_GPOE, gpoe or bit, 1)
        gpio5IsOutput = gpio == 5
    }

    /** Drive a GPIO output pin high/low (librtlsdr rtlsdr_set_gpio_bit). */
    private fun setGpioBit(gpio: Int, high: Boolean) {
        if (gpio == 5 && !gpio5IsOutput) setGpioOutput(5)
        val bit = 1 shl gpio
        val gpo = readReg(BLOCK_SYS, SYS_GPO, 1)
        if (gpo < 0) return
        val next = if (high) gpo or bit else gpo and bit.inv()
        writeReg(BLOCK_SYS, SYS_GPO, next, 1)
    }
}
