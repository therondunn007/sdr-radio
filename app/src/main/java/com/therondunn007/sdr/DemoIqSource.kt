package com.therondunn007.sdr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Simulated I/Q source: no hardware, just a noise floor plus three
 * simulated signals. Lets Theron look the app over (spectrum,
 * waterfall, signal ID) before the dongle arrives.
 *
 * v1.5: the signals sit at FIXED ABSOLUTE frequencies, anchored to a
 * 250 kHz grid ([anchorHzFor]): FM-like ~200 kHz wide at anchor
 * -200 kHz (frequency wobble), narrow AM carrier with a 1 kHz tone at
 * anchor +150 kHz (carrier + sidebands), weak narrow tone at anchor
 * +40 kHz. Retuning inside the same 250 kHz block leaves the scene
 * alone — tapping a spike tunes to it and the spike STAYS there under
 * the tuned marker. Before v1.5 the signals were fixed OFFSETS from
 * the tuned centre, so tapping a spike moved the whole scene with the
 * tune and the spike vanished from under the marker, which made tap-
 * to-tune look broken in demo mode. (Live mode was never affected:
 * real signals are at absolute frequencies.) Tuning across a grid
 * boundary moves the scene to the new block, like tuning to a new
 * part of a real band.
 * v1.7: the grid anchor is FROZEN for the session ([anchorFor]) —
 * the v1.5 grid fixed the spike-moving problem inside one block but
 * NOT across a block boundary: the FM station sits at anchor
 * -200 kHz, and tapping it sets the centre to anchor -200 kHz,
 * which is in the block BELOW, so the anchor dropped 250 kHz and the
 * station jumped 250 kHz further left on every tap — it could never
 * be caught. Now the anchor only moves when the centre goes more
 * than half a span away from it (a genuinely new part of the band),
 * so tapping any station tunes to it and it stays there.
 * Amplitudes drift slowly (10–25 s periods) so the waterfall visibly
 * breathes instead of sitting static.
 *
 * Owns its own generation thread and buffers; safe to run alongside a
 * real [RtlSdrDriver] (demo and hardware never share state).
 */
class DemoIqSource(
    var sampleRateHz: Int,
    var centerFreqHz: Long
) : IqSource {

    companion object {
        const val BLOCK_SAMPLES = 8192
        const val FM_OFFSET_HZ = -200_000.0
        const val FM_DEVIATION_HZ = 90_000.0
        const val AM_OFFSET_HZ = 150_000.0
        const val TONE_OFFSET_HZ = 40_000.0

        /** Grid the demo stations are anchored to (v1.5). */
        const val ANCHOR_GRID_HZ = 250_000L

        /**
         * Absolute anchor frequency for a tuned centre: the 250 kHz
         * grid point at or below [centerHz]. Pure — the JVM suite
         * tests that stations derived from the anchor do not move
         * when the centre moves inside one grid block.
         */
        fun anchorHzFor(centerHz: Long): Long =
            (centerHz / ANCHOR_GRID_HZ) * ANCHOR_GRID_HZ

        /** Absolute frequency of a demo station (anchor + its offset). */
        fun stationHzFor(centerHz: Long, offsetHz: Double): Long =
            anchorHzFor(centerHz) + offsetHz.toLong()

        /** Absolute frequency of a demo station from a frozen anchor. */
        fun stationHzForAnchor(anchorHz: Long, offsetHz: Double): Long =
            anchorHz + offsetHz.toLong()

        /**
         * v1.7: true when the centre has moved so far from the frozen
         * anchor that the anchor's stations are off-screen — more
         * than half a span away. Pure; the JVM suite tests the
         * freeze/re-anchor boundary for both span widths.
         */
        fun shouldReanchor(anchorHz: Long, centerHz: Long, spanHz: Long): Boolean =
            kotlin.math.abs(centerHz - anchorHz) > spanHz / 2
    }

    /**
     * v1.7: the session anchor. Frozen on first use (from the grid
     * point at/below the centre) and kept until the centre moves
     * more than half a span away, when it re-freezes at the new
     * centre's grid point. Tapping a station moves the centre by at
     * most ~200 kHz — far inside half a span — so the station never
     * moves under the tap. -1 = not frozen yet.
     */
    @Volatile
    private var frozenAnchorHz: Long = -1L

    /**
     * Anchor for a tuned centre under the v1.7 freeze rule: the
     * frozen anchor while the centre stays within half a span of it,
     * else the grid point at/below the new centre (re-frozen).
     */
    fun anchorFor(centerHz: Long, spanHz: Int): Long {
        val frozen = frozenAnchorHz
        if (frozen >= 0L && !shouldReanchor(frozen, centerHz, spanHz.toLong())) {
            return frozen
        }
        val fresh = anchorHzFor(centerHz)
        frozenAnchorHz = fresh
        return fresh
    }

    @Volatile
    private var running = false

    /**
     * v1.2: when false the AM carrier is unmodulated, so the demo test
     * tone goes silent (the AM DC-blocker removes the bare carrier)
     * while the simulated ATC voice speaks. True by default and
     * whenever TTS is unavailable, so the tone is the fallback.
     * Set only from the main thread; read by the generation thread.
     */
    @Volatile
    var toneEnabled = true
    private var thread: Thread? = null
    private val stateLock = Any()

    // Generation state (only touched by the generation thread).
    private var sampleIndex = 0L
    private var phaseFm = 0.0
    private var phaseAm = 0.0
    private var phaseTone = 0.0
    private val rng = java.util.Random(0x5EEDL)

    /** Retune the simulated scene. v1.7: the stations stay at their
     *  absolute (frozen-anchor) frequencies while the centre moves
     *  within half a span of the anchor; only a far retune (more
     *  than half a span) re-anchors the scene to the new area. */
    fun setCenterFrequencyHz(hz: Long) {
        centerFreqHz = hz
    }

    override fun start(onSamples: (ByteArray, Int) -> Unit) {
        synchronized(stateLock) {
            if (running) return
            running = true
            val t = Thread({
                generateLoop(onSamples)
            }, "demo-iq-source")
            t.isDaemon = true
            thread = t
            t.start()
        }
    }

    override fun stop() {
        val t: Thread?
        synchronized(stateLock) {
            if (!running) return
            running = false
            t = thread
        }
        try {
            if (t !== Thread.currentThread()) t?.join(2000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        synchronized(stateLock) { thread = null }
    }

    private fun generateLoop(onSamples: (ByteArray, Int) -> Unit) {
        val buffer = ByteArray(BLOCK_SAMPLES * 2)
        while (running) {
            val rate = sampleRateHz.coerceIn(100_000, 3_200_000)
            val blockNs = BLOCK_SAMPLES * 1_000_000_000L / rate
            val startedNs = System.nanoTime()
            try {
                generateBlock(buffer, rate)
            } catch (e: Exception) {
                // Never let a generation bug kill the thread silently.
                if (!running) break
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    break
                }
                continue
            }
            if (!running) break
            try {
                onSamples(buffer, buffer.size)
            } catch (_: Exception) {
                break
            }
            // Pace to real time so the waterfall scrolls at the right rate.
            val elapsedNs = System.nanoTime() - startedNs
            val sleepNs = blockNs - elapsedNs
            if (sleepNs > 0) {
                try {
                    Thread.sleep(sleepNs / 1_000_000L, (sleepNs % 1_000_000L).toInt())
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun generateBlock(buffer: ByteArray, rate: Int) {
        val fs = rate.toDouble()
        val twoPi = 2.0 * PI
        // v1.7: stations are anchored to the FROZEN session anchor
        // ([anchorFor]), so their ABSOLUTE frequencies do not move
        // when the centre moves within half a span. The oscillators
        // run at (station - centre).
        val anchor = anchorFor(centerFreqHz, rate)
        val fmCenterHz = anchor + FM_OFFSET_HZ - centerFreqHz
        val amCenterHz = anchor + AM_OFFSET_HZ - centerFreqHz
        val toneCenterHz = anchor + TONE_OFFSET_HZ - centerFreqHz
        for (n in 0 until BLOCK_SAMPLES) {
            val t = sampleIndex++.toDouble() / fs

            // Wide FM-like signal: carrier wobbling +/-90 kHz at 800 Hz,
            // plus a slower wobble for texture. Amplitude breathes slowly.
            val fmInst = fmCenterHz +
                FM_DEVIATION_HZ * sin(twoPi * 800.0 * t) +
                20_000.0 * sin(twoPi * 173.0 * t + 1.3)
            phaseFm += twoPi * fmInst / fs
            val fmAmp = 0.45 * (0.75 + 0.25 * sin(twoPi * t / 23.0 + 0.7))

            // Narrow AM carrier at anchor +150 kHz, 1 kHz tone, 80% modulation.
            // v1.2: with toneEnabled=false the carrier is unmodulated
            // (silent) while the simulated ATC voice speaks; the carrier
            // itself stays visible on the waterfall.
            val amEnv = 0.32 * (0.8 + 0.2 * sin(twoPi * t / 17.0)) *
                (if (toneEnabled) (1.0 + 0.8 * sin(twoPi * 1000.0 * t)) else 1.0)
            phaseAm += twoPi * amCenterHz / fs
            val amAmp = amEnv

            // Weak narrow tone at anchor +40 kHz.
            phaseTone += twoPi * toneCenterHz / fs
            val toneAmp = 0.06 * (0.7 + 0.3 * sin(twoPi * t / 11.0 + 2.0))

            // White noise floor.
            val nI = (rng.nextFloat() * 2f - 1f) * 0.02f
            val nQ = (rng.nextFloat() * 2f - 1f) * 0.02f

            var i = fmAmp * cos(phaseFm) + amAmp * cos(phaseAm) +
                toneAmp * cos(phaseTone) + nI
            var q = fmAmp * sin(phaseFm) + amAmp * sin(phaseAm) +
                toneAmp * sin(phaseTone) + nQ
            i = i.coerceIn(-1.0, 1.0)
            q = q.coerceIn(-1.0, 1.0)
            buffer[2 * n] = ((i * 127.0 + 127.5).toInt().coerceIn(0, 255)).toByte()
            buffer[2 * n + 1] = ((q * 127.0 + 127.5).toInt().coerceIn(0, 255)).toByte()
        }
    }
}
