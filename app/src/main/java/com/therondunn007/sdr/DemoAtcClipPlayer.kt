package com.therondunn007.sdr

import android.content.Context
import android.media.MediaPlayer
import android.os.Handler
import java.util.Random

/**
 * Real ATC chatter clips for demo mode only (v1.4). Plays the bundled
 * Freesound recordings ([DemoAtcClips]) through [MediaPlayer], one
 * clip at a time with a short pause between transmissions, like real
 * ATC. The clip set follows the tuned frequency's label: the category
 * is re-read before every clip, so retuning switches the chatter.
 * Live mode is untouched — this class is never started outside demo
 * mode.
 *
 * Rules (mirroring [DemoAtcVoice]):
 *  - A clip plays only when [isAudible] is true (the app's audio
 *    toggle is on and the signal is above squelch). While squelched
 *    the player waits and retries — squelch is NOT a failure.
 *  - Clips inside a category are round-robined, never repeating the
 *    same clip twice in a row while the category has more than one.
 *  - A clip that fails to load or play is skipped for the rest of
 *    the session; if every clip in the current category fails, the
 *    player reports unavailable via [onAvailabilityChanged] and the
 *    caller falls back to the TTS voice (airband) or test tone (other
 *    bands). Availability is reported once per transition, never spammed.
 *  - Category NONE (ADS-B/UAT, data only) is deliberately silent: the
 *    player waits without playing anything and does NOT report
 *    unavailable — silence is correct there, not a failure.
 *  - [retune] (v1.5): when the tuned frequency moves to a different
 *    audio category, the current clip stops at once and a clip from
 *    the new category starts after a short gap — a retune is audible
 *    immediately instead of waiting for a 63–75 s clip to finish.
 *  - v1.6: at most ONE tick is ever pending ([postTick] removes any
 *    queued tick before posting), and [playNextClip]/[releasePlayer]
 *    run under the same lock as the tick/retune/stop — two clips can
 *    never play at once, and a stale tick can never start a clip
 *    after a retune/stop. The activity's [DemoAudioRouter] owns which
 *    source sounds; this player only ever plays its own clips.
 *  - [stop] halts the scheduler and releases the player; safe to call
 *    repeatedly and from pause/destroy. Every MediaPlayer call is
 *    guarded so a bad clip can never crash the app.
 *  - No network is used: bundled res/raw MP3s only.
 */
class DemoAtcClipPlayer(
    context: Context,
    private val handler: Handler,
    private val isAudible: () -> Boolean,
    private val category: () -> DemoAtcClips.Category,
    private val clipResIds: Map<String, Int>,
    private val onAvailabilityChanged: (Boolean) -> Unit,
    private val onClipStarted: (String, DemoAtcClips.Category) -> Unit = { _, _ -> }
) {
    private val appContext = context.applicationContext
    private val rng = Random()

    @Volatile
    private var started = false

    /** True while the player is started (scheduler running). Read by
     *  the activity's audio router so a source change never stops a
     *  player that is already running and proving itself. */
    val isStarted: Boolean
        get() = started

    @Volatile
    private var available = false

    @Volatile
    private var availableReported = false

    /** True once a clip has actually started playing. */
    @Volatile
    var isPlaying = false
        private set

    private var player: MediaPlayer? = null

    /** Last clip index used per category, for round-robin. */
    private val lastIndex = HashMap<DemoAtcClips.Category, Int>()

    /** Clip file names that failed this session — skipped, not retried. */
    private val failedClips = HashSet<String>()

    /** v1.6: the ONLY way a tick is scheduled. Removes any pending
     *  tick first, so at most one tick is ever queued — a stale tick
     *  posted before a retune/stop can never start a clip afterwards.
     *  Every post site below goes through here. */
    private fun postTick(delayMs: Long) {
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, delayMs)
    }

    /**
     * One scheduling step. If a clip is playing, re-check in 1 s.
     * If squelched/muted, wait 2 s and re-check (not a failure).
     * Otherwise start the next clip for the current category.
     *
     * v1.6: runs under the player's lock (same monitor as
     * [retune]/[stop]/[playNextClip]), so a clip can never start
     * while a stop is in progress — the single-source property no
     * longer rests on "everything happens on the main thread".
     */
    private val tick = object : Runnable {
        override fun run() {
            synchronized(this@DemoAtcClipPlayer) {
                runTickLocked()
            }
        }

        private fun runTickLocked() {
            if (!started) return
            try {
                if (isPlaying) {
                    postTick(1000)
                    return
                }
                val audible = try { isAudible() } catch (_: Exception) { false }
                if (!audible) {
                    postTick(2000)
                    return
                }
                val cat = try { category() } catch (_: Exception) { DemoAtcClips.Category.GENERAL }
                if (cat == DemoAtcClips.Category.NONE) {
                    // Data-only band (ADS-B/UAT): silence is correct.
                    // Wait and re-check; never report unavailable.
                    postTick(2000)
                    return
                }
                if (!playNextClip(cat)) {
                    // Every clip in this category failed: fall back.
                    markUnavailable()
                    return
                }
            } catch (_: Exception) {
            }
            if (started) {
                // Next step is driven by the completion listener; this
                // re-post only guards against a lost callback.
                postTick(15_000)
            }
        }
    }

    /** Start the player. Safe to call repeatedly; a second start is a no-op. */
    @Synchronized
    fun start() {
        if (started) return
        started = true
        postTick(1000)
    }

    /**
     * v1.5: retune — stop the current clip at once and start a clip
     * from the (new) category after a short gap. Called by the activity
     * when the tuned frequency moves to a different audio category, so
     * the switch is audible immediately instead of waiting for the
     * current 63–75 s clip to finish. No-op when not started. The
     * category is re-read by the next tick, so the caller does not
     * need to pass it.
     */
    @Synchronized
    fun retune() {
        if (!started) return
        isPlaying = false
        releasePlayer()
        postTick(400)
    }

    /**
     * Try the next clip in [cat] (round-robin, skipping clips that
     * already failed). Returns false only when no playable clip
     * remains in the category.
     *
     * v1.6: synchronized (same monitor as the tick/retune/stop), and
     * any player still held is released BEFORE a new one is created —
     * the reference can never be overwritten while a player is still
     * sounding, so two clips can never play at once.
     */
    @Synchronized
    private fun playNextClip(cat: DemoAtcClips.Category): Boolean {
        val names = DemoAtcClips.clipFileNames(cat)
            .filter { it !in failedClips }
        if (names.isEmpty()) return false
        val last = lastIndex[cat] ?: -1
        // Round-robin: advance one step from the last index, wrapping.
        // With a single clip this replays it (nothing else to play).
        val idx = if (names.size == 1) 0 else (last + 1) % names.size
        lastIndex[cat] = idx
        val name = names[idx]
        val resId = clipResIds[name] ?: run {
            failedClips.add(name)
            return playNextClip(cat)
        }
        val mp = try {
            MediaPlayer.create(appContext, resId)
        } catch (_: Exception) {
            null
        }
        if (mp == null) {
            failedClips.add(name)
            return playNextClip(cat)
        }
        // v1.6: never overwrite a live player — release whatever is
        // held first, so at most one MediaPlayer exists at a time.
        releasePlayer()
        player = mp
        try {
            mp.setOnCompletionListener {
                try {
                    isPlaying = false
                    releasePlayer()
                } catch (_: Exception) {
                }
                if (started) {
                    // Real ATC pauses between transmissions: 2–6 s.
                    postTick(2000L + rng.nextInt(4000))
                }
            }
            mp.setOnErrorListener { _, _, _ ->
                try {
                    isPlaying = false
                    releasePlayer()
                } catch (_: Exception) {
                }
                failedClips.add(name)
                if (started) {
                    postTick(500)
                }
                true // error handled; do not also fire completion.
            }
            mp.start()
            isPlaying = true
            if (!available) {
                available = true
                reportAvailable(true)
            }
            try { onClipStarted(name, cat) } catch (_: Exception) { }
            return true
        } catch (_: Exception) {
            try {
                isPlaying = false
                releasePlayer()
            } catch (_: Exception) {
            }
            failedClips.add(name)
            return playNextClip(cat)
        }
    }

    private fun reportAvailable(ok: Boolean) {
        if (availableReported == ok) return
        availableReported = ok
        try {
            onAvailabilityChanged(ok)
        } catch (_: Exception) {
        }
    }

    /** All clips failed: report unavailable once and stop scheduling. */
    private fun markUnavailable() {
        available = false
        isPlaying = false
        releasePlayer()
        reportAvailable(false)
        // Do not keep retrying a dead set every 15 s: the caller falls
        // back to TTS. A later start() (e.g. re-entering demo) retries.
        started = false
        handler.removeCallbacks(tick)
    }

    /** v1.6: synchronized (same monitor as the tick/retune/stop) —
     *  releasing the player can never interleave with starting one. */
    @Synchronized
    private fun releasePlayer() {
        val mp = player
        player = null
        if (mp == null) return
        try {
            mp.setOnCompletionListener(null)
        } catch (_: Exception) {
        }
        try {
            mp.setOnErrorListener(null)
        } catch (_: Exception) {
        }
        try {
            mp.stop()
        } catch (_: Exception) {
        }
        try {
            mp.release()
        } catch (_: Exception) {
        }
    }

    /** Stop playing, stop the scheduler, release the player. Idempotent. */
    @Synchronized
    fun stop() {
        started = false
        handler.removeCallbacks(tick)
        isPlaying = false
        releasePlayer()
        // Availability resets so a later start() can report again; the
        // caller re-decides the TTS/tone fallback on the next start.
        if (available) {
            available = false
            availableReported = false
        }
    }
}
