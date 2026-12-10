package com.therondunn007.sdr

import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sin

/**
 * Demo / simulated traffic for DEMO mode: 6 synthetic aircraft flying
 * around Theron's home, with no dongle plugged in.
 *
 * The demo exercises the REAL decode path end to end: it builds genuine
 * DF17 byte frames (DF17 + CA + ICAO + ME + CRC-24 parity), turns them
 * into synthetic 1090 MHz IQ (Mode S preamble + PPM-modulated data at
 * 2.4 Msps, see [framesToIq]) and passes that IQ through
 * [AdsbDecoder.feedIq] into the tracker — the same entry point real
 * dongle samples take. Positions are sent as even/odd CPR frame pairs,
 * so the real global-CPR decode produces the positions. Callsigns go
 * out as BDS 0,8 frames and velocities as BDS 0,9 subtype-1 frames.
 *
 * The synthetic IQ is clean (no noise, no multipath, no overlapping
 * replies), so it proves the demodulator + parser + tracker chain
 * works — it does NOT prove the preamble thresholds or PPM slicing
 * will lock onto a real, noisy 1090 MHz signal. That still needs
 * Theron's phone + a real dongle.
 *
 * Runs on its own daemon thread, about one position pair + one velocity
 * frame per aircraft per second. [stop] terminates it cleanly.
 */
object DemoTraffic {

    private data class DemoPlane(
        var lat: Double,
        var lon: Double,
        val headingDeg: Double,
        val speedKts: Double,
        val altFt: Int,
        val callsign: String,
        val icao: Int, // 24-bit address
        val startLat: Double,
        val startLon: Double
    )

    private val PLANES = listOf(
        DemoPlane(30.55, -85.90, 95.0, 430.0, 35000, "DAL1234", 0xA12345, 30.55, -85.90),
        DemoPlane(30.10, -85.30, 270.0, 380.0, 28000, "AAL567", 0xA23456, 30.10, -85.30),
        DemoPlane(30.85, -85.40, 180.0, 460.0, 38000, "UAL890", 0xA34567, 30.85, -85.40),
        DemoPlane(29.90, -86.10, 45.0, 250.0, 12000, "SWA4321", 0xA45678, 29.90, -86.10),
        DemoPlane(30.40, -85.10, 315.0, 410.0, 33000, "JBU2468", 0xA56789, 30.40, -85.10),
        DemoPlane(30.25, -86.35, 135.0, 290.0, 8000, "FFT1357", 0xA6789A, 30.25, -86.35)
    )

    /** Quiet samples between two synthetic frames (~20 us at 2.4 Msps). */
    private const val FRAME_GAP_SAMPLES = 48

    @Volatile
    private var running = false
    private var thread: Thread? = null

    fun start(decoder: AdsbDecoder, tracker: AircraftTracker) {
        if (running) return
        running = true
        thread = Thread({ runLoop(decoder, tracker) }, "DemoTraffic").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        val t = thread
        thread = null
        t?.interrupt()
        try {
            t?.join(2000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun runLoop(decoder: AdsbDecoder, tracker: AircraftTracker) {
        // Callsigns once up front (re-sent every ~30 s below).
        var tick = 0
        try {
            sendCallsigns(decoder, tracker)
        } catch (_: Exception) {
            // A bad first batch must not kill the demo thread.
        }
        while (running) {
            try {
                Thread.sleep(1000)
            } catch (_: InterruptedException) {
                break
            }
            if (!running) break
            tick++
            try {
                val frames = ArrayList<ByteArray>()
                for (p in PLANES) {
                    move(p)
                    // Even + odd CPR position pair: the decoder needs both
                    // within 10 s to produce a global-CPR position.
                    frames.add(positionFrame(p, false))
                    frames.add(positionFrame(p, true))
                    frames.add(velocityFrame(p))
                }
                if (tick % 30 == 0) {
                    for (p in PLANES) frames.add(callsignFrame(p))
                }
                feedFrames(decoder, tracker, frames)
                tracker.prune(System.currentTimeMillis())
            } catch (_: Exception) {
                // One bad tick (bad frame, bad IQ, bad tracker state)
                // must never kill the demo thread — skip it and carry on.
            }
        }
    }

    private fun sendCallsigns(decoder: AdsbDecoder, tracker: AircraftTracker) {
        feedFrames(decoder, tracker, PLANES.map { callsignFrame(it) })
    }

    /**
     * Decode a batch of built DF17 frames through the real IQ path:
     * synthesise 1090 MHz IQ for the frames and feed it to
     * [AdsbDecoder.feedIq], then merge every decoded frame into the
     * tracker. Same entry point as real dongle samples.
     */
    private fun feedFrames(
        decoder: AdsbDecoder, tracker: AircraftTracker, frames: List<ByteArray>
    ) {
        if (frames.isEmpty()) return
        val iq = framesToIq(frames)
        for (f in decoder.feedIq(iq, iq.size)) {
            tracker.onFrame(f)
        }
    }

    /**
     * Turn built 112-bit DF17 frames into synthetic 1090 MHz IQ
     * (unsigned 8-bit I/Q at 2.4 Msps): Mode S preamble (pulses at 0,
     * 1, 3.5, 4.5 us) followed by PPM data bits (pulse in the first
     * half of the 1 us bit slot = 1, second half = 0), with a short
     * quiet gap between frames. Pulse magnitude 120, quiet 5 — the
     * same shape the JVM test's synthIq uses, so the decoder's
     * preamble/PPM code sees exactly what a clean transponder reply
     * looks like. No noise is added: this proves the chain works, not
     * that it locks onto a noisy real signal.
     */
    private fun framesToIq(frames: List<ByteArray>): ByteArray {
        val perFrame = 288 + FRAME_GAP_SAMPLES
        val iq = ByteArray(frames.size * perFrame * 2)
        var sample = 0
        for (frame in frames) {
            for (k in 0 until 288) {
                val tUs = (k + 0.5) / 2.4
                val mag = if (inPulse(frame, tUs)) 120 else 5
                iq[sample * 2] = (127 + mag).toByte()
                iq[sample * 2 + 1] = 127.toByte()
                sample++
            }
            repeat(FRAME_GAP_SAMPLES) {
                iq[sample * 2] = (127 + 5).toByte()
                iq[sample * 2 + 1] = 127.toByte()
                sample++
            }
        }
        return iq
    }

    private fun inPulse(frame: ByteArray, tUs: Double): Boolean {
        // Preamble pulses.
        if (tUs < 0.5 || (tUs >= 1.0 && tUs < 1.5) ||
            (tUs >= 3.5 && tUs < 4.0) || (tUs >= 4.5 && tUs < 5.0)
        ) return true
        // Data bits: bit j spans [8+j, 9+j); pulse in first half if 1.
        if (tUs >= 8.0) {
            val j = tUs.toInt() - 8
            if (j in 0 until 112) {
                val bit = ((frame[j / 8].toInt() and 0xFF) ushr (7 - (j % 8))) and 1
                val frac = tUs - (8.0 + j)
                return if (bit == 1) frac < 0.5 else frac >= 0.5
            }
        }
        return false
    }

    /** Advance the aircraft 1 s along its heading; reset if it flew away. */
    private fun move(p: DemoPlane) {
        val distNm = p.speedKts / 3600.0
        val hdg = Math.toRadians(p.headingDeg)
        p.lat += distNm * cos(hdg) / 60.0
        p.lon += distNm * sin(hdg) / (60.0 * cos(Math.toRadians(p.lat)))
        val homeDist = haversineNm(SdrConfig.HOME_LAT, SdrConfig.HOME_LON, p.lat, p.lon)
        if (homeDist > 100.0) {
            p.lat = p.startLat
            p.lon = p.startLon
        }
    }

    // ---- Frame builders (DF17 + CA + ICAO + ME + CRC-24 parity) ----

    private fun buildFrame(icao: Int, me: ByteArray): ByteArray {
        val out = ByteArray(14)
        out[0] = ((17 shl 3) or 5).toByte() // DF17, CA 5
        out[1] = (icao ushr 16).toByte()
        out[2] = (icao ushr 8).toByte()
        out[3] = icao.toByte()
        me.copyInto(out, 4, 0, 7)
        val crc = AdsbDecoder.crc24(out, 11)
        out[11] = (crc ushr 16).toByte()
        out[12] = (crc ushr 8).toByte()
        out[13] = crc.toByte()
        return out
    }

    private fun callsignFrame(p: DemoPlane): ByteArray {
        val me = ByteArray(7)
        me[0] = ((4 shl 3) or 0).toByte() // TC 4, EC 0
        val padded = p.callsign.padEnd(8, ' ')
        for (i in 0 until 8) {
            val idx = when (val c = padded[i]) {
                in 'A'..'Z' -> c - 'A' + 1
                in '0'..'9' -> c - '0' + 48
                ' ' -> 32
                else -> 0
            }
            setBits(me, 8 + i * 6, 6, idx)
        }
        return buildFrame(p.icao, me)
    }

    private fun positionFrame(p: DemoPlane, odd: Boolean): ByteArray {
        val (latCpr, lonCpr) = cprEncode(p.lat, p.lon, odd)
        val me = ByteArray(7)
        // TC 11, SS 0, SAF 0.
        me[0] = (11 shl 3).toByte()
        // Altitude, Q-bit encoded: N = (alt + 1000) / 25, Q inserted at
        // field bit 4 (see AdsbDecoder.decodeAc12Field).
        val n = (p.altFt + 1000) / 25
        val altField = ((n ushr 4) shl 5) or 0x10 or (n and 0x0F)
        me[1] = (altField ushr 4).toByte()
        me[2] = (((altField and 0x0F) shl 4) or (if (odd) 0x04 else 0x00) or
            (latCpr ushr 15)).toByte()
        me[3] = (latCpr ushr 7).toByte()
        me[4] = (((latCpr and 0x7F) shl 1) or (lonCpr ushr 16)).toByte()
        me[5] = (lonCpr ushr 8).toByte()
        me[6] = lonCpr.toByte()
        return buildFrame(p.icao, me)
    }

    private fun velocityFrame(p: DemoPlane): ByteArray {
        val me = ByteArray(7)
        // TC 19, subtype 1 (ground speed, 1 kt units), IC 0, IFR 1, NACv 0.
        me[0] = ((19 shl 3) or 1).toByte()
        me[1] = 0x40.toByte() // IFR bit (ME bit 10) set
        val hdg = Math.toRadians(p.headingDeg)
        val vEw = p.speedKts * sin(hdg)
        val vNs = p.speedKts * cos(hdg)
        val vEwRaw = kotlin.math.abs(vEw).toInt() + 1
        val vNsRaw = kotlin.math.abs(vNs).toInt() + 1
        setBits(me, 13, 1, if (vEw < 0) 1 else 0) // S-EW
        setBits(me, 14, 10, vEwRaw)
        setBits(me, 24, 1, if (vNs < 0) 1 else 0) // S-NS
        setBits(me, 25, 10, vNsRaw)
        // Vertical rate: level flight -> Vr = 1, S-Vr 0 (rate 0 fpm).
        // VrSrc (ME bit 35) stays 0 = GNSS; S-Vr is ME bit 36.
        setBits(me, 36, 1, 0) // S-Vr 0 (not descending)
        setBits(me, 37, 9, 1)
        return buildFrame(p.icao, me)
    }

    /**
     * CPR encode (forward direction, DO-260B): the 17-bit even/odd
     * latitude and longitude values for a position. Even frames use
     * 6-degree latitude zones and 360/NL longitude zones; odd frames
     * use 360/59-degree latitude zones and 360/(NL-1) longitude zones.
     */
    private fun cprEncode(lat: Double, lon: Double, odd: Boolean): Pair<Int, Int> {
        val latZone: Double
        val lonZone: Double
        if (!odd) {
            latZone = 6.0
            lonZone = 360.0 / max(AdsbDecoder.nl(lat), 1)
        } else {
            latZone = 360.0 / 59.0
            lonZone = 360.0 / max(AdsbDecoder.nl(lat) - 1, 1)
        }
        val latMod = ((lat % latZone) + latZone) % latZone
        val lonMod = ((lon % lonZone) + lonZone) % lonZone
        val yz = floor(131072.0 * latMod / latZone).toInt()
        val xz = floor(131072.0 * lonMod / lonZone).toInt()
        return Pair(yz, xz)
    }

    private fun setBits(data: ByteArray, start: Int, len: Int, value: Int) {
        for (i in 0 until len) {
            val bit = (value ushr (len - 1 - i)) and 1
            val pos = start + i
            if (bit == 1) {
                data[pos / 8] = (data[pos / 8].toInt() or (0x80 ushr (pos % 8))).toByte()
            }
        }
    }
}
