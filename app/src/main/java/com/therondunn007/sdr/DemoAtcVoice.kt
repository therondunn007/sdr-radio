package com.therondunn007.sdr

import android.content.Context
import android.os.Handler
import android.speech.tts.TextToSpeech
import java.util.Locale
import java.util.Random

/**
 * Simulated ATC voice for demo mode only (v1.2). Speaks scripted,
 * realistic ATC-style transmissions from [AtcPhraseBook] on a slow,
 * irregular cadence, using the tracked aircrafts' callsigns where
 * available. Live mode is untouched — this class is never started
 * outside demo mode.
 *
 * Rules:
 *  - TextToSpeech is initialised asynchronously; US English. If init
 *    fails, the language data is missing, or no engine exists, the
 *    voice reports unavailable via [onAvailabilityChanged] and the
 *    caller falls back to the demo test tone. It never throws.
 *  - A transmission is spoken only when [isAudible] is true (the app's
 *    audio toggle is on and the signal is above squelch) and the
 *    engine is not already speaking, so transmissions never pile up.
 *  - [stop] halts the scheduler, stops the engine and shuts it down,
 *    and is safe to call repeatedly and from pause/destroy. All TTS
 *    calls are guarded so a missing engine can never crash the app.
 *  - v1.6: [stop] does NOT report availability and does NOT touch the
 *    test tone. It used to fire onAvailabilityChanged(false), which
 *    re-enabled the tone as a side effect — any stop of the voice
 *    could then turn the tone on underneath the clips (the AM->FM
 *    overlap bug). The activity's [DemoAudioRouter] owns the tone
 *    now; a genuine TTS failure still reports via [markUnavailable].
 *  - No network is used: on-device TTS only.
 */
class DemoAtcVoice(
    context: Context,
    private val handler: Handler,
    private val isAudible: () -> Boolean,
    private val callsigns: () -> List<String>,
    private val onAvailabilityChanged: (Boolean) -> Unit
) {
    private val appContext = context.applicationContext
    private val rng = Random()

    @Volatile
    private var started = false

    @Volatile
    private var available = false

    private var tts: TextToSpeech? = null
    private var utteranceSeq = 0

    /** One transmission per tick, 5–9 s apart, only when audible. */
    private val tick = object : Runnable {
        override fun run() {
            if (!started) return
            try {
                val engine = tts
                if (available && engine != null) {
                    val audible = try { isAudible() } catch (_: Exception) { false }
                    val speaking = try { engine.isSpeaking } catch (_: Exception) { true }
                    if (audible && !speaking) {
                        val names = try { callsigns() } catch (_: Exception) { emptyList() }
                        val text = AtcPhraseBook.buildTransmission(names, rng)
                        utteranceSeq++
                        try {
                            engine.speak(
                                text,
                                TextToSpeech.QUEUE_FLUSH,
                                null,
                                "atc-$utteranceSeq"
                            )
                        } catch (_: Exception) {
                        }
                    }
                }
            } catch (_: Exception) {
            }
            if (started) {
                handler.postDelayed(this, 5000L + rng.nextInt(4000))
            }
        }
    }

    /** Start the voice. Safe to call repeatedly; a second start is a no-op. */
    @Synchronized
    fun start() {
        if (started) return
        started = true
        try {
            tts = TextToSpeech(appContext) { status ->
                try {
                    onTtsInit(status)
                } catch (_: Exception) {
                    markUnavailable()
                }
            }
        } catch (_: Exception) {
            // No TTS engine at all — fall back to the test tone.
            markUnavailable()
        }
    }

    private fun onTtsInit(status: Int) {
        if (!started) return
        if (status != TextToSpeech.SUCCESS) {
            markUnavailable()
            return
        }
        val engine = tts ?: run {
            markUnavailable()
            return
        }
        try {
            val lang = engine.setLanguage(Locale.US)
            if (lang == TextToSpeech.LANG_MISSING_DATA ||
                lang == TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                markUnavailable()
                return
            }
            engine.setSpeechRate(0.95f)
            engine.setPitch(1.0f)
            available = true
            try {
                onAvailabilityChanged(true)
            } catch (_: Exception) {
            }
            handler.removeCallbacks(tick)
            handler.postDelayed(tick, 1500)
        } catch (_: Exception) {
            markUnavailable()
        }
    }

    /** Engine unusable: shut it down and tell the caller (tone fallback). */
    private fun markUnavailable() {
        available = false
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        try {
            onAvailabilityChanged(false)
        } catch (_: Exception) {
        }
    }

    /** Stop speaking, stop the scheduler, shut the engine down. Idempotent.
     *  v1.6: deliberately does NOT call onAvailabilityChanged — the
     *  activity's DemoAudioRouter owns the test tone, and the old
     *  "restore the tone on stop" side effect could switch the tone on
     *  underneath the clips. A genuine failure still reports through
     *  [markUnavailable]. */
    @Synchronized
    fun stop() {
        started = false
        handler.removeCallbacks(tick)
        available = false
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
    }
}
