package com.therondunn007.sdr

/**
 * Demo-audio arbitration (v1.6). Pure Kotlin — no Android imports, so
 * the JVM suite can test the single-source invariant.
 *
 * v1.5 bug (Theron, Dec 10, 2026 ~06:34 CST): switching from AM to FM
 * left the flight-traffic radio AND the FM audio sounding at the same
 * time. Root causes, all traced in the demo audio path:
 *  - Demo mode has THREE independent audio outputs — MediaPlayer clips
 *    ([DemoAtcClipPlayer]), the TTS voice ([DemoAtcVoice]) and the
 *    demodulated AudioTrack audio (DemoIqSource -> demodulator) — and
 *    nothing owned "which one is sounding". The v1.4/v1.5 "clips first,
 *    TTS/tone suppressed" design only ever gated `toneEnabled` (the
 *    1 kHz AM tone); it never gated the demodulated audio itself. In
 *    FM mode the demo IQ always demodulates to loud warbly noise (the
 *    strong off-centre demo FM carrier beating against the AM carrier
 *    through the quadrature discriminator), so FM mode sounded a
 *    second source underneath the FM music clip.
 *  - `setMode()` changes mode without changing frequency, so the
 *    frequency-based audio category never changed and `retune()` was
 *    never called: tapping FM mode while tuned to an airband frequency
 *    left the ATC clips playing while the FM demod audio started.
 *  - [DemoAtcVoice.stop] re-enabled the test tone as a side effect,
 *    so any stop of the TTS voice could turn the tone on under the
 *    clips. [DemoAtcClipPlayer.playNextClip] overwrote `player`
 *    without releasing a previous player, and its tick could be
 *    pending twice (the 15 s guard), so the single-source property
 *    of the clip player rested on "everything runs on the main
 *    thread" rather than on the code.
 *
 * The fix: this router is the single source of truth for which demo
 * audio source is active. The activity's [applyDemoAudioDecision]
 * (MainActivity) is the only place that starts or stops a source,
 * and a source change always stops ALL sources first and then starts
 * exactly one (one stop, then one start — atomic). The demodulated
 * audio is additionally muted in demo mode whenever clips or TTS are
 * the active source; it is audible only in the TONE fallback state.
 *
 * Sources:
 *  - CLIPS: the bundled real recordings for the tuned band. Wins
 *    whenever the clips have proven playable OR have not yet had a
 *    chance to prove themselves (clipsAvailable == null) — the
 *    proving phase is silent for ~1 s, exactly as before.
 *  - TTS: the simulated ATC voice. Only as the fallback on airband
 *    sets, only when the clips have failed AND TTS is available.
 *  - TONE: the demodulated test tone (1 kHz in AM; the demo FM
 *    warble in FM). Only when the clips have failed and TTS is not
 *    a sensible fallback (non-airband bands, or TTS unavailable).
 *  - SILENT: demo off, audio off, or a data-only band (ADS-B/UAT).
 */
object DemoAudioRouter {

    enum class Source { CLIPS, TTS, TONE, SILENT }

    /** What a source change must do. [STOP_ALL_THEN_START] is the
     *  atomic switch: stop every source first, then start exactly
     *  one — never two sounding at once. [RETUNE_CLIPS] is the
     *  within-clips category change (AM -> FM while clips own the
     *  audio): stop just the current clip and start one from the new
     *  category, without touching TTS/tone. */
    enum class Transition { NO_CHANGE, RETUNE_CLIPS, STOP_ALL_THEN_START }

    /**
     * The single demo audio source for these inputs. [clipsAvailable]
     * / [ttsAvailable] are null while not yet determined (e.g. the
     * clips have just started and the first clip has not played yet).
     * Pure and stateless: the same inputs always give the same source,
     * so rapid successive retunes can never stack sources — each
     * retune re-decides from scratch.
     */
    fun decide(
        demoActive: Boolean,
        audioOn: Boolean,
        category: DemoAtcClips.Category,
        clipsAvailable: Boolean?,
        ttsAvailable: Boolean?
    ): Source {
        if (!demoActive || !audioOn) return Source.SILENT
        if (category == DemoAtcClips.Category.NONE) return Source.SILENT
        // Clips own the audio while they are proven OR still proving.
        if (clipsAvailable != false) return Source.CLIPS
        // Clips have failed: TTS only on airband sets (ATC phraseology
        // would be wrong on NOAA/FM/ham), and only when TTS is up.
        if (DemoAtcClips.isAtcSet(category) && ttsAvailable == true) return Source.TTS
        return Source.TONE
    }

    /**
     * What must happen moving from [from] to [to]. A category change
     * inside CLIPS is a retune, not a source switch; any real source
     * change is stop-all-then-start. Pure, so the JVM suite can assert
     * the switch is atomic for every (from, to) pair.
     */
    fun transition(from: Source, to: Source, categoryChanged: Boolean): Transition = when {
        from == to && to == Source.CLIPS && categoryChanged -> Transition.RETUNE_CLIPS
        from == to -> Transition.NO_CHANGE
        else -> Transition.STOP_ALL_THEN_START
    }
}
