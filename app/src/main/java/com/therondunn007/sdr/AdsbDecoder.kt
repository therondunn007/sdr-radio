package com.therondunn007.sdr

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Mode S / ADS-B (1090 MHz) decoder.
 *
 * Input: interleaved unsigned 8-bit I/Q at [SdrConfig.ADSB_SAMPLE_RATE]
 * (2,400,000 samples/sec) from an RTL-SDR dongle. Pipeline:
 * magnitude envelope -> Mode S preamble detection -> PPM bit slicing at
 * 1 Mbps -> CRC-24 check -> frame parsing (DF17/DF18 extended squitter,
 * DF5/DF21 identity replies for squawk).
 *
 * References:
 * - ICAO Doc 9871 (Mode S / ADS-B), RTCA DO-260B (CPR, velocity).
 * - Junzi Sun, "The 1090MHz Riddle" (mode-s.org) for field layouts.
 * - dump1090 (flightaware/mutability) mode_s.c / mode_ac.c for the
 *   CRC-24 polynomial, the 12-bit altitude field, the Gillham decode
 *   (decodeID13Field / ModeAToModeC) and the DF5/DF21 identity field.
 *
 * UNTESTED ON REAL HARDWARE: the demodulator (preamble thresholds, PPM
 * slicing) has never seen a real 1090 MHz signal in this environment —
 * there is no dongle and no usable phone/emulator here. The CRC gate is
 * the real filter against false decodes, and the pure parsing/CPR/CRC
 * code is verified against published test vectors by a JVM test (see
 * /tmp/adsb-test). Theron's phone + a real dongle is the only true test.
 */
class AdsbDecoder {

    /** One decoded ADS-B / Mode S frame. Null fields were not in the frame. */
    data class AdsbFrame(
        val icao: String, // 24-bit hex, uppercase
        val df: Int,
        val callsign: String? = null,
        val altitudeFt: Int? = null,
        val lat: Double? = null,
        val lon: Double? = null,
        val speedKts: Double? = null,
        val headingDeg: Double? = null,
        val verticalRateFpm: Int? = null,
        val squawk: String? = null
    )

    companion object {
        /** Mode S CRC-24 generator polynomial (ICAO Doc 9871). */
        const val CRC_POLY = 0xFFF409

        /** 2^17 — CPR coordinate resolution. */
        private const val CPR_SCALE = 131072.0

        /** CPR latitude zones (DO-260B). */
        private const val CPR_NZ = 15.0

        // ---- Preamble / PPM demodulation constants (2.4 Msps) ----
        // A Mode S preamble is 8 us: pulses at 0-0.5, 1.0-1.5, 3.5-4.0 and
        // 4.5-5.0 us. At 2.4 Msps the sample centres fall on:
        //   pulse samples (offsets): 0, 2, 3, 8, 9, 11
        //   quiet samples (offsets): 1, 4, 5, 6, 7, 10, 12, 13
        // Data starts at 8 us (sample offset 19). Each bit is 1 us
        // (2.4 samples); PPM: pulse in the first half = 1, second half = 0.
        // First-half sample for bit j: floor(19.3 + 2.4*j) = (198+24*j)/10.
        // Second-half sample for bit j: floor(20.5 + 2.4*j) = (210+24*j)/10.
        private val PREAMBLE_PULSE_OFFSETS = intArrayOf(0, 2, 3, 8, 9, 11)
        private val PREAMBLE_QUIET_OFFSETS = intArrayOf(1, 4, 5, 6, 7, 10, 12, 13)

        /** Absolute magnitude floor for a preamble pulse. Initial value,
         *  untested on real hardware; the CRC gate rejects false hits. */
        private const val PREAMBLE_MIN_MAG = 40

        /** Samples in a 56-bit frame (8 us preamble + 56 us data). */
        private const val SHORT_FRAME_SAMPLES = 154

        /** Samples in a 112-bit frame (8 us preamble + 112 us data). */
        private const val LONG_FRAME_SAMPLES = 288

        /**
         * CRC-24 over the first [len] bytes, MSB-first, init 0.
         * (dump1090 modesChecksum / ICAO Doc 9871 generator 0xFFF409.)
         * For a DF17/DF18 frame the result must equal the last 24 bits.
         */
        fun crc24(bytes: ByteArray, len: Int): Int {
            var crc = 0
            for (i in 0 until len) {
                val b = bytes[i].toInt() and 0xFF
                for (bit in 7 downTo 0) {
                    val feedback = ((crc ushr 23) and 1) xor ((b ushr bit) and 1)
                    crc = (crc shl 1) and 0xFFFFFF
                    if (feedback == 1) crc = crc xor CRC_POLY
                }
            }
            return crc
        }

        /**
         * CPR NL function (number of longitude zones) — ICAO Doc 9871 /
         * RTCA DO-260B §2.2.3.2.3.2. Exact per spec, no approximation.
         */
        fun nl(latDeg: Double): Int {
            if (latDeg == 0.0) return 59
            val aLat = abs(latDeg)
            if (aLat == 87.0) return 2
            if (aLat > 87.0) return 1
            val a = 1.0 - cos(Math.PI / (2.0 * CPR_NZ))
            val cosLat = cos(Math.PI / 180.0 * aLat)
            val b = cosLat * cosLat
            // Clamp: rounding could push (1 - a/b) a hair above 1.0 near 87 deg.
            return floor(2.0 * Math.PI / acos(min(1.0, 1.0 - a / b))).toInt()
        }

        /**
         * GLOBAL CPR decode (DO-260B) from one even and one odd frame.
         * [evenLat]/[evenLon]/[oddLat]/[oddLon] are the raw 17-bit CPR
         * values (0..131071). [evenNewer] selects which frame's latitude
         * zone math is used — the newer frame's latitude wins.
         * Returns null when the pair is inconsistent (NL check fails).
         * Does NOT check pair age — the caller must enforce the 10 s rule.
         */
        fun cprGlobalDecode(
            evenLat: Int, evenLon: Int, oddLat: Int, oddLon: Int, evenNewer: Boolean
        ): Pair<Double, Double>? {
            val latE = evenLat / CPR_SCALE
            val lonE = evenLon / CPR_SCALE
            val latO = oddLat / CPR_SCALE
            val lonO = oddLon / CPR_SCALE
            // DO-260B: j = floor(59*latE - 60*latO + 1/2)
            val j = floor(59.0 * latE - 60.0 * latO + 0.5).toInt()
            var latEven = (360.0 / 60.0) * (Math.floorMod(j, 60) + latE)
            var latOdd = (360.0 / 59.0) * (Math.floorMod(j, 59) + latO)
            if (latEven >= 270.0) latEven -= 360.0
            if (latOdd >= 270.0) latOdd -= 360.0
            // Mandatory NL consistency check — discard the pair if it fails.
            if (nl(latEven) != nl(latOdd)) return null
            // Range check: after the wrap a latitude can still be
            // impossible (e.g. 200 deg) — latitudes outside [-90, 90]
            // are rejected, never reported as a position.
            if (latEven < -90.0 || latEven > 90.0 ||
                latOdd < -90.0 || latOdd > 90.0
            ) return null
            val decoded = if (evenNewer) {
                val ni = max(nl(latEven), 1)
                val m = floor(lonE * (ni - 1) - lonO * ni + 0.5).toInt()
                var lon = (360.0 / ni) * (Math.floorMod(m, ni) + lonE)
                if (lon >= 180.0) lon -= 360.0
                Pair(latEven, lon)
            } else {
                val nlOdd = nl(latOdd)
                val ni = max(nlOdd - 1, 1)
                val m = floor(lonE * (nlOdd - 1) - lonO * nlOdd + 0.5).toInt()
                var lon = (360.0 / ni) * (Math.floorMod(m, ni) + lonO)
                if (lon >= 180.0) lon -= 360.0
                Pair(latOdd, lon)
            }
            // Longitude is wrapped into [-180, 180) above, but check it
            // explicitly so an impossible value can never leak out.
            if (decoded.second < -180.0 || decoded.second > 180.0) return null
            return decoded
        }

        /**
         * De-interleave a 13-bit Gillham field (dump1090 decodeID13Field).
         * Input bit order (MSB first): C1 A1 C2 A2 C4 A4 X B1 D1 B2 D2 B4 D4.
         * Output ("hexGillham") packs the four octal digits as nibbles:
         * bits 12-14 = A, 8-10 = B, 4-6 = C, 0-2 = D, so printing it as
         * %04x gives the squawk (e.g. 0x1200 -> "1200").
         */
        fun decodeId13Field(field: Int): Int {
            var hexGillham = 0
            if (field and 0x1000 != 0) hexGillham = hexGillham or 0x0010 // C1
            if (field and 0x0800 != 0) hexGillham = hexGillham or 0x1000 // A1
            if (field and 0x0400 != 0) hexGillham = hexGillham or 0x0020 // C2
            if (field and 0x0200 != 0) hexGillham = hexGillham or 0x2000 // A2
            if (field and 0x0100 != 0) hexGillham = hexGillham or 0x0040 // C4
            if (field and 0x0080 != 0) hexGillham = hexGillham or 0x4000 // A4
            // bit 6 (0x0040) is X / M — ignored.
            if (field and 0x0020 != 0) hexGillham = hexGillham or 0x0100 // B1
            if (field and 0x0010 != 0) hexGillham = hexGillham or 0x0001 // D1
            if (field and 0x0008 != 0) hexGillham = hexGillham or 0x0200 // B2
            if (field and 0x0004 != 0) hexGillham = hexGillham or 0x0002 // D2
            if (field and 0x0002 != 0) hexGillham = hexGillham or 0x0400 // B4
            if (field and 0x0001 != 0) hexGillham = hexGillham or 0x0004 // D4
            return hexGillham
        }

        /**
         * Gillham-coded altitude -> altitude in 100-ft steps
         * (dump1090 mode_ac.c ModeAToModeC, verbatim logic).
         * Input format: 00:A4:A2:A1:00:B4:B2:B1:00:C4:C2:C1:00:D4:D2:D1
         * (the output of [decodeId13Field]). Returns -9999 when the code
         * is invalid (illegal bits set, or C bits all zero).
         */
        fun modeAToModeC(modeA: Int): Int {
            var fiveHundreds = 0
            var oneHundreds = 0
            // 0xFFFF8889 as signed Int is -30583; D1 set is illegal, and
            // the C bits (0x00F0) must not all be zero.
            if ((modeA and -30583) != 0 || (modeA and 0x000000F0) == 0) return -9999
            if (modeA and 0x0010 != 0) oneHundreds = oneHundreds xor 0x007 // C1
            if (modeA and 0x0020 != 0) oneHundreds = oneHundreds xor 0x003 // C2
            if (modeA and 0x0040 != 0) oneHundreds = oneHundreds xor 0x001 // C4
            // Remove 7s from OneHundreds (7 -> 5, 5 -> 7).
            if ((oneHundreds and 5) == 5) oneHundreds = oneHundreds xor 2
            if (oneHundreds > 5) return -9999
            // D1 (0x0001) is never used for altitude.
            if (modeA and 0x0002 != 0) fiveHundreds = fiveHundreds xor 0x0FF // D2
            if (modeA and 0x0004 != 0) fiveHundreds = fiveHundreds xor 0x07F // D4
            if (modeA and 0x1000 != 0) fiveHundreds = fiveHundreds xor 0x03F // A1
            if (modeA and 0x2000 != 0) fiveHundreds = fiveHundreds xor 0x01F // A2
            if (modeA and 0x4000 != 0) fiveHundreds = fiveHundreds xor 0x00F // A4
            if (modeA and 0x0100 != 0) fiveHundreds = fiveHundreds xor 0x007 // B1
            if (modeA and 0x0200 != 0) fiveHundreds = fiveHundreds xor 0x003 // B2
            if (modeA and 0x0400 != 0) fiveHundreds = fiveHundreds xor 0x001 // B4
            if (fiveHundreds and 1 != 0) oneHundreds = 6 - oneHundreds
            return fiveHundreds * 5 + oneHundreds - 13
        }

        /**
         * Decode the 12-bit altitude field of a DF17/DF18 airborne
         * position message (dump1090 decodeAC12Field).
         * Q bit (field bit 4) set: 25-ft steps, alt = 25*N - 1000.
         * Q bit clear: Gillham Gray code, 100-ft steps.
         * Returns null when the Gillham code is invalid.
         */
        fun decodeAc12Field(field: Int): Int? {
            if (field and 0x10 != 0) {
                // N is the 11-bit value with the Q bit removed.
                val n = ((field and 0x0FE0) shr 1) or (field and 0x000F)
                return n * 25 - 1000
            }
            // Make a 13-bit Gillham field by inserting M=0 at bit 6.
            val n13 = ((field and 0x0FC0) shl 1) or (field and 0x003F)
            val modeC = modeAToModeC(decodeId13Field(n13))
            if (modeC < -12) return null
            return modeC * 100
        }

        /**
         * Decode the 13-bit altitude code of a DF0/DF4/DF16/DF20
         * surveillance reply (ICAO Doc 9871; dump1090 decodeAC13Field;
         * "The 1090MHz Riddle"). Field layout, MSB first (message
         * bits 20-32):
         *   C1 A1 C2 A2 C4 A4 M B1 Q B2 D2 B4 D4
         * M is field bit 6, Q is field bit 4. M=0: the remaining 12
         * bits are the same altitude code [decodeAc12Field] takes
         * (Q set = 25-ft steps, Q clear = Gillham 100-ft steps) —
         * the M bit is stripped and the 12-bit field decoded. M=1:
         * the remaining 12 bits are altitude in metres (Q must be 0;
         * M=1/Q=1 is an invalid combination). Returns null when the
         * code carries no usable altitude (all zero, invalid Gillham,
         * or M=1/Q=1).
         */
        fun decodeAc13Field(field13: Int): Int? {
            val mBit = field13 and 0x40 != 0
            if (!mBit) {
                // Strip the M bit (bit 6) -> the 12-bit code.
                val field12 = ((field13 and 0x1F80) ushr 1) or (field13 and 0x003F)
                return decodeAc12Field(field12)
            }
            // Metric altitude: 12-bit value in metres (M removed).
            if (field13 and 0x10 != 0) return null // M=1/Q=1: invalid
            val metres = ((field13 and 0x1F80) ushr 1) or (field13 and 0x003F)
            if (metres == 0) return null
            return (metres * 328084) / 100000 // metres -> feet, integer math
        }

        /** 13-bit Gillham identity field -> 4-digit squawk string ("1200"). */
        fun squawkFromId13(field: Int): String {
            val g = decodeId13Field(field)
            val a = (g shr 12) and 7
            val b = (g shr 8) and 7
            val c = (g shr 4) and 7
            val d = g and 7
            return "$a$b$c$d"
        }

        private fun getBit(data: ByteArray, bit: Int): Int =
            ((data[bit / 8].toInt() and 0xFF) ushr (7 - (bit % 8))) and 1

        private fun getBits(data: ByteArray, start: Int, len: Int): Int {
            var v = 0
            for (i in 0 until len) v = (v shl 1) or getBit(data, start + i)
            return v
        }
    }

    // ---- CPR pair state (one even + one odd frame per ICAO) ----
    private data class CprEntry(
        val latCpr: Int, val lonCpr: Int, val altFt: Int?, val timeMs: Long
    )

    private val cprEven = HashMap<String, CprEntry>()
    private val cprOdd = HashMap<String, CprEntry>()

    /**
     * ICAO addresses seen in DF17/DF18 frames. DF4/DF5/DF20/DF21
     * replies do NOT carry the ICAO in the clear — their last 24 bits
     * are CRC XOR ICAO (ICAO Doc 9871) — so such a reply can only be
     * attributed to an aircraft whose ICAO is already known (dump1090
     * does the same with its ICAO cache). Capped; oldest entries are
     * dropped first.
     */
    private val knownIcaos = LinkedHashSet<String>()

    // ---- Demodulator working state (buffers reused, no per-call alloc) ----
    private var mag = IntArray(8192)
    private var magLen = 0
    private var scanPos = 0

    /**
     * Feed interleaved unsigned 8-bit I/Q ([len] bytes) at 2.4 Msps.
     * Returns every frame decoded from this chunk (usually zero or one).
     * Frames split across chunk boundaries are held in the carry buffer
     * and completed on the next call.
     */
    fun feedIq(iq: ByteArray, len: Int): List<AdsbFrame> {
        val out = ArrayList<AdsbFrame>()
        val nSamples = len / 2
        if (nSamples <= 0) return out
        ensureMagCapacity(magLen + nSamples)
        // Magnitude envelope: |I-127| + |Q-127| (dump1090-style, cheap).
        for (s in 0 until nSamples) {
            val i = (iq[s * 2].toInt() and 0xFF) - 127
            val q = (iq[s * 2 + 1].toInt() and 0xFF) - 127
            mag[magLen++] = abs(i) + abs(q)
        }
        while (scanPos + 19 <= magLen) {
            if (mag[scanPos] < PREAMBLE_MIN_MAG) {
                scanPos++
                continue
            }
            if (!preambleAt(scanPos)) {
                scanPos++
                continue
            }
            // Preamble found — need at least a 56-bit frame's worth.
            if (scanPos + SHORT_FRAME_SAMPLES > magLen) break // wait for more data
            val first56 = decodeBits(scanPos, 56)
            val df = (first56[0].toInt() and 0xFF) ushr 3
            val isLong = (df and 0x10) != 0
            if (isLong) {
                if (scanPos + LONG_FRAME_SAMPLES > magLen) break // wait for more data
                val frame = parseFrame(decodeBits(scanPos, 112))
                if (frame != null) out.add(frame)
                // On CRC failure step 1 sample so a real frame starting
                // just after this false preamble is not skipped.
                scanPos += if (frame != null) LONG_FRAME_SAMPLES else 1
            } else {
                val frame = parseFrame(first56)
                if (frame != null) out.add(frame)
                scanPos += if (frame != null) SHORT_FRAME_SAMPLES else 1
            }
        }
        // Compact: drop consumed samples, keep the unprocessed tail.
        if (scanPos > 0) {
            val remaining = magLen - scanPos
            if (remaining > 0) mag.copyInto(mag, 0, scanPos, magLen)
            magLen = remaining
            scanPos = 0
        }
        // Safety cap: if nothing decodable arrived for a very long time,
        // drop the oldest half rather than growing without bound.
        if (magLen > 1 shl 16) {
            val drop = magLen / 2
            mag.copyInto(mag, 0, drop, magLen)
            magLen -= drop
        }
        return out
    }

    private fun ensureMagCapacity(needed: Int) {
        if (needed <= mag.size) return
        var size = mag.size
        while (size < needed) size *= 2
        val grown = IntArray(size)
        mag.copyInto(grown, 0, 0, magLen)
        mag = grown
    }

    /** Preamble pattern check at magnitude offset [i] (see constants). */
    private fun preambleAt(i: Int): Boolean {
        var pulse = Int.MAX_VALUE
        for (o in PREAMBLE_PULSE_OFFSETS) pulse = min(pulse, mag[i + o])
        var quiet = 0
        for (o in PREAMBLE_QUIET_OFFSETS) quiet = max(quiet, mag[i + o])
        // Pulses must stand clearly above the gaps between them.
        return pulse >= PREAMBLE_MIN_MAG && pulse * 2 > quiet * 3 && pulse - quiet >= 16
    }

    /** PPM bit slicing: pulse in first half = 1, in second half = 0. */
    private fun decodeBits(startSample: Int, nBits: Int): ByteArray {
        val out = ByteArray(nBits / 8)
        for (j in 0 until nBits) {
            val first = startSample + (198 + 24 * j) / 10
            val second = startSample + (210 + 24 * j) / 10
            if (mag[first] > mag[second]) {
                out[j / 8] = (out[j / 8].toInt() or (0x80 ushr (j % 8))).toByte()
            }
        }
        return out
    }

    /**
     * Shared frame-parsing entry point. [bytes] is one full Mode S frame:
     * 14 bytes for DF17/DF18/DF20/DF21 (112 bit), 7 bytes for DF4/DF5
     * (56 bit). Returns null for bad CRC/AP, unknown DF/type, or a
     * DF4/DF5/DF20/DF21 whose aircraft has never been seen in a
     * DF17/DF18 (see [knownIcaos]).
     */
    fun parseFrame(bytes: ByteArray): AdsbFrame? {
        if (bytes.size != 7 && bytes.size != 14) return null
        val df = (bytes[0].toInt() and 0xFF) ushr 3
        if (bytes.size == 14) {
            if (df != 17 && df != 18 && df != 20 && df != 21) return null
            // KNOWN v1.0 LIMIT: DF16 (long air-air surveillance, TCAS)
            // is not decoded — it carries altitude in the same 13-bit
            // AC field as DF20, but its MV field (ACAS resolution
            // advisories) is out of scope for the ADS-B display.
            // DF24 (Comm-D / ELM) is not decoded either. Both are
            // ignored gracefully here.
            val parity = ((bytes[11].toInt() and 0xFF) shl 16) or
                ((bytes[12].toInt() and 0xFF) shl 8) or
                (bytes[13].toInt() and 0xFF)
            if (df == 17 || df == 18) {
                if (crc24(bytes, 11) != parity) return null
                val icao = icaoString(bytes)
                rememberIcao(icao)
                return parseExtendedSquitter(bytes, df, icao)
            }
            // DF20/DF21 (112-bit Comm-B replies): the last 24 bits
            // are NOT a plain CRC — they are AP = CRC(first 88 bits)
            // XOR ICAO (ICAO Doc 9871), so the aircraft is identified
            // by testing each ICAO already seen in a DF17/DF18 frame,
            // exactly as for the short DF4/DF5 replies below. A plain
            // CRC check here would reject every DF20/DF21.
            val crc = crc24(bytes, 11)
            for (icao in knownIcaos) {
                val addr = icao.toInt(16)
                if ((crc xor addr) != parity) continue
                // The 13-bit AC/ID field sits at message bits 20-32
                // in both DF20 and DF21, the same byte positions as
                // in the short DF4/DF5 replies below.
                val field13 = (((bytes[2].toInt() and 0xFF) shl 8) or
                    (bytes[3].toInt() and 0xFF)) and 0x1FFF
                return if (df == 21) {
                    // Identity reply: 13-bit Gillham field -> squawk.
                    if (field13 == 0) null // no identity information
                    else AdsbFrame(
                        icao = icao, df = df, squawk = squawkFromId13(field13)
                    )
                } else {
                    // Altitude reply: 13-bit AC field -> feet. The
                    // MB field (56 bits, a BDS register whose number
                    // only the interrogator knows) is not decoded.
                    AdsbFrame(
                        icao = icao, df = df,
                        altitudeFt = decodeAc13Field(field13)
                    )
                }
            }
            return null // valid-looking reply, but from an unknown aircraft
        }
        // 56-bit short frame: DF4 (altitude) and DF5 (identity)
        // replies. Layout (ICAO Doc 9871): DF(5) FS(3) DR(5) UM(6)
        // AC/ID(13, message bits 20-32) AP(24). The ICAO is NOT in the
        // message — AP = CRC(first 32 bits) XOR ICAO — so attribute it
        // by testing the ICAOs already seen in DF17/DF18 frames.
        // A real DF21 is a 112-bit Comm-B reply and never arrives
        // here; the df==21 case below only matches a (non-standard)
        // 56-bit frame that claims DF21, kept for the JVM test vectors.
        if (df != 4 && df != 5 && df != 21) return null
        val field13 = (((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)) and 0x1FFF
        val crc = crc24(bytes, 4)
        val ap = ((bytes[4].toInt() and 0xFF) shl 16) or
            ((bytes[5].toInt() and 0xFF) shl 8) or
            (bytes[6].toInt() and 0xFF)
        for (icao in knownIcaos) {
            val addr = icao.toInt(16)
            if ((crc xor addr) == ap) {
                return if (df == 4) {
                    AdsbFrame(
                        icao = icao, df = df,
                        altitudeFt = decodeAc13Field(field13)
                    )
                } else {
                    if (field13 == 0) return null // no identity information
                    AdsbFrame(
                        icao = icao, df = df, squawk = squawkFromId13(field13)
                    )
                }
            }
        }
        return null // valid-looking reply, but from an unknown aircraft
    }

    private fun icaoString(bytes: ByteArray): String {
        val sb = StringBuilder(6)
        for (i in 1..3) {
            val b = bytes[i].toInt() and 0xFF
            sb.append("0123456789ABCDEF"[b ushr 4])
            sb.append("0123456789ABCDEF"[b and 0x0F])
        }
        return sb.toString()
    }

    private fun rememberIcao(icao: String) {
        if (!knownIcaos.add(icao)) return
        if (knownIcaos.size > 512) {
            val it = knownIcaos.iterator()
            if (it.hasNext()) {
                it.next()
                it.remove()
            }
        }
    }

    /** Parse the 56-bit ME field of a CRC-valid DF17/DF18 frame. */
    private fun parseExtendedSquitter(bytes: ByteArray, df: Int, icao: String): AdsbFrame? {
        val me = bytes.copyOfRange(4, 11)
        val tc = getBits(me, 0, 5)
        when (tc) {
            in 1..4 -> {
                // Aircraft identification (BDS 0,8): 8 chars x 6 bits.
                // Charset: 1-26 A-Z, 32 space, 48-57 0-9 (ICAO Doc 9871).
                val sb = StringBuilder(8)
                for (c in 0 until 8) {
                    val idx = getBits(me, 8 + c * 6, 6)
                    sb.append(
                        when (idx) {
                            in 1..26 -> 'A' + (idx - 1)
                            32 -> ' '
                            in 48..57 -> '0' + (idx - 48)
                            // Invalid charset index: show a space, never
                            // a '#' — '#' is not a callsign character.
                            else -> ' '
                        }
                    )
                }
                val callsign = sb.toString().trimEnd(' ').ifEmpty { null }
                return AdsbFrame(icao = icao, df = df, callsign = callsign)
            }
            in 5..8 -> {
                // Surface position (BDS 0,6). v1.0 decodes AIRBORNE
                // positions only; a surface frame still registers the
                // aircraft (ICAO known) but carries no usable position.
                return AdsbFrame(icao = icao, df = df)
            }
            in 9..18 -> {
                // Airborne position (BDS 0,5): SS(2) SAF(1) ALT(12)
                // T(1) F(1) LAT-CPR(17) LON-CPR(17).
                val altFt = decodeAc12Field(getBits(me, 8, 12))
                val odd = getBit(me, 21) == 1
                val latCpr = getBits(me, 22, 17)
                val lonCpr = getBits(me, 39, 17)
                val now = System.currentTimeMillis()
                val entry = CprEntry(latCpr, lonCpr, altFt, now)
                if (cprEven.size + cprOdd.size > 512) {
                    cprEven.clear()
                    cprOdd.clear()
                }
                val evenEntry: CprEntry?
                val oddEntry: CprEntry?
                if (!odd) {
                    cprEven[icao] = entry
                    evenEntry = entry
                    oddEntry = cprOdd[icao]
                } else {
                    cprOdd[icao] = entry
                    evenEntry = cprEven[icao]
                    oddEntry = entry
                }
                if (evenEntry == null || oddEntry == null) {
                    // No pair yet — report altitude, no position.
                    return AdsbFrame(icao = icao, df = df, altitudeFt = altFt)
                }
                // CPR pairs must be within 10 s (DO-260B).
                if (abs(evenEntry.timeMs - oddEntry.timeMs) > 10_000L) {
                    return AdsbFrame(icao = icao, df = df, altitudeFt = altFt)
                }
                val evenNewer = evenEntry.timeMs >= oddEntry.timeMs
                val pos = cprGlobalDecode(
                    evenEntry.latCpr, evenEntry.lonCpr,
                    oddEntry.latCpr, oddEntry.lonCpr, evenNewer
                ) ?: return AdsbFrame(icao = icao, df = df, altitudeFt = altFt)
                // Altitude from the newer of the two frames.
                val newAlt = if (evenNewer) evenEntry.altFt else oddEntry.altFt
                return AdsbFrame(
                    icao = icao, df = df, altitudeFt = newAlt,
                    lat = pos.first, lon = pos.second
                )
            }
            19 -> return parseVelocity(me, df, icao)
            // KNOWN v1.0 LIMITS (ignored gracefully, never guessed):
            // TC 28 (aircraft status: emergency/priority + squawk,
            // BDS 0,8 subtype) is not decoded — the squawk it carries
            // is only picked up from DF5/DF21 replies. TC 20-22
            // (airborne GNSS / surface GNSS positions) are not
            // decoded — only the barometric TC 9-18 positions are.
            // TC 0, 23-27, 29-31 are reserved/undefined.
            else -> return null
        }
    }

    /**
     * Airborne velocity (BDS 0,9, TC 19) — ICAO Doc 9871 Table A-2-9.
     * ME bits (1-based): TC 1-5, ST 6-8, IC 9, IFR 10, NACv 11-13,
     * subtype data 14-35, VrSrc 36, S-Vr 37, Vr 38-46, RESV 47-48,
     * SDif 49, DAlt 50-56.
     * Subtypes 1/2: S-EW 14, V-EW 15-24, S-NS 25, V-NS 26-35
     * (ground-speed components; value 0 = unavailable; subtype 2 is
     * 4 kt per unit, subtype 1 is 1 kt per unit).
     * Subtypes 3/4: heading status 14, magnetic heading 15-24
     * (360/1024 deg per unit), airspeed type 25, airspeed 26-35.
     * Vertical rate: (Vr - 1) * 64 ft/min, sign from S-Vr; Vr = 0
     * means no vertical-rate information.
     */
    private fun parseVelocity(me: ByteArray, df: Int, icao: String): AdsbFrame? {
        val st = getBits(me, 5, 3)
        var speedKts: Double? = null
        var headingDeg: Double? = null
        when (st) {
            1, 2 -> {
                val vEwRaw = getBits(me, 14, 10)
                val vNsRaw = getBits(me, 25, 10)
                if (vEwRaw != 0 && vNsRaw != 0) {
                    val scale = if (st == 2) 4.0 else 1.0
                    val vEw = (if (getBit(me, 13) == 1) -1.0 else 1.0) *
                        (vEwRaw - 1) * scale
                    val vNs = (if (getBit(me, 24) == 1) -1.0 else 1.0) *
                        (vNsRaw - 1) * scale
                    speedKts = hypot(vEw, vNs)
                    headingDeg = (Math.toDegrees(atan2(vEw, vNs)) + 360.0) % 360.0
                }
            }
            3, 4 -> {
                if (getBit(me, 13) == 1) {
                    headingDeg = getBits(me, 14, 10) * 360.0 / 1024.0
                }
                val asRaw = getBits(me, 25, 10)
                if (asRaw != 0) {
                    speedKts = (asRaw - 1) * (if (st == 4) 4.0 else 1.0)
                }
            }
            else -> return null // subtypes 0, 5-7: reserved
        }
        val vrRaw = getBits(me, 37, 9)
        val verticalRateFpm = if (vrRaw == 0) null else {
            (if (getBit(me, 36) == 1) -1 else 1) * (vrRaw - 1) * 64
        }
        return AdsbFrame(
            icao = icao, df = df, speedKts = speedKts,
            headingDeg = headingDeg, verticalRateFpm = verticalRateFpm
        )
    }
}
