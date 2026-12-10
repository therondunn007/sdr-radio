package com.therondunn007.sdr

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * DSP: spectrum, AM/FM demodulation and audio output.
 *
 * [Dsp], [AmDemodulator] and [FmDemodulator] are pure Kotlin — no Android
 * imports — so they run on the JVM for tests. Only [AudioPlayer] touches
 * Android (AudioTrack).
 *
 * SPECTRUM BIN MAPPING (consumers must use this): [Dsp.fftMagnitudesDb]
 * returns fftSize/2 magnitudes covering the full sample-rate span,
 * fftshifted so bin 0 is center - sampleRate/2 and the last bin is just
 * below center + sampleRate/2. Each returned bin is the max of a pair of
 * adjacent FFT bins (peaks survive the halving), so the bin width is
 * sampleRate / (fftSize/2) and the center frequency of bin i is
 *   center - sampleRate/2 + (i + 0.5) * sampleRate / (fftSize/2).
 * [SignalIdentifier] uses exactly this mapping.
 */
object Dsp {

    /**
     * Hann-windowed radix-2 FFT magnitude spectrum in dB.
     * [iq] is interleaved unsigned 8-bit I/Q; only the first [validLen]
     * bytes are used. [fftSize] is 1024 or 2048 (any other value is coerced
     * down to the nearest power of two in 256..8192). Returns fftSize/2
     * magnitudes, 0 dB = full-scale. Allocates the output array and the
     * FFT working arrays per call — call it once per display frame, not
     * once per sample block, if that matters.
     */
    fun fftMagnitudesDb(iq: ByteArray, validLen: Int, fftSize: Int): FloatArray {
        var n = 256
        while (n * 2 <= fftSize && n < 8192) n *= 2

        val re = FloatArray(n)
        val im = FloatArray(n)
        val samples = min(validLen / 2, n)
        for (i in 0 until samples) {
            // Hann window; the zero-padded tail gets a window of 0 anyway.
            val w = 0.5f * (1f - cos((2.0 * PI * i / (n - 1)).toFloat()))
            val ii = ((iq[2 * i].toInt() and 0xFF) - 127.5f) / 128f
            val qq = ((iq[2 * i + 1].toInt() and 0xFF) - 127.5f) / 128f
            re[i] = ii * w
            im[i] = qq * w
        }

        // Bit-reversal permutation.
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                var tmp = re[i]; re[i] = re[j]; re[j] = tmp
                tmp = im[i]; im[i] = im[j]; im[j] = tmp
            }
        }

        // Iterative Cooley-Tukey.
        var len = 2
        while (len <= n) {
            val ang = (-2.0 * PI / len).toFloat()
            val wr = cos(ang)
            val wi = sin(ang)
            var i = 0
            while (i < n) {
                var wRe = 1f
                var wIm = 0f
                for (k in 0 until len / 2) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + len / 2] * wRe - im[i + k + len / 2] * wIm
                    val vIm = re[i + k + len / 2] * wIm + im[i + k + len / 2] * wRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + len / 2] = uRe - vRe
                    im[i + k + len / 2] = uIm - vIm
                    val nextWRe = wRe * wr - wIm * wi
                    wIm = wRe * wi + wIm * wr
                    wRe = nextWRe
                }
                i += len
            }
            len *= 2
        }

        // fftshift + max-of-pair down to fftSize/2 bins, in dB.
        // Divide by n/2, not n: the Hann window's coherent gain is 0.5
        // (its weights sum to n/2), so dividing by n understates every
        // magnitude by 6 dB. With n/2 a full-scale tone reads ~0 dBFS,
        // as the "0 dB = full-scale" contract above promises.
        val out = FloatArray(n / 2)
        val eps = 1e-12f
        for (bin in 0 until n / 2) {
            val a = (2 * bin + n / 2) % n
            val b = (2 * bin + 1 + n / 2) % n
            val ma = sqrt(re[a] * re[a] + im[a] * im[a]) / (n / 2f)
            val mb = sqrt(re[b] * re[b] + im[b] * im[b]) / (n / 2f)
            out[bin] = 20f * log10(max(ma, mb) + eps)
        }
        return out
    }

    private fun log10(x: Float): Float = (ln(x.toDouble()) / ln(10.0)).toFloat()
}

/**
 * AM demodulator: envelope detect, DC block, lowpass, decimate to audio.
 * [demodulate] writes at most out.size samples and returns how many it
 * wrote. The caller must size [out] for at least len/2/decimation + 2.
 * Allocation-free on the hot path: all state lives in fields.
 */
class AmDemodulator(
    private val inputRateHz: Int,
    private val audioRateHz: Int = 12000
) {
    private var dcPrevIn = 0f
    private var dcPrevOut = 0f
    private var lpState = 0f
    private var meanEnv = 0.2f
    private var decimAcc = 0

    // One-pole lowpass, ~4 kHz cutoff at the input rate.
    private val lpAlpha: Float =
        (1.0 - kotlin.math.exp(-2.0 * PI * 4000.0 / inputRateHz.coerceAtLeast(1))).toFloat()

    fun demodulate(iq: ByteArray, len: Int, out: ShortArray): Int {
        val usable = min(len, iq.size) and 1.inv()
        var written = 0
        var i = 0
        while (i < usable && written < out.size) {
            val iv = ((iq[i].toInt() and 0xFF) - 127.5f) / 128f
            val qv = ((iq[i + 1].toInt() and 0xFF) - 127.5f) / 128f
            i += 2

            // Envelope.
            val env = sqrt(iv * iv + qv * qv)
            // Slow mean envelope for gentle level normalisation.
            meanEnv += 0.0001f * (env - meanEnv)
            // Lowpass (before decimation, so nothing aliases badly).
            lpState += lpAlpha * (env - lpState)

            // Decimate by accumulator (nearest sample).
            decimAcc += audioRateHz
            if (decimAcc >= inputRateHz) {
                decimAcc -= inputRateHz
                // DC block AFTER decimation, at the audio rate:
                // y[n] = x[n] - x[n-1] + 0.995 * y[n-1]. The same 0.995
                // coefficient at the ~1 MHz input rate cut at ~815 Hz
                // and ate the low end of the audio; at the 12 kHz audio
                // rate it cuts at ~10 Hz, removing only the carrier DC.
                val dc = lpState - dcPrevIn + 0.995f * dcPrevOut
                dcPrevIn = lpState
                dcPrevOut = dc
                // Normalise by the mean envelope so weak and strong
                // stations come out at a similar volume; clamp hard.
                val audio = dc * 24000f / (0.15f + meanEnv)
                out[written++] = audio.coerceIn(-32767f, 32767f).toInt().toShort()
            }
        }
        return written
    }
}

/**
 * FM demodulator: quadrature discriminator, lowpass, de-emphasis,
 * decimate.
 * [deviationHz] is the peak deviation the audio is normalised against:
 * ~75,000 for wide FM broadcast, ~5,000 for narrow FM (2m/70cm, NOAA).
 * [applyDeemphasis]: 75 us de-emphasis is correct for wide FM
 * broadcast, but narrowband FM (2m/70cm, NOAA, airband) is transmitted
 * without pre-emphasis, so de-emphasis would wrongly dull it — pass
 * false for narrowband. Defaults true so existing 3-argument callers
 * keep wide-FM behaviour.
 * [demodulate] writes at most out.size samples and returns the count.
 * Allocation-free on the hot path.
 */
class FmDemodulator(
    private val inputRateHz: Int,
    private val deviationHz: Float,
    private val audioRateHz: Int = 24000,
    private val applyDeemphasis: Boolean = true
) {
    private var prevI = 0f
    private var prevQ = 0f
    private var havePrev = false
    private var deemphState = 0f
    private var lpState = 0f
    private var decimAcc = 0

    // De-emphasis, 75 us (US FM) applied at the audio rate.
    private val deemphAlpha: Float = run {
        val dt = 1.0 / audioRateHz.coerceAtLeast(1)
        (dt / (75e-6 + dt)).toFloat()
    }

    // One-pole lowpass, ~5 kHz cutoff at the input rate, mirroring
    // AmDemodulator: the discriminator output must be low-passed
    // BEFORE decimation, or out-of-band noise aliases into the audio.
    private val lpAlpha: Float =
        (1.0 - kotlin.math.exp(-2.0 * PI * 5000.0 / inputRateHz.coerceAtLeast(1))).toFloat()

    fun demodulate(iq: ByteArray, len: Int, out: ShortArray): Int {
        val usable = min(len, iq.size) and 1.inv()
        val dev = if (deviationHz > 0f) deviationHz else 5000f
        var written = 0
        var i = 0
        while (i < usable && written < out.size) {
            val iv = ((iq[i].toInt() and 0xFF) - 127.5f) / 128f
            val qv = ((iq[i + 1].toInt() and 0xFF) - 127.5f) / 128f
            i += 2
            if (!havePrev) {
                prevI = iv
                prevQ = qv
                havePrev = true
                continue
            }
            // Quadrature discriminator: angle between consecutive samples.
            val dot = prevI * iv + prevQ * qv
            val cross = prevI * qv - prevQ * iv
            prevI = iv
            prevQ = qv
            val phase = atan2(cross, dot)
            // Instantaneous frequency, normalised by the deviation.
            var norm = phase * inputRateHz / (2f * PI.toFloat() * dev)
            norm = norm.coerceIn(-1.5f, 1.5f)
            // Lowpass before decimation (see lpAlpha above).
            lpState += lpAlpha * (norm - lpState)

            decimAcc += audioRateHz
            if (decimAcc >= inputRateHz) {
                decimAcc -= inputRateHz
                // De-emphasis (one-pole lowpass at the audio rate),
                // only when requested — narrowband FM has no pre-emphasis
                // to undo, so applying it would dull the audio.
                val demodOut = if (applyDeemphasis) {
                    deemphState += deemphAlpha * (lpState - deemphState)
                    deemphState
                } else {
                    lpState
                }
                val audio = demodOut * 16000f
                out[written++] = audio.coerceIn(-32767f, 32767f).toInt().toShort()
            }
        }
        return written
    }
}

/**
 * Mono 16-bit streaming audio output wrapping AudioTrack. All calls are
 * safe before [start] / after [stop] (they no-op). Call [write] from one
 * thread only (the demodulation thread).
 */
class AudioPlayer(private val sampleRateHz: Int) {
    private var track: AudioTrack? = null
    @Volatile
    private var muted = false

    fun start() {
        if (track != null) return
        try {
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRateHz,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufSize = if (minBuf > 0) minBuf * 2 else sampleRateHz / 5 * 2
            val t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRateHz)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            t.setVolume(if (muted) 0f else 1f)
            t.play()
            track = t
        } catch (_: Exception) {
            // No audio device / AudioTrack unavailable: stay silent.
            try {
                track?.release()
            } catch (_: Exception) {
            }
            track = null
        }
    }

    fun write(pcm: ShortArray, len: Int) {
        val t = track ?: return
        if (len <= 0) return
        try {
            t.write(pcm, 0, min(len, pcm.size))
        } catch (_: Exception) {
            // Write failures (e.g. track released under us) are non-fatal.
        }
    }

    fun stop() {
        val t = track
        track = null
        try {
            t?.stop()
        } catch (_: Exception) {
        }
        try {
            t?.release()
        } catch (_: Exception) {
        }
    }

    fun setMuted(m: Boolean) {
        muted = m
        try {
            track?.setVolume(if (m) 0f else 1f)
        } catch (_: Exception) {
        }
    }
}
