package com.therondunn007.sdr

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * SDR Radio — receive-only UI.
 *
 * Two screens (Radio | Radar) built entirely in code. MainActivity owns:
 *  - the IQ pipeline (voice demod + spectrum/waterfall, ADS-B decode + radar),
 *  - USB dongle management: up to TWO RTL-SDR dongles via a hub. With two,
 *    dongle A is parked on 1090 MHz for ADS-B while dongle B follows the
 *    tuned voice frequency, so ATC listening and ADS-B run at the same time.
 *    With one dongle, ADS-B and voice share it and cannot run together — the
 *    dongle follows the visible screen. With no dongle, Demo mode simulates
 *    both streams so the app can be reviewed before the kit arrives.
 *  - per-role PPM correction ("adsb" / "voice", keyed by role because USB
 *    device names change across replugs), applied on open and on retune.
 *  - aircraft detail dialog with a tappable ATC-estimate row (tap tunes the
 *    receiver to that frequency, AM, on the Radio screen).
 *
 * Threading model: all dongle/pipeline state changes run on a single
 * control HandlerThread ("SdrControl"). IQ callbacks feed bounded queues;
 * a voice thread and an ADS-B thread drain them. All View updates happen
 * on the main thread (SpectrumView/WaterfallView accept calls from any
 * thread via postInvalidate, but everything else is posted to mainHandler).
 * Nothing here touches the network, and nothing transmits.
 */
class MainActivity : Activity() {

    private enum class Screen { RADIO, RADAR }
    private enum class RadioMode { AM, FM, ADSB }

    companion object {
        private const val ACTION_USB_PERMISSION = "com.therondunn007.sdr.USB_PERMISSION"
        private const val REQ_LOCATION = 1001
        private const val PREFS_NAME = "sdr_prefs"
        private const val KEY_BOOKMARKS = "bookmarks"
        /** v1.7: user-saved presets (UserPresets.encode format). */
        private const val KEY_USER_PRESETS = "user_presets"
        private const val KEY_LAST_FREQ = "last_freq"
        private const val KEY_MODE = "mode"
        private const val KEY_AUDIO_ON = "audio_on"
        private const val KEY_SQUELCH = "squelch"
        /** v1.3: voice sample rate / display span (Narrow 1.024M / Wide 2.4M). */
        private const val KEY_SPAN_HZ = "span_hz"
        private const val KEY_PPM_ADSB = "ppm_adsb"
        private const val KEY_PPM_VOICE = "ppm_voice"
        private const val FFT_SIZE = 2048
        private const val BLOCK_BYTES = FFT_SIZE * 2 // 2048 complex samples
        private const val SCAN_LOW_HZ = 118_000_000L
        private const val SCAN_HIGH_HZ = 137_000_000L
        private const val SCAN_STEP_HZ = 25_000L
        private const val SCAN_DWELL_MS = 500L
        private const val KEY_ROLE_ADSB_SERIAL = "role_adsb_serial"
        private const val KEY_ROLE_VOICE_SERIAL = "role_voice_serial"
        private const val LOCATION_MAX_AGE_MS = 120_000L
        private const val WATCHDOG_INTERVAL_MS = 1000L
        private const val FINE_DEBOUNCE_MS = 100L
        private const val SCAN_HOLD_MS = 3000L
        private const val PPM_MIN = -100
        private const val PPM_MAX = 100
        private const val RTL_VID = 0x0BDA
        private val RTL_PIDS = setOf(0x2838, 0x2832)
        // RTL-SDR Blog V4L range; the driver enforces its own profile range
        // as well, this is just the UI-side clamp.
        private const val FREQ_MIN_HZ = 500_000L
        private const val FREQ_MAX_HZ = 1_766_000_000L
        private val RANGES_NM = doubleArrayOf(10.0, 25.0, 50.0, 100.0, 200.0)
    }

    // ---- system services ----
    private lateinit var usbManager: UsbManager
    private lateinit var powerManager: PowerManager
    private lateinit var locationManager: LocationManager
    private lateinit var prefs: SharedPreferences
    private var wakeLock: PowerManager.WakeLock? = null

    // ---- threads ----
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var controlThread: HandlerThread
    private lateinit var controlHandler: Handler

    // ---- radio state (volatile where read from worker threads) ----
    @Volatile private var tunedFreqHz: Long = 121_500_000L
    /**
     * v1.3: current voice sample rate = display span. Narrow 1,024,000 Hz
     * (default) or Wide 2,400,000 Hz (the RTL-SDR's stable maximum).
     * Read on the control/DSP threads; written only on the UI thread
     * (onCreate restore, span button) — the rate change itself is applied
     * on the control thread via a pump restart.
     */
    @Volatile private var radioSpanHz: Int = SdrConfig.RADIO_SAMPLE_RATE
    /**
     * v1.3: the shared span state for the spectrum and waterfall views.
     * Both views hold this same instance; focusing/zooming in either one
     * shows the same region in the other. [ViewSpan.onChanged] invalidates
     * both views.
     */
    private val viewSpan = ViewSpan()
    @Volatile private var mode: RadioMode = RadioMode.AM
    private var screen: Screen = Screen.RADIO
    private var wantsLive = false
    @Volatile private var audioOn = true
    @Volatile private var squelchDb = -80f
    @Volatile private var peakDb = -120f // span peak: meter only (M1)
    @Volatile private var centerPeakDb = -120f // narrow-window power: squelch/scanner (M1)
    @Volatile private var isFmWide = true
    private var lastRetuneUptimeMs = 0L
    private var lastDriverErrorSeen: String? = null
    private var lastWatchdogRebuildMs = 0L
    @Volatile private var dongleSerialKnown = false
    @Volatile private var singleSerialKnown = false
    private var locationDenied = false
    private var gpsListener: LocationListener? = null
    private var gpsRetryButton: Button? = null
    private var highlightedIcao: String? = null
    /** v1.2: the currently open aircraft detail dialog, if any. */
    private var detailDialog: AlertDialog? = null
    private var wasPaused = false
    private var finePendingHz: Long? = null
    private var scanDwellUntilMs = 0L
    private val silenceBytes = ByteArray(8192 * 2)
    @Volatile private var statusNote: String? = null
    private var ppmAdsb = 0
    private var ppmVoice = 0

    // ---- dongle topology (currentDrivers is volatile; role fields are
    // written only on the control thread, read on main for the status text) ----
    @Volatile private var currentDrivers: List<RtlSdrDriver> = emptyList()
    private var adsbDriver: RtlSdrDriver? = null
    private var voiceDriver: RtlSdrDriver? = null
    private var singleDriver: RtlSdrDriver? = null
    @Volatile private var dualMode = false
    @Volatile private var demoModeActive = true
    @Volatile private var profileNameAdsb: String? = null
    @Volatile private var profileSupportedAdsb = true
    @Volatile private var profileNameVoice: String? = null
    @Volatile private var profileSupportedVoice = true
    @Volatile private var profileNameSingle: String? = null
    @Volatile private var profileSupportedSingle = true
    private val grantedDeviceNames = ConcurrentHashMap.newKeySet<String>()
    private val permissionRequested = ConcurrentHashMap.newKeySet<String>()
    private lateinit var usbPermissionIntent: PendingIntent

    // ---- pipeline ----
    @Volatile private var voiceRunning = false
    @Volatile private var adsbRunning = false
    private var demoTrafficRunning = false // control thread only
    private var voiceSource: IqSource? = null // control thread only
    private var adsbSource: IqSource? = null // control thread only
    private var voiceThread: Thread? = null
    private var adsbThread: Thread? = null
    private val voiceQueue = ArrayBlockingQueue<ByteArray>(16)
    private val adsbQueue = ArrayBlockingQueue<ByteArray>(16)
    private lateinit var demoVoiceSource: DemoIqSource
    /** v1.2: simulated ATC voice (TextToSpeech) for demo mode only. */
    private lateinit var demoAtcVoice: DemoAtcVoice
    /** v1.4: real ATC chatter clips (Freesound) for demo mode only. */
    private lateinit var demoAtcClips: DemoAtcClipPlayer
    /** v1.5: "Now playing" line for demo audio (clip/category). */
    private lateinit var nowPlayingView: TextView
    /** v1.5: step-size button in the fine-tune row (text shows ±1/5/25 kHz). */
    private lateinit var fineStepButton: Button
    /** v1.5: last demo-audio category, so a retune only restarts the
     *  clips when the category actually changes (dragging inside one
     *  band must not restart the audio on every move). */
    private var lastAudioCategory: DemoAtcClips.Category? = null
    /** v1.6: demo-audio arbitration state for DemoAudioRouter — the
     *  single source of truth for which demo source is sounding.
     *  null = not yet determined (clips/TTS still proving themselves);
     *  false = that source has failed. Set by the availability
     *  callbacks, read only by applyDemoAudioDecision(). */
    private var clipsAvailable: Boolean? = null
    private var ttsAvailable: Boolean? = null
    private var currentDemoSource: DemoAudioRouter.Source = DemoAudioRouter.Source.SILENT
    /** v1.6: when true, the demodulated audio is muted in demo mode —
     *  the demod path (test tone in AM, the FM warble from the demo
     *  carriers) must never sound while clips or TTS own the audio.
     *  Written on the main thread (router), read by the voice thread
     *  in processVoiceBlock; false only in the TONE fallback state. */
    @Volatile
    private var demoDemodMuted = true
    /** v1.5: step size for the fine-tune row under the frequency readout. */
    private var fineStepHz = FineTune.DEFAULT_STEP_HZ
    private lateinit var adsbDecoder: AdsbDecoder
    private lateinit var tracker: AircraftTracker
    private lateinit var amDemod: AmDemodulator
    // Volatile ref so the voice thread always sees the current demodulator
    // (rebuilt per preset/mode, M3); the old instance is dropped atomically.
    @Volatile private var fmDemod: FmDemodulator =
        FmDemodulator(SdrConfig.RADIO_SAMPLE_RATE, 75000f, 24000, true)
    @Volatile private var audioPlayer: AudioPlayer? = null
    private var audioPlayerRate = 0
    private val audioLock = Any()
    @Volatile private var lastMuted = true
    private var lastSpectrumMs = 0L
    private var lastIdentifyMs = 0L

    // ---- radar ----
    private var radarCenterLat = SdrConfig.HOME_LAT
    private var radarCenterLon = SdrConfig.HOME_LON
    private var locationRequested = false
    private var radarStatusNote = "Radar center: home position (Panama City, FL)"
    private var rangeIdx = 2
    private var rangeNm: Double = RANGES_NM[rangeIdx]

    // ---- scan ----
    private var scanning = false
    private var scanFreqHz = SCAN_LOW_HZ
    private var lastSignalMs = 0L

    // ---- bookmarks / recording ----
    private var bookmarks = mutableSetOf<Long>()
    /** v1.7: the user's own saved presets (built-ins are not stored). */
    private var userPresets: List<UserPresets.UserPreset> = emptyList()
    @Volatile private var recording = false
    private var recOut: FileOutputStream? = null
    private var recFile: File? = null
    private var recRate = 12000
    private var recSamples = 0L
    private val recLock = Any()

    // ---- UI refs ----
    private lateinit var statusView: TextView
    private lateinit var freqDisplay: TextView
    private lateinit var freqEntry: EditText
    private lateinit var spectrumView: SpectrumView
    private lateinit var waterfallView: WaterfallView
    /** v1.3: span toggle button ("Span: Narrow 1.0 MHz" / "Span: Wide 2.4 MHz"). */
    private lateinit var spanButton: Button
    private lateinit var meterBar: ProgressBar
    private lateinit var meterLabel: TextView
    private lateinit var squelchBar: SeekBar
    private lateinit var squelchLabel: TextView
    private lateinit var scanButton: Button
    private lateinit var bookmarkRow: LinearLayout
    private lateinit var audioButton: Button
    private lateinit var recordButton: Button
    private lateinit var demoButton: Button
    private lateinit var modeAmButton: Button
    private lateinit var modeFmButton: Button
    private lateinit var modeAdsbButton: Button
    private lateinit var navRadioButton: Button
    private lateinit var navRadarButton: Button
    private lateinit var ppmAdsbValue: TextView
    private lateinit var ppmVoiceValue: TextView
    private lateinit var radioScroll: ScrollView
    private lateinit var radarLayout: LinearLayout
    private lateinit var radarContainer: LinearLayout
    private lateinit var radarView: RadarView
    private lateinit var aircraftListView: AircraftListView
    private lateinit var radarStatusView: TextView
    private lateinit var rangeLabel: TextView
    private var fineBaseHz = 0L
    // m8: fine-slider changes are debounced; only the latest value applies.
    private val fineApplyRunnable = Runnable {
        finePendingHz?.let { setTunedFrequency(it, FollowRule.NUDGE) }
        finePendingHz = null
    }

    // =====================================================================
    // Lifecycle
    // =====================================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK, "SdrRadio::Listen"
        ).apply { setReferenceCounted(false) }

        tunedFreqHz = prefs.getLong(KEY_LAST_FREQ, 121_500_000L)
            .coerceIn(FREQ_MIN_HZ, FREQ_MAX_HZ)
        // v1.3: restore the saved display span (Narrow 1.024 MHz default).
        // Anything else stored is treated as Narrow — only the two offered
        // rates are ever valid.
        radioSpanHz = when (prefs.getInt(KEY_SPAN_HZ, SdrConfig.RADIO_SAMPLE_RATE)) {
            SdrConfig.RADIO_SAMPLE_RATE_WIDE -> SdrConfig.RADIO_SAMPLE_RATE_WIDE
            else -> SdrConfig.RADIO_SAMPLE_RATE
        }
        mode = try {
            RadioMode.valueOf(prefs.getString(KEY_MODE, "AM") ?: "AM")
        } catch (_: Exception) {
            RadioMode.AM
        }
        if (mode == RadioMode.ADSB) mode = RadioMode.AM // never start parked on ADS-B
        audioOn = prefs.getBoolean(KEY_AUDIO_ON, true)
        squelchDb = (-100 + prefs.getInt(KEY_SQUELCH, 20).coerceIn(0, 100)).toFloat()
        loadPpm()
        loadBookmarks()
        loadUserPresets()

        controlThread = HandlerThread("SdrControl").apply { start() }
        controlHandler = Handler(controlThread.looper)

        adsbDecoder = AdsbDecoder()
        tracker = AircraftTracker(SdrConfig.HOME_LAT, SdrConfig.HOME_LON)
        demoVoiceSource = DemoIqSource(radioSpanHz, tunedFreqHz)
        // v1.2: simulated ATC voice for demo mode. It speaks only when the
        // demo audio path is audible (audio on + above squelch) and uses
        // the tracked aircrafts' callsigns where available. While it is
        // available the demo test tone is suppressed; if TTS is missing
        // the tone stays as the fallback.
        demoAtcVoice = DemoAtcVoice(
            context = this,
            handler = mainHandler,
            isAudible = { audioOn && centerPeakDb >= squelchDb },
            callsigns = {
                try { tracker.aircraft().mapNotNull { it.callsign } }
                catch (_: Exception) { emptyList() }
            },
            // v1.6: the router owns the test tone now — this callback
            // only reports TTS availability and re-decides. (It used
            // to toggle toneEnabled directly, and DemoAtcVoice.stop()
            // used to re-enable the tone as a side effect — either
            // could switch the tone on underneath the clips.)
            onAvailabilityChanged = { available ->
                try {
                    ttsAvailable = available
                    applyDemoAudioDecision()
                } catch (_: Exception) { }
            }
        )
        // v1.4: real ATC chatter clips for demo mode, matched to the
        // tuned frequency's label (Tower/Approach/Center/General).
        // v1.5: same player now covers every band (NOAA / FM / ham /
        // shortwave clips, ADS-B silent). Clips play first; the TTS
        // voice is the fallback for airband sets only, and the test
        // tone for other bands. While clips are playing the TTS voice
        // and the test tone are both suppressed.
        demoAtcClips = DemoAtcClipPlayer(
            context = this,
            handler = mainHandler,
            isAudible = { audioOn && centerPeakDb >= squelchDb },
            category = { audioCategory() },
            clipResIds = mapOf(
                "atc_tower_1" to R.raw.atc_tower_1,
                "atc_tower_2" to R.raw.atc_tower_2,
                "atc_tower_3" to R.raw.atc_tower_3,
                "atc_tower_4" to R.raw.atc_tower_4,
                "atc_airband" to R.raw.atc_airband,
                "atc_approach_1" to R.raw.atc_approach_1,
                "atc_approach_2" to R.raw.atc_approach_2,
                "atc_general_1" to R.raw.atc_general_1,
                "noaa_wx_1" to R.raw.noaa_wx_1,
                "noaa_wx_2" to R.raw.noaa_wx_2,
                "fm_1" to R.raw.fm_1,
                "fm_2" to R.raw.fm_2,
                "ham_1" to R.raw.ham_1,
                "ham_2" to R.raw.ham_2,
                "sw_1" to R.raw.sw_1
            ),
            // v1.6: the router owns which source sounds — this
            // callback only reports clip availability and re-decides.
            // The old inline fallback (stop voice, tone on/off, start
            // TTS) lived here and could leave two sources sounding
            // across a band change.
            onAvailabilityChanged = { clipsOk ->
                try {
                    clipsAvailable = clipsOk
                    applyDemoAudioDecision()
                } catch (_: Exception) { }
            },
            onClipStarted = { name, cat ->
                try {
                    updateNowPlaying(
                        "Now playing: ${DemoAtcClips.labelForCategory(cat)} — " +
                            DemoAtcClips.displayNameForClip(name)
                    )
                } catch (_: Exception) { }
            }
        )
        amDemod = AmDemodulator(radioSpanHz, 12000)
        rebuildFmDemod()

        // v1.1: the Intent MUST be explicit (setPackage) — targetSdk 34
        // bans FLAG_MUTABLE with an implicit Intent (IllegalArgumentException
        // at startup, v1.0 crash). FLAG_MUTABLE stays: UsbManager fills in
        // EXTRA_DEVICE / EXTRA_PERMISSION_GRANTED when it sends the broadcast.
        usbPermissionIntent = PendingIntent.getBroadcast(
            this, 0,
            Intent(ACTION_USB_PERMISSION).setPackage(packageName),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        buildUi()
        applyInitialUiState()

        registerUsbReceiver()
        // m10: one rebuild at startup, not one per granted dongle.
        if (enumerateUsbDevices()) postControl { rebuildDriversLocked() }
        else postControl { applyTopologyLocked() }
        controlHandler.postDelayed(watchdogTick, WATCHDOG_INTERVAL_MS)
        mainHandler.post(radarRefresh)
        updateStatus()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyRadarOrientation()
    }

    // M23: singleTop — a USB-attach intent re-delivers here instead of
    // relaunching the activity; re-enumerate / request permission for it.
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            @Suppress("DEPRECATION") // getParcelableExtra(String) is the minSdk-26 form.
            val dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE) as? UsbDevice
            if (dev != null && isRtlSdr(dev)) {
                postStatusNote("Dongle plugged in — requesting USB permission")
                if (requestUsbPermission(dev)) postControl { rebuildDriversLocked() }
            }
        }
    }

    // M16: v1.0 has no foreground service, so background listening is NOT
    // supported — pumps stop when the activity pauses and resume on return.
    override fun onPause() {
        super.onPause()
        wasPaused = true
        mainHandler.removeCallbacks(radarRefresh)
        mainHandler.removeCallbacks(fineApplyRunnable)
        removeGpsUpdates()
        // v1.2: silence the demo ATC voice while paused (it restarts
        // from applyTopologyLocked on resume, if still in demo mode).
        // v1.4: the chatter clips stop here too.
        try { if (::demoAtcVoice.isInitialized) demoAtcVoice.stop() } catch (_: Exception) { }
        try { if (::demoAtcClips.isInitialized) demoAtcClips.stop() } catch (_: Exception) { }
        postControl {
            stopVoicePumpLocked()
            stopAdsbPumpLocked()
            releaseWakeLock()
        }
    }

    override fun onResume() {
        super.onResume()
        if (!wasPaused) return
        wasPaused = false
        postControl { applyTopologyLocked() }
        mainHandler.post(radarRefresh)
        updateStatus()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_LOCATION) {
            if (grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            ) {
                locationDenied = false
                locationRequested = false
                gpsRetryButton?.visibility = View.GONE
                applyLastKnownLocation()
                requestFreshLocation()
            } else {
                // M18: offer an explicit retry instead of silently staying home.
                locationDenied = true
                gpsRetryButton?.visibility = View.VISIBLE
                radarStatusNote = "Location denied — using home position (Panama City, FL). Tap Retry GPS to allow it."
                updateRadarStatus()
            }
        }
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(usbReceiver)
        } catch (_: Exception) {
        }
        mainHandler.removeCallbacksAndMessages(null)
        try {
            controlHandler.removeCallbacks(watchdogTick)
        } catch (_: Exception) {
        }
        removeGpsUpdates()
        if (recording) {
            try {
                stopRecording()
            } catch (_: Exception) {
            }
        }
        try {
            controlHandler.post { stopAllLocked() }
        } catch (_: Exception) {
        }
        try {
            controlThread.quitSafely()
        } catch (_: Exception) {
        }
        try {
            stopAudioPlayerLocked()
        } catch (_: Exception) {
        }
        // v1.2: shut the demo ATC voice down cleanly.
        try { if (::demoAtcVoice.isInitialized) demoAtcVoice.stop() } catch (_: Exception) { }
        // v1.4: shut the chatter clips down cleanly.
        try { if (::demoAtcClips.isInitialized) demoAtcClips.stop() } catch (_: Exception) { }
        super.onDestroy()
    }

    // =====================================================================
    // UI construction (all in code — no XML layout)
    // =====================================================================

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun lp(w: Int, h: Int, weight: Float = 0f): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(w, h, weight)

    private fun makeButton(text: String): Button = Button(this).apply {
        this.text = text
        minHeight = dp(48)
        setPadding(dp(8), 0, dp(8), 0)
        textSize = 14f
        setTextColor(Color.WHITE)
        setBackgroundColor(Color.parseColor("#1B2B4A"))
    }

    private fun highlightButton(b: Button, active: Boolean) {
        b.setBackgroundColor(Color.parseColor(if (active) "#2E5AAC" else "#1B2B4A"))
    }

    private fun sectionLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(Color.parseColor("#9FB4D8"))
        setPadding(dp(4), dp(10), dp(4), dp(2))
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0A1226"))
        }

        statusView = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#E8EEF7"))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(Color.parseColor("#12203D"))
        }
        root.addView(statusView, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val screens = FrameLayout(this)
        root.addView(screens, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        buildRadioScreen(screens)
        buildRadarScreen(screens)

        // Bottom navigation: Radio | Radar.
        val navRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        navRadioButton = makeButton("Radio").apply {
            setOnClickListener { showScreen(Screen.RADIO) }
        }
        navRadarButton = makeButton("Radar").apply {
            setOnClickListener { showScreen(Screen.RADAR) }
        }
        navRow.addView(navRadioButton, lp(0, dp(56), 1f))
        navRow.addView(navRadarButton, lp(0, dp(56), 1f))
        root.addView(navRow, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        setContentView(root)
    }

    private fun buildRadioScreen(screens: FrameLayout) {
        radioScroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        radioScroll.addView(col, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        screens.addView(radioScroll, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        freqDisplay = TextView(this).apply {
            textSize = 32f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        }
        col.addView(freqDisplay, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // v1.5: fine-tune row, right under the frequency readout so it
        // is always visible without scrolling (the old "Fine tune"
        // step row sat below the waterfall + zoom + span rows, i.e.
        // below the fold on the Fold 5 cover screen, and Theron never
        // found it). − / + step by the selected size; the middle button
        // cycles the step 1 kHz -> 5 kHz -> 25 kHz. Drag-to-tune on the
        // graphs is unchanged.
        val fineTuneRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val fineMinus = makeButton("−").apply {
            textSize = 22f
            minHeight = dp(56)
            setOnClickListener {
                userTune(FineTune.applyStep(tunedFreqHz, -fineStepHz), FollowRule.NUDGE)
            }
        }
        fineStepButton = makeButton(FineTune.stepLabel(fineStepHz)).apply {
            minHeight = dp(56)
            setOnClickListener {
                fineStepHz = FineTune.nextStepSize(fineStepHz)
                fineStepButton.text = FineTune.stepLabel(fineStepHz)
            }
        }
        val finePlus = makeButton("+").apply {
            textSize = 22f
            minHeight = dp(56)
            setOnClickListener {
                userTune(FineTune.applyStep(tunedFreqHz, fineStepHz), FollowRule.NUDGE)
            }
        }
        fineTuneRow.addView(fineMinus, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        fineTuneRow.addView(fineStepButton, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        fineTuneRow.addView(finePlus, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(fineTuneRow, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // v1.5: "Now playing" line — shows which demo audio is playing
        // (band + clip name), so a retune's audio switch is visible as
        // well as audible. Updated by the clip player, the TTS/tone
        // fallback, and the retune path.
        nowPlayingView = TextView(this).apply {
            text = "Now playing: —"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#FFD166"))
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }
        col.addView(nowPlayingView, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Frequency entry (MHz, kHz precision) + Tune button.
        val entryRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        freqEntry = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            imeOptions = EditorInfo.IME_ACTION_DONE
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#5A7DB8"))
            hint = "MHz, e.g. 121.500"
            textSize = 16f
            minHeight = dp(48)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    tuneFromEntry()
                    true
                } else false
            }
        }
        val tuneButton = makeButton("Tune").apply {
            setOnClickListener { tuneFromEntry() }
        }
        entryRow.addView(freqEntry, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        entryRow.addView(tuneButton, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(entryRow, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Presets.
        col.addView(sectionLabel("Presets"))
        val presetRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((label, freq, m) in builtinPresets()) {
            val b = makeButton(label).apply {
                setOnClickListener { applyPreset(freq, m) }
            }
            presetRow.addView(b, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        // Use a horizontal scroller for the preset row.
        val presetHScroll = android.widget.HorizontalScrollView(this)
        presetHScroll.addView(presetRow)
        col.addView(presetHScroll, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        // v1.7: presets menu — built-ins plus the user's own saved
        // presets (add current / tap-to-tune / delete).
        val presetsMenuBtn = makeButton("Presets… — my saved presets").apply {
            setOnClickListener { showPresetsDialog() }
        }
        col.addView(presetsMenuBtn, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Mode buttons.
        col.addView(sectionLabel("Mode"))
        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        modeAmButton = makeButton("AM").apply { setOnClickListener { setMode(RadioMode.AM) } }
        modeFmButton = makeButton("FM").apply { setOnClickListener { setMode(RadioMode.FM) } }
        modeAdsbButton = makeButton("ADS-B").apply { setOnClickListener { setMode(RadioMode.ADSB) } }
        modeRow.addView(modeAmButton, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        modeRow.addView(modeFmButton, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        modeRow.addView(modeAdsbButton, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(modeRow, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Spectrum + waterfall. Both views share one ViewSpan (same centre,
        // span and zoom), so a tap/pinch/zoom in either one shows the same
        // focused region in the other.
        col.addView(sectionLabel("Spectrum — tap to focus · drag to tune · double-tap for full span"))
        spectrumView = SpectrumView(this).apply {
            span = viewSpan
            onTuneRequested = { hz, jump ->
                userTune(hz, if (jump) FollowRule.RECENTRE_IF_EDGE else FollowRule.NUDGE)
            }
            onFocusRequested = { hz -> viewSpan.focusOn(hz) }
            onResetZoomRequested = { viewSpan.resetZoom() }
        }
        col.addView(spectrumView, lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(130)))
        col.addView(sectionLabel("Waterfall — tap to focus · drag to tune · double-tap for full span"))
        waterfallView = WaterfallView(this).apply {
            span = viewSpan
            onTuneRequested = { hz, jump ->
                userTune(hz, if (jump) FollowRule.RECENTRE_IF_EDGE else FollowRule.NUDGE)
            }
            onFocusRequested = { hz -> viewSpan.focusOn(hz) }
            onResetZoomRequested = { viewSpan.resetZoom() }
        }
        col.addView(waterfallView, lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(230)))
        // Any span change redraws both views.
        viewSpan.onChanged = {
            waterfallView.invalidate()
            spectrumView.invalidate()
        }

        // Zoom buttons. +/− zoom around the tuned frequency; "Full span"
        // is always visible as the zoom reset (never hidden).
        val zoomRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val zoomOutBtn = makeButton("− Zoom").apply { setOnClickListener { viewSpan.zoomOut(tunedFreqHz) } }
        val zoomInBtn = makeButton("+ Zoom").apply { setOnClickListener { viewSpan.zoomIn(tunedFreqHz) } }
        val zoomResetBtn = makeButton("Full span").apply { setOnClickListener { viewSpan.resetZoom() } }
        zoomRow.addView(zoomOutBtn, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        zoomRow.addView(zoomInBtn, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        zoomRow.addView(zoomResetBtn, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(zoomRow, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Span selector (v1.3): Narrow 1.0 MHz (1.024 MSPS, default) or
        // Wide 2.4 MHz (2.4 MSPS, the RTL-SDR's stable maximum). Tapping
        // cycles between the two.
        spanButton = makeButton(spanButtonText()).apply {
            setOnClickListener { setRadioSpan(toggleSpanHz()) }
        }
        col.addView(spanButton, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Fine-tune step buttons (kept; the primary fine-tune row now
        // lives right under the frequency readout, v1.5, so this one is
        // a second way to do the same thing, not the only one).
        col.addView(sectionLabel("Fine tune"))
        val stepRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val steps = listOf(
            "−25k" to -25_000L, "−5k" to -5_000L, "−1k" to -1_000L,
            "+1k" to 1_000L, "+5k" to 5_000L, "+25k" to 25_000L
        )
        for ((label, delta) in steps) {
            val b = makeButton(label).apply {
                setOnClickListener { userTune(tunedFreqHz + delta, FollowRule.NUDGE) }
            }
            stepRow.addView(b, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        col.addView(stepRow, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Fine slider: ±100 kHz around the frequency where the drag started.
        val fineRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fineRow.addView(TextView(this).apply {
            text = "Fine"
            setTextColor(Color.parseColor("#9FB4D8"))
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(48)
        }, lp(dp(44), ViewGroup.LayoutParams.WRAP_CONTENT))
        val fineSlider = SeekBar(this).apply {
            max = 200
            progress = 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        stopScan()
                        // m8: debounce ~100 ms; only the latest value applies.
                        finePendingHz = fineBaseHz + (progress - 100) * 1000L
                        mainHandler.removeCallbacks(fineApplyRunnable)
                        mainHandler.postDelayed(fineApplyRunnable, FINE_DEBOUNCE_MS)
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    fineBaseHz = tunedFreqHz
                }

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    mainHandler.removeCallbacks(fineApplyRunnable)
                    finePendingHz?.let { setTunedFrequency(it, FollowRule.NUDGE) }
                    finePendingHz = null
                    seekBar?.progress = 100
                    fineBaseHz = tunedFreqHz
                }
            })
        }
        fineRow.addView(fineSlider, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(fineRow, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Signal-strength meter.
        val meterRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        meterRow.addView(TextView(this).apply {
            text = "Signal"
            setTextColor(Color.parseColor("#9FB4D8"))
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(48)
        }, lp(dp(56), ViewGroup.LayoutParams.WRAP_CONTENT))
        meterBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        meterRow.addView(meterBar, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        meterLabel = TextView(this).apply {
            text = "— dB"
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(48)
            setPadding(dp(8), 0, 0, 0)
        }
        meterRow.addView(meterLabel, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(meterRow, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Squelch.
        val squelchRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        squelchRow.addView(TextView(this).apply {
            text = "Squelch"
            setTextColor(Color.parseColor("#9FB4D8"))
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(48)
        }, lp(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT))
        squelchBar = SeekBar(this).apply {
            max = 100
            progress = (squelchDb + 100f).roundToInt().coerceIn(0, 100)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    squelchDb = (-100 + progress).toFloat()
                    squelchLabel.text = "Squelch ${squelchDb.toInt()} dB"
                    prefs.edit().putInt(KEY_SQUELCH, progress).apply()
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        squelchRow.addView(squelchBar, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        squelchLabel = TextView(this).apply {
            text = "Squelch ${squelchDb.toInt()} dB"
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(48)
            setPadding(dp(8), 0, 0, 0)
        }
        squelchRow.addView(squelchLabel, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(squelchRow, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Scanner.
        scanButton = makeButton("▶ Scan 118–137 MHz").apply {
            setOnClickListener {
                if (scanning) stopScan() else startScan()
            }
        }
        col.addView(scanButton, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Bookmarks.
        col.addView(sectionLabel("Bookmarks"))
        val bmRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bmRow.addView(TextView(this).apply {
            text = "Tap to tune · long-press to remove"
            setTextColor(Color.parseColor("#9FB4D8"))
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(48)
        }, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val addBmButton = makeButton("+ Add current").apply {
            setOnClickListener { addBookmark() }
        }
        bmRow.addView(addBmButton, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(bmRow, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        bookmarkRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val bmScroll = android.widget.HorizontalScrollView(this)
        bmScroll.addView(bookmarkRow)
        col.addView(bmScroll, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // PPM correction, per dongle role (keyed by role, not by device,
        // because USB device names change across replugs).
        col.addView(sectionLabel("PPM correction (per dongle role)"))
        val ppmAdsbRow = ppmRow("ADS-B", "adsb")
        col.addView(ppmAdsbRow, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val ppmVoiceRow = ppmRow("Voice", "voice")
        col.addView(ppmVoiceRow, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Audio / Record / Demo-Live.
        val bottomRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        audioButton = makeButton(if (audioOn) "Audio: On" else "Audio: Off").apply {
            setOnClickListener { setAudioOn(!audioOn) }
        }
        recordButton = makeButton("● Record").apply {
            setOnClickListener { toggleRecording() }
        }
        demoButton = makeButton(if (wantsLive) "Mode: LIVE" else "Mode: DEMO").apply {
            setOnClickListener { toggleLiveDemo() }
        }
        bottomRow.addView(audioButton, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bottomRow.addView(recordButton, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bottomRow.addView(demoButton, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(bottomRow, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // v1.4: LiveATC link — opens the LiveATC site in the browser
        // for the tuned facility's feed (or the feed index when the
        // tuned frequency is not a bundled facility frequency). This
        // is a LINK ONLY: LiveATC's terms forbid playing their streams
        // inside a third-party app, so no stream URL is ever embedded
        // or played here.
        val liveAtcButton = makeButton("Listen on LiveATC").apply {
            setOnClickListener { openLiveAtc() }
        }
        col.addView(liveAtcButton, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(TextView(this).apply {
            text = "Audio via LiveATC.net — opens liveatc.net in your browser"
            textSize = 12f
            setTextColor(Color.parseColor("#9FB4D8"))
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        // v1.4: demo-chatter credits (CC-BY authors must be credited).
        // v1.5: extended with the NOAA / ham / shortwave / FM authors.
        // The FM clips are CC0 demo music, not a real station's broadcast.
        col.addView(TextView(this).apply {
            text = "Demo audio: real recordings from Freesound — ATC tower clips: James UK (CC0); airband: deleted_user_2906614 (CC0); Boston Approach: digifishmusic (CC-BY); Brisbane Approach: -CASK- (CC-BY); Vancouver: 833-45 (CC-BY). NOAA weather: relwin, MasterJake2000 (CC0). Ham repeaters: KB3JUV (CC-BY). Shortwave: ok1has (CC0). FM: code_box, carloseton (CC0) — demo music, not a real station's broadcast. freesound.org"
            textSize = 12f
            setTextColor(Color.parseColor("#9FB4D8"))
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    /** One PPM stepper row. Returns the row; wires the value TextView field. */
    private fun ppmRow(label: String, role: String): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(TextView(this).apply {
            text = label
            setTextColor(Color.parseColor("#9FB4D8"))
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(48)
        }, lp(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT))
        val minus = makeButton("−").apply {
            setOnClickListener {
                setPpm(role, currentPpm(role) - 1)
            }
        }
        val value = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 15f
            minHeight = dp(48)
        }
        val plus = makeButton("+").apply {
            setOnClickListener {
                setPpm(role, currentPpm(role) + 1)
            }
        }
        if (role == "adsb") ppmAdsbValue = value else ppmVoiceValue = value
        value.text = ppmText(currentPpm(role))
        row.addView(minus, lp(dp(56), ViewGroup.LayoutParams.WRAP_CONTENT))
        row.addView(value, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(plus, lp(dp(56), ViewGroup.LayoutParams.WRAP_CONTENT))
        return row
    }

    private fun buildRadarScreen(screens: FrameLayout) {
        radarLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        radarStatusView = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#E8EEF7"))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(Color.parseColor("#12203D"))
        }
        radarLayout.addView(radarStatusView, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val rangeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val rangeMinus = makeButton("− Range").apply {
            setOnClickListener {
                if (rangeIdx > 0) {
                    rangeIdx--
                    applyRange()
                }
            }
        }
        rangeLabel = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 15f
            minHeight = dp(48)
        }
        val rangePlus = makeButton("+ Range").apply {
            setOnClickListener {
                if (rangeIdx < RANGES_NM.size - 1) {
                    rangeIdx++
                    applyRange()
                }
            }
        }
        rangeRow.addView(rangeMinus, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        rangeRow.addView(rangeLabel, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        rangeRow.addView(rangePlus, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        radarLayout.addView(rangeRow, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        // M18: shown only after a location denial, to retry the permission.
        gpsRetryButton = makeButton("Retry GPS").apply {
            visibility = View.GONE
            setOnClickListener {
                locationDenied = false
                locationRequested = false
                visibility = View.GONE
                ensureRadarLocation()
            }
        }
        radarLayout.addView(gpsRetryButton, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        radarContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        radarView = RadarView(this).apply {
            onAircraftTapped = { a ->
                // M11: a radar tap highlights the target too.
                try {
                    radarView.highlight(a.icao)
                    aircraftListView.setSelectedIcao(a.icao)
                } catch (_: Exception) {
                }
                highlightedIcao = a.icao
                showAircraftDetail(a)
            }
            // v1.2: tapping empty radar space clears the persistent
            // selection (highlight + centre override + list row).
            onEmptySpaceTapped = {
                highlightedIcao = null
                try {
                    radarView.highlight(null)
                    radarView.clearCenterOverride()
                    aircraftListView.setSelectedIcao(null)
                } catch (_: Exception) {
                }
            }
        }
        aircraftListView = AircraftListView(this).apply {
            onRowTapped = { a ->
                // v1.2: a list tap SELECTS the aircraft — re-centre the
                // radar on it and highlight it persistently. It does NOT
                // open the detail view: the highlight (and the selected
                // row) stay visible until another aircraft is picked or
                // empty radar space is tapped. Tapping the highlighted
                // aircraft on the radar opens the detail view. If a detail
                // view is already open, close it and move the highlight.
                try { detailDialog?.dismiss() } catch (_: Exception) { }
                try {
                    val lat = a.lat
                    val lon = a.lon
                    if (lat != null && lon != null) {
                        radarView.setCenterOverride(lat, lon)
                    }
                    radarView.highlight(a.icao)
                    setSelectedIcao(a.icao)
                } catch (_: Exception) {
                }
                highlightedIcao = a.icao
            }
        }
        radarContainer.addView(radarView)
        radarContainer.addView(aircraftListView)
        radarLayout.addView(radarContainer, lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        screens.addView(radarLayout, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun applyInitialUiState() {
        freqDisplay.text = "${fmtMhz(tunedFreqHz)} MHz"
        freqEntry.setText(fmtMhz(tunedFreqHz))
        // v1.3: shared span (restored span rate) for both views, at full
        // span, centred on the tuned frequency.
        viewSpan.setView(tunedFreqHz, radioSpanHz)
        waterfallView.tunedFreqHz = tunedFreqHz
        spectrumView.tunedFreqHz = tunedFreqHz
        rangeLabel.text = "Range ${rangeNm.toInt()} NM"
        refreshBookmarkChips()
        updateModeButtons()
        updateNavButtons()
        applyRadarOrientation()
        updateRadarStatus()
    }

    /** Landscape/unfolded: radar and list side by side. Portrait: stacked. */
    private fun applyRadarOrientation() {
        if (!::radarContainer.isInitialized) return
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        radarContainer.orientation =
            if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        radarView.layoutParams = lp(
            if (landscape) 0 else ViewGroup.LayoutParams.MATCH_PARENT,
            if (landscape) ViewGroup.LayoutParams.MATCH_PARENT else dp(340),
            if (landscape) 1f else 0f
        )
        aircraftListView.layoutParams = lp(
            if (landscape) 0 else ViewGroup.LayoutParams.MATCH_PARENT,
            if (landscape) ViewGroup.LayoutParams.MATCH_PARENT else 0,
            1f
        )
    }

    // =====================================================================
    // Status
    // =====================================================================

    private fun postStatusNote(msg: String) {
        statusNote = msg
        mainHandler.post { updateStatus() }
    }

    private fun updateStatus() {
        val sb = StringBuilder()
        if (demoModeActive) {
            sb.append("DEMO — simulated signal, no dongle needed\n")
            sb.append("Demo: voice + ADS-B both simulated")
        } else if (dualMode) {
            sb.append("LIVE — two dongles\n")
            sb.append("Dongle 1 — ${profileNameAdsb ?: "RTL-SDR"} · ADS-B · FlightAware antenna · ${ppmText(ppmAdsb)}\n")
            sb.append("Dongle 2 — ${profileNameVoice ?: "RTL-SDR"} · Voice ${fmtMhz(tunedFreqHz)} MHz · Dipole antenna · ${ppmText(ppmVoice)}")
            if (!profileSupportedAdsb || !profileSupportedVoice) {
                val bad = if (!profileSupportedAdsb) profileNameAdsb else profileNameVoice
                sb.append("\nNote: $bad is a generic RTL-SDR running in basic mode, not the supported RTL-SDR Blog V4L kit")
            }
            if (!dongleSerialKnown) {
                sb.append("\nNote: dongle roles are by plug order (no serial numbers) — verify which dongle is which")
            }
        } else {
            sb.append("LIVE — one dongle\n")
            sb.append("Only one dongle — ADS-B and voice can't run together\n")
            val adsbActive = adsbRunning || demoTrafficRunning
            val role = if (adsbActive) "ADS-B" else "Voice"
            val antenna = if (adsbActive) "FlightAware antenna" else "Dipole antenna"
            val ppm = if (adsbActive) ppmAdsb else ppmVoice
            val freqPart = if (adsbActive) "1090 MHz" else "${fmtMhz(tunedFreqHz)} MHz"
            sb.append("Dongle — ${profileNameSingle ?: "RTL-SDR"} · $role $freqPart · $antenna · ${ppmText(ppm)}")
            if (!profileSupportedSingle) {
                sb.append("\nNote: ${profileNameSingle ?: "This dongle"} is a generic RTL-SDR running in basic mode, not the supported RTL-SDR Blog V4L kit")
            }
            if (!singleSerialKnown) {
                sb.append("\nNote: dongle identity is by plug order (no serial number) — verify which dongle is which")
            }
        }
        val note = statusNote
        if (!note.isNullOrBlank()) sb.append("\n").append(note)
        sb.append("\n")
        sb.append(
            when (mode) {
                RadioMode.AM -> "Voice ${fmtMhz(tunedFreqHz)} MHz · AM"
                RadioMode.FM -> "Voice ${fmtMhz(tunedFreqHz)} MHz · FM"
                RadioMode.ADSB -> "ADS-B 1090 MHz"
            }
        )
        sb.append(if (audioOn) " · Audio on" else " · Audio off")
        if (scanning) sb.append(" · Scanning 118–137 MHz")
        statusView.text = sb.toString()
    }

    private fun updateModeButtons() {
        highlightButton(modeAmButton, mode == RadioMode.AM)
        highlightButton(modeFmButton, mode == RadioMode.FM)
        highlightButton(modeAdsbButton, mode == RadioMode.ADSB)
    }

    private fun updateNavButtons() {
        highlightButton(navRadioButton, screen == Screen.RADIO)
        highlightButton(navRadarButton, screen == Screen.RADAR)
    }

    private fun updateMeter() {
        meterBar.progress = (peakDb + 110f).roundToInt().coerceIn(0, 100)
        meterLabel.text = String.format(Locale.US, "%+.0f dB (span peak)", peakDb)
    }

    // =====================================================================
    // Screen / mode / frequency control
    // =====================================================================

    private fun showScreen(s: Screen) {
        stopScan() // m15: changing screens stops the scanner.
        if (screen == s) {
            if (s == Screen.RADAR) ensureRadarLocation()
            return
        }
        screen = s
        radioScroll.visibility = if (s == Screen.RADIO) View.VISIBLE else View.GONE
        radarLayout.visibility = if (s == Screen.RADAR) View.VISIBLE else View.GONE
        updateNavButtons()
        if (s == Screen.RADAR) {
            ensureRadarLocation()
            applyRadarOrientation()
            refreshRadarNow()
        } else {
            // Coming back to Radio while parked on ADS-B: resume voice.
            if (mode == RadioMode.ADSB) {
                mode = RadioMode.AM
                prefs.edit().putString(KEY_MODE, "AM").apply()
                updateModeButtons()
            }
        }
        // In single-dongle mode this retunes the one dongle to the new
        // screen's job; in dual/demo mode it is a no-op.
        postControl { applyTopologyLocked() }
        updateStatus()
    }

    private fun setMode(m: RadioMode) {
        stopScan() // m15: changing modes stops the scanner.
        if (m != mode && recording) stopRecording()
        if (m == RadioMode.ADSB) {
            mode = RadioMode.ADSB
            prefs.edit().putString(KEY_MODE, m.name).apply()
            updateModeButtons()
            // In dual-dongle mode the ADS-B dongle is already parked on
            // 1090 MHz, so this just switches screens. In single-dongle
            // mode the screen switch retunes the one dongle.
            showScreen(Screen.RADAR)
            updateStatus()
            // v1.6/v1.7: every mode change re-evaluates the demo audio
            // through the router (mode-aware category + re-asserted
            // demod mute — the AM->FM overlap bug).
            try { applyDemoAudioDecision() } catch (_: Exception) { }
            return
        }
        val wasAdsb = (mode == RadioMode.ADSB)
        val modeChanged = (m != mode)
        mode = m
        if (m == RadioMode.FM) rebuildFmDemod()
        // v1.7 — the mode button is a band switch, like a preset. If
        // the mode actually changed and the tuned frequency is
        // outside the new mode's bands, retune to the mode's home
        // frequency (AM 121.5 MHz / FM 98.1 MHz). Before this the
        // mode button never retuned, so tapping FM while tuned to
        // 121.5 MHz left the frequency — and therefore the
        // frequency-based audio category — unchanged: the router saw
        // NO_CHANGE and the ATC clips kept playing under the FM
        // demodulator, while presets worked because a preset retunes.
        // The retune runs the normal setTunedFrequency path, so the
        // router re-decides and switches the audio exactly like a
        // preset does. When the frequency is already inside the new
        // mode's bands (e.g. FM mode dragged to 121.5, then AM), no
        // retune is needed — the mode-aware category (see
        // audioCategory) changes and the router retunes the clips.
        if (modeChanged && !DemoAtcClips.isFrequencyInModeBands(m.name, tunedFreqHz)) {
            userTune(DemoAtcClips.homeFrequencyHz(m.name), FollowRule.HARD_CENTRE)
        }
        prefs.edit().putString(KEY_MODE, m.name).apply()
        updateModeButtons()
        if (wasAdsb) postControl { applyTopologyLocked() }
        else postControl { ensureAudioPlayerLocked() }
        updateStatus()
        // v1.6/v1.7: see above — mode changes re-decide the demo audio
        // (mode-aware category, home-frequency retune when out of
        // band, demod mute re-asserted on every decision).
        try { applyDemoAudioDecision() } catch (_: Exception) { }
    }

    /** User-initiated retune: stops the scanner, then tunes with [follow]. */
    private fun userTune(hz: Long, follow: FollowRule) {
        stopScan()
        setTunedFrequency(hz, follow)
    }

    private fun setTunedFrequency(hz: Long, follow: FollowRule) {
        val clamped = hz.coerceIn(FREQ_MIN_HZ, FREQ_MAX_HZ)
        tunedFreqHz = clamped
        prefs.edit().putLong(KEY_LAST_FREQ, clamped).apply()
        freqDisplay.text = "${fmtMhz(clamped)} MHz"
        if (!freqEntry.hasFocus()) freqEntry.setText(fmtMhz(clamped))
        // Base span follows the tuned frequency; the zoom centre follows
        // only per the three-tier rule (NUDGE never re-centres).
        viewSpan.setView(clamped, radioSpanHz)
        viewSpan.followTuned(clamped, follow)
        waterfallView.tunedFreqHz = clamped
        spectrumView.tunedFreqHz = clamped
        rebuildFmDemod() // M3: deviation follows the tuned band.
        postControl { retuneVoiceLocked() }
        updateStatus()
        // v1.6: every frequency change re-decides the demo audio
        // through the single router — a category change retunes the
        // clips, a source change stops everything first and then
        // starts exactly one source. (v1.5 called retune() inline
        // here; the mode-change path never reached it at all, which
        // is how the AM->FM overlap happened.)
        try { applyDemoAudioDecision() } catch (_: Exception) { }
    }

    private fun tuneFromEntry() {
        val text = freqEntry.text.toString().trim()
        val mhz = text.toDoubleOrNull()
        if (mhz == null || mhz <= 0) {
            toast("Enter a frequency in MHz, e.g. 121.500")
            return
        }
        userTune((mhz * 1_000_000.0).toLong(), FollowRule.HARD_CENTRE)
    }

    private fun applyPreset(freqHz: Long, m: RadioMode) {
        stopScan()
        if (m == RadioMode.ADSB) {
            setMode(RadioMode.ADSB)
        } else {
            setMode(m)
            userTune(freqHz, FollowRule.HARD_CENTRE)
            if (screen != Screen.RADIO) showScreen(Screen.RADIO)
        }
    }

    /**
     * v1.7 — built-in presets, shared by the preset chips and the
     * presets menu (one definition, so they can never disagree).
     */
    private fun builtinPresets(): List<Triple<String, Long, RadioMode>> = listOf(
        Triple("Airband 121.5", 121_500_000L, RadioMode.AM),
        Triple("FM 98.1", 98_100_000L, RadioMode.FM),
        Triple("NOAA 162.55", 162_550_000L, RadioMode.FM),
        Triple("2m 146.52", 146_520_000L, RadioMode.FM),
        Triple("70cm 446.0", 446_000_000L, RadioMode.FM),
        Triple("ADS-B 1090", SdrConfig.ADSB_FREQ_HZ, RadioMode.ADSB)
    )

    /**
     * v1.7 — presets menu: built-ins plus the user's own saved
     * presets, any band. Tapping any row tunes through [applyPreset]
     * (frequency + mode together, so the v1.7 audio fix applies).
     * "Add current" saves the tuned frequency + mode. Each user
     * preset has a × to delete it; built-ins cannot be deleted.
     * Small and simple: add, tap-to-tune, delete — no rename,
     * reorder or import/export. The list rebuilds in place after
     * an add/delete, without closing the dialog.
     */
    private fun showPresetsDialog() {
        val listCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { addView(listCol) }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Presets")
            .setView(scroll)
            .setNegativeButton("Close", null)
            .create()
        lateinit var refresh: () -> Unit
        refresh = {
            listCol.removeAllViews()
            // "Add current" row.
            val addBtn = makeButton(
                "＋ Add current (${fmtMhz(tunedFreqHz)} ${UserPresets.modeLabel(mode.name)})"
            ).apply {
                setOnClickListener { showAddPresetDialog { refresh() } }
            }
            listCol.addView(addBtn, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            // Built-ins (tap to tune, no delete).
            for ((label, freq, m) in builtinPresets()) {
                val row = presetDialogRow(label, isUser = false, onTap = {
                    dialog.dismiss()
                    applyPreset(freq, m)
                }, onDelete = null)
                listCol.addView(row, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            // User presets (tap to tune, × to delete).
            userPresets.forEachIndexed { index, p ->
                val m = try { RadioMode.valueOf(p.modeName) } catch (_: Exception) { null }
                    ?: return@forEachIndexed
                val defaultName = UserPresets.defaultName(p.freqHz, p.modeName)
                val label = if (p.name == defaultName) p.name
                    else "${p.name} — ${fmtMhz(p.freqHz)} ${UserPresets.modeLabel(p.modeName)}"
                val row = presetDialogRow(label, isUser = true, onTap = {
                    dialog.dismiss()
                    applyPreset(p.freqHz, m)
                }, onDelete = {
                    userPresets = UserPresets.delete(userPresets, index)
                    saveUserPresets()
                    refresh()
                })
                listCol.addView(row, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }
        refresh()
        dialog.show()
    }

    /** One row of the presets dialog: a tap-to-tune button, plus a ×
     *  delete button for user presets (built-ins have none). */
    private fun presetDialogRow(
        label: String, isUser: Boolean, onTap: () -> Unit, onDelete: (() -> Unit)?
    ): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val tuneBtn = makeButton(label).apply { setOnClickListener { onTap() } }
        row.addView(tuneBtn, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (isUser && onDelete != null) {
            val delBtn = makeButton("×").apply { setOnClickListener { onDelete() } }
            row.addView(delBtn, lp(dp(48), ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        return row
    }

    /** v1.7 — "Add current" name dialog: defaults to the frequency
     *  and mode ("118.100 AM"), editable. Saves frequency + mode. */
    private fun showAddPresetDialog(onSaved: () -> Unit) {
        val input = EditText(this).apply {
            setText(UserPresets.defaultName(tunedFreqHz, mode.name))
            setSelection(text.length)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        AlertDialog.Builder(this)
            .setTitle("Save preset")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val name = UserPresets.sanitizeName(input.text.toString())
                if (name.isEmpty()) {
                    toast("Name cannot be empty")
                    return@setPositiveButton
                }
                userPresets = UserPresets.add(
                    userPresets,
                    UserPresets.UserPreset(name, tunedFreqHz, mode.name)
                )
                saveUserPresets()
                toast("Saved preset $name")
                onSaved()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun setAudioOn(on: Boolean) {
        audioOn = on
        prefs.edit().putBoolean(KEY_AUDIO_ON, on).apply()
        audioButton.text = if (on) "Audio: On" else "Audio: Off"
        updateStatus()
        // v1.6: audio off must stop a playing clip too — the router
        // decides SILENT and stops all sources.
        try { applyDemoAudioDecision() } catch (_: Exception) { }
    }

    private fun toggleLiveDemo() {
        wantsLive = !wantsLive
        if (wantsLive && currentDrivers.isEmpty()) {
            statusNote = "No dongle yet — plug in the RTL-SDR, or stay in Demo"
        } else {
            statusNote = null
        }
        demoButton.text = if (wantsLive) "Mode: LIVE" else "Mode: DEMO"
        postControl { applyTopologyLocked() }
        updateStatus()
    }

    // =====================================================================
    // USB dongle management
    // =====================================================================

    private val usbReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION") // getParcelableExtra(String) is the minSdk-26 form.
        override fun onReceive(context: Context, intent: Intent) {
            val dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE) as? UsbDevice
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    if (dev != null && isRtlSdr(dev)) {
                        postStatusNote("Dongle plugged in — requesting USB permission")
                        if (requestUsbPermission(dev)) postControl { rebuildDriversLocked() }
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (dev != null && isRtlSdr(dev)) {
                        grantedDeviceNames.remove(dev.deviceName)
                        permissionRequested.remove(dev.deviceName)
                        postStatusNote("Dongle unplugged (${dev.deviceName}) — falling back")
                        postControl { rebuildDriversLocked() }
                    }
                }
                ACTION_USB_PERMISSION -> {
                    if (dev == null || !isRtlSdr(dev)) return
                    permissionRequested.remove(dev.deviceName)
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                        grantedDeviceNames.add(dev.deviceName)
                        postStatusNote("USB permission granted for ${dev.deviceName}")
                    } else {
                        postStatusNote("USB permission denied for ${dev.deviceName} — staying in demo mode")
                    }
                    postControl { rebuildDriversLocked() }
                }
            }
        }
    }

    private fun registerUsbReceiver() {
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_USB_PERMISSION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(usbReceiver, filter)
        }
    }

    private fun isRtlSdr(d: UsbDevice): Boolean =
        d.vendorId == RTL_VID && RTL_PIDS.contains(d.productId)

    /** Returns true when permission is already held (caller rebuilds once). */
    private fun requestUsbPermission(dev: UsbDevice): Boolean {
        if (usbManager.hasPermission(dev)) {
            grantedDeviceNames.add(dev.deviceName)
            return true
        }
        if (!permissionRequested.add(dev.deviceName)) return false // already asked
        try {
            usbManager.requestPermission(dev, usbPermissionIntent)
        } catch (e: Exception) {
            permissionRequested.remove(dev.deviceName)
            postStatusNote("USB permission request failed: ${e.message}")
        }
        return false
    }

    /** Ask permission for every RTL-SDR already attached at startup.
     *  Returns true if any dongle is already granted (caller rebuilds once). */
    private fun enumerateUsbDevices(): Boolean {
        var found = false
        for (dev in usbManager.deviceList.values) {
            if (!isRtlSdr(dev)) continue
            if (requestUsbPermission(dev)) found = true
        }
        return found
    }

    // =====================================================================
    // Pipeline topology — all of this runs on the control thread
    // =====================================================================

    private fun postControl(r: () -> Unit) {
        try {
            controlHandler.post(r)
        } catch (_: Exception) {
        }
    }

    /** Rebuild the driver set from the currently granted devices. */
    private fun rebuildDriversLocked() {
        stopVoicePumpLocked()
        stopAdsbPumpLocked()
        currentDrivers.forEach {
            try {
                it.close()
            } catch (_: Exception) {
            }
        }
        // m10: prune stale names for devices no longer attached.
        try {
            grantedDeviceNames.retainAll(usbManager.deviceList.keys)
        } catch (_: Exception) {
        }
        val granted = usbManager.deviceList.values
            .filter { isRtlSdr(it) && grantedDeviceNames.contains(it.deviceName) }
            .sortedBy { it.deviceName }
        val opened = mutableListOf<RtlSdrDriver>()
        for (dev in orderDevicesByRole(granted).take(2)) {
            try {
                val d = RtlSdrDriver(usbManager, dev)
                if (d.open()) opened.add(d)
                else postStatusNote("Could not open dongle ${dev.deviceName}: ${d.lastError ?: "unknown error"}")
            } catch (e: Exception) {
                postStatusNote("Could not open dongle ${dev.deviceName}: ${e.message}")
            }
        }
        if (granted.size > 2) {
            postStatusNote("More than two dongles attached — using the first two")
        }
        currentDrivers = opened
        // M10: serials are known only when every opened dongle reports one.
        dongleSerialKnown = opened.size >= 2 && opened.all { serialOf(it.usbDevice) != null }
        singleSerialKnown = opened.size == 1 && serialOf(opened[0].usbDevice) != null
        applyTopologyLocked()
    }

    private fun serialOf(dev: UsbDevice): String? = try {
        dev.serialNumber
    } catch (_: Exception) {
        null
    }

    /**
     * Order granted devices ADS-B-first, voice-second, by persisted
     * role→serial mapping when the dongles report serial numbers (M10).
     * Without stored serials the first plug-in keeps the ADS-B role and the
     * mapping is persisted, so a replug keeps the roles. With no serials at
     * all the order is plug order and the status text says so.
     */
    private fun orderDevicesByRole(granted: List<UsbDevice>): List<UsbDevice> {
        if (granted.size < 2) return granted
        val adsbSerial = prefs.getString(KEY_ROLE_ADSB_SERIAL, null)
        val voiceSerial = prefs.getString(KEY_ROLE_VOICE_SERIAL, null)
        val bySerial = granted.associateBy { serialOf(it) }
        val adsbDev = adsbSerial?.let { bySerial[it] }
        val voiceDev = voiceSerial?.let { bySerial[it] }
        val ordered: List<UsbDevice> = when {
            adsbDev != null && voiceDev != null && adsbDev != voiceDev ->
                listOf(adsbDev, voiceDev)
            adsbDev != null -> listOf(adsbDev) + (granted - adsbDev)
            voiceDev != null -> (granted - voiceDev) + listOf(voiceDev)
            else -> granted
        }
        val s0 = ordered.getOrNull(0)?.let { serialOf(it) }
        val s1 = ordered.getOrNull(1)?.let { serialOf(it) }
        if (s0 != null && s1 != null && (s0 != adsbSerial || s1 != voiceSerial)) {
            prefs.edit()
                .putString(KEY_ROLE_ADSB_SERIAL, s0)
                .putString(KEY_ROLE_VOICE_SERIAL, s1)
                .apply()
        }
        return ordered
    }

    /**
     * Assign roles from the current driver set and [wantsLive]:
     * two drivers → [0] ADS-B (parked on 1090 MHz), [1] voice;
     * one driver → follows the visible screen; none (or Demo) → simulated.
     */
    private fun applyTopologyLocked() {
        // B5: whenever the desired source set may have changed (Demo/Live
        // toggle, screen/mode change, rebuild), stop BOTH pumps first so a
        // stale pump can never keep feeding the old source.
        stopVoicePumpLocked()
        stopAdsbPumpLocked()
        val useLive = wantsLive && currentDrivers.isNotEmpty()
        demoModeActive = !useLive
        if (useLive) {
            if (currentDrivers.size >= 2) {
                dualMode = true
                adsbDriver = currentDrivers[0]
                voiceDriver = currentDrivers[1]
                singleDriver = null
                profileNameAdsb = adsbDriver?.profile?.name
                profileSupportedAdsb = adsbDriver?.profile?.supported ?: false
                profileNameVoice = voiceDriver?.profile?.name
                profileSupportedVoice = voiceDriver?.profile?.supported ?: false
                profileNameSingle = null
            } else {
                dualMode = false
                singleDriver = currentDrivers[0]
                adsbDriver = null
                voiceDriver = null
                profileNameSingle = singleDriver?.profile?.name
                profileSupportedSingle = singleDriver?.profile?.supported ?: false
                profileNameAdsb = null
                profileNameVoice = null
            }
        } else {
            dualMode = false
            adsbDriver = null
            voiceDriver = null
            singleDriver = null
            profileNameAdsb = null
            profileNameVoice = null
            profileNameSingle = null
        }
        applyPipelineStateLocked()
        mainHandler.post { updateStatus() }
        // v1.2: simulated ATC voice runs only while demo mode is active.
        mainHandler.post { syncDemoVoice() }
    }

    /**
     * v1.2/v1.4: demo chatter runs only while demo mode is active.
     * Clips start first; the TTS voice starts only if the clips
     * report unavailable (via their onAvailabilityChanged callback),
     * so the two never speak over each other. The tone is silenced
     * up front — if the clips fail, the TTS callback restores the
     * tone-or-voice fallback chain. v1.6: this only (re)seeds the
     * router's availability state and hands the decision to
     * [applyDemoAudioDecision] — the old version started the clips
     * directly and left TTS/tone to side effects in the callbacks.
     */
    private fun syncDemoVoice() {
        try {
            if (!::demoAtcVoice.isInitialized || !::demoAtcClips.isInitialized) return
            if (demoModeActive) {
                // Fresh proof round: availability is unknown again
                // until the first clip/TTS result reports in.
                clipsAvailable = null
                ttsAvailable = null
                currentDemoSource = DemoAudioRouter.Source.SILENT
                lastAudioCategory = audioCategory()
                updateNowPlaying(
                    "Now playing: ${DemoAtcClips.labelForCategory(lastAudioCategory!!)} — …"
                )
                applyDemoAudioDecision()
            } else {
                demoAtcClips.stop()
                demoAtcVoice.stop()
                try { demoVoiceSource.toneEnabled = false } catch (_: Exception) { }
                demoDemodMuted = true
                clipsAvailable = null
                ttsAvailable = null
                currentDemoSource = DemoAudioRouter.Source.SILENT
            }
        } catch (_: Exception) {
        }
    }

    /**
     * v1.7 — the demo-audio category for the CURRENT mode + frequency
     * (mode first, then frequency). This is the single place the
     * category is computed: the router, the clip player and the "Now
     * playing" line all read it, so they can never disagree. See
     * [DemoAtcClips.categoryForMode].
     */
    private fun audioCategory(): DemoAtcClips.Category =
        DemoAtcClips.categoryForMode(mode.name, tunedFreqHz)

    /**
     * v1.6 — THE demo-audio arbitrator. The only place that starts or
     * stops a demo audio source. Called from [setTunedFrequency],
     * [setMode], [setAudioOn], [syncDemoVoice] and both availability
     * callbacks, so every retune and every band change (AM->FM,
     * FM->AM, airband->NOAA, …) re-decides from scratch.
     *
     * Invariant: exactly one demo source sounds at a time. A source
     * change stops ALL sources first and then starts exactly one
     * (one stop, then one start — atomic). A category change while
     * the clips own the audio is a retune, not a source switch.
     * The demodulated audio (test tone / FM warble) is muted in demo
     * mode whenever clips or TTS own the audio; it is audible only
     * in the TONE fallback state. Live mode is never gated here.
     *
     * v1.7: the demod-mute / tone state is re-asserted from the
     * decided source on EVERY call (not only on a source change), so
     * a NO_CHANGE decision can never leave the demod unmuted under
     * clips/TTS — the hole that let the mode button overlap survive
     * v1.6 (setMode re-decided with unchanged inputs and returned
     * NO_CHANGE without re-asserting the mute).
     */
    private fun applyDemoAudioDecision() {
        if (!::demoAtcVoice.isInitialized || !::demoAtcClips.isInitialized) return
        val cat = audioCategory()
        val catChanged = cat != lastAudioCategory
        lastAudioCategory = cat
        val next = DemoAudioRouter.decide(demoModeActive, audioOn, cat, clipsAvailable, ttsAvailable)
        // v1.7: re-assert the demod-mute / tone state from the decided
        // source on every call, even when the transition is NO_CHANGE.
        // The steady-state rule: the demod audio is audible ONLY in
        // the TONE fallback; clips/TTS/SILENT always mute it.
        try { demoVoiceSource.toneEnabled = (next == DemoAudioRouter.Source.TONE) } catch (_: Exception) { }
        demoDemodMuted = (next != DemoAudioRouter.Source.TONE)
        when (DemoAudioRouter.transition(currentDemoSource, next, catChanged)) {
            DemoAudioRouter.Transition.NO_CHANGE -> return
            DemoAudioRouter.Transition.RETUNE_CLIPS -> {
                // Same source (clips), new category: stop just the
                // current clip and start one from the new category
                // after the short gap (retune() releases the player
                // synchronously, so the gap cannot overlap).
                try { demoAtcClips.retune() } catch (_: Exception) { }
                updateNowPlaying(
                    "Now playing: ${DemoAtcClips.labelForCategory(cat)} — switching…"
                )
                return
            }
            DemoAudioRouter.Transition.STOP_ALL_THEN_START -> {
                // Source change: stop EVERYTHING first, then start
                // exactly one source. No new source starts until
                // the old ones are stopped.
                val clipsRunning = try { demoAtcClips.isStarted } catch (_: Exception) { false }
                try { demoAtcVoice.stop() } catch (_: Exception) { }
                try { demoVoiceSource.toneEnabled = false } catch (_: Exception) { }
                demoDemodMuted = true
                currentDemoSource = next
                when (next) {
                    DemoAudioRouter.Source.CLIPS -> {
                        if (!clipsRunning) {
                            // Not running yet: make sure the player is
                            // in a clean state, then start it (it will
                            // prove availability with its first clip).
                            try { demoAtcClips.stop() } catch (_: Exception) { }
                            try { demoAtcClips.start() } catch (_: Exception) { }
                        }
                        // Already running: the clips just proved
                        // themselves for this category — leave them.
                        updateNowPlaying(
                            "Now playing: ${DemoAtcClips.labelForCategory(cat)} — …"
                        )
                    }
                    DemoAudioRouter.Source.TTS -> {
                        try { demoAtcClips.stop() } catch (_: Exception) { }
                        try { demoAtcVoice.start() } catch (_: Exception) { }
                        updateNowPlaying("Now playing: Simulated ATC voice")
                    }
                    DemoAudioRouter.Source.TONE -> {
                        try { demoAtcClips.stop() } catch (_: Exception) { }
                        try { demoVoiceSource.toneEnabled = true } catch (_: Exception) { }
                        // TONE state: the demodulated audio IS the
                        // fallback, so unmute it.
                        demoDemodMuted = false
                        updateNowPlaying("Now playing: Test tone (demo audio unavailable)")
                    }
                    DemoAudioRouter.Source.SILENT -> {
                        try { demoAtcClips.stop() } catch (_: Exception) { }
                        updateNowPlaying(if (!audioOn) "Audio off" else "Now playing: —")
                    }
                }
            }
        }
    }

    /** v1.5: set the "Now playing" line, if it exists yet (startup
     *  tunes before buildUi runs). Safe to call from any callback. */
    private fun updateNowPlaying(text: String) {
        try {
            if (::nowPlayingView.isInitialized) nowPlayingView.text = text
        } catch (_: Exception) { }
    }

    /**
     * v1.4: open the LiveATC page for the tuned facility in the
     * browser. The URL is a plain web link to liveatc.net (that
     * airport's feed page when the tuned frequency is a bundled
     * facility frequency, else the feed index) — never a stream URL,
     * and nothing of LiveATC's plays inside this app.
     */
    private fun openLiveAtc() {
        val url = DemoAtcClips.liveAtcUrlForFrequencyHz(tunedFreqHz)
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            toast("Could not open LiveATC")
        }
    }

    /** Start/stop each pump to match the desired state; no-op if unchanged. */
    private fun applyPipelineStateLocked() {
        val wantVoice = demoModeActive || dualMode ||
            (screen == Screen.RADIO && mode != RadioMode.ADSB)
        val wantAdsb = demoModeActive || dualMode ||
            (screen == Screen.RADAR || mode == RadioMode.ADSB)
        if (!wantVoice && voiceRunning) stopVoicePumpLocked()
        if (!wantAdsb && adsbRunning) stopAdsbPumpLocked()
        if (wantVoice && !voiceRunning) startVoicePumpLocked()
        if (wantAdsb && !adsbRunning) startAdsbPumpLocked()
        syncWakeLockLocked()
    }

    private fun startVoicePumpLocked() {
        if (voiceRunning) return
        val src: IqSource = when {
            demoModeActive -> demoVoiceSource
            dualMode -> voiceDriver
            else -> singleDriver
        } ?: return
        try {
            when (src) {
                is RtlSdrDriver -> {
                    // M9: check the Boolean returns; on failure surface the
                    // driver's lastError and do not start the pump.
                    // v1.3: the voice sample rate is the selected span rate.
                    if (!src.setSampleRateHz(radioSpanHz)) {
                        postStatusNote("Voice setup failed: ${src.lastError ?: "sample rate rejected"}")
                        return
                    }
                    // m6: PPM first (stored; retunes only if already tuned),
                    // then a single tune to the wanted frequency.
                    src.setFrequencyCorrectionPpm(ppmVoice)
                    if (!src.setCenterFrequencyHz(tunedFreqHz)) {
                        postStatusNote("Voice tune failed: ${src.lastError ?: "tune rejected"}")
                        return
                    }
                    src.setAutoGain(true)
                }
                is DemoIqSource -> {
                    // v1.3: the demo source rate follows the selected span.
                    src.sampleRateHz = radioSpanHz
                    src.setCenterFrequencyHz(tunedFreqHz)
                }
            }
        } catch (e: Exception) {
            postStatusNote("Voice source setup failed: ${e.message}")
            return
        }
        rebuildAmDemod()
        rebuildFmDemod()
        voiceRunning = true
        voiceQueue.clear()
        voiceSource = src
        try {
            src.start { bytes, len ->
                if (!voiceRunning) return@start
                val n = len.coerceIn(0, bytes.size)
                if (n > 0) voiceQueue.offer(bytes.copyOf(n))
            }
        } catch (e: Exception) {
            voiceRunning = false
            voiceSource = null
            postStatusNote("Voice source start failed: ${e.message}")
            return
        }
        ensureAudioPlayerLocked()
        voiceThread = Thread({ voiceLoop() }, "SdrVoice").apply { start() }
        syncWakeLockLocked()
        mainHandler.post { updateStatus() }
    }

    private fun stopVoicePumpLocked() {
        if (!voiceRunning && voiceThread == null) {
            try {
                voiceSource?.stop()
            } catch (_: Exception) {
            }
            voiceSource = null
            return
        }
        voiceRunning = false
        try {
            voiceSource?.stop()
        } catch (_: Exception) {
        }
        voiceSource = null
        try {
            voiceThread?.join(500)
        } catch (_: InterruptedException) {
        }
        voiceThread = null
        stopAudioPlayerLocked()
        syncWakeLockLocked()
    }

    private fun startAdsbPumpLocked() {
        if (adsbRunning || demoTrafficRunning) return
        if (demoModeActive) {
            try {
                DemoTraffic.start(adsbDecoder, tracker)
                demoTrafficRunning = true
            } catch (e: Exception) {
                postStatusNote("Demo traffic failed: ${e.message}")
            }
            syncWakeLockLocked()
            mainHandler.post { updateStatus() }
            return
        }
        val src: IqSource = when {
            dualMode -> adsbDriver
            else -> singleDriver
        } ?: return
        try {
            when (src) {
                is RtlSdrDriver -> {
                    if (!src.setSampleRateHz(SdrConfig.ADSB_SAMPLE_RATE)) {
                        postStatusNote("ADS-B setup failed: ${src.lastError ?: "sample rate rejected"}")
                        return
                    }
                    // m6: PPM first, then a single tune to 1090 MHz.
                    src.setFrequencyCorrectionPpm(ppmAdsb)
                    if (!src.setCenterFrequencyHz(SdrConfig.ADSB_FREQ_HZ)) {
                        postStatusNote("ADS-B tune failed: ${src.lastError ?: "tune rejected"}")
                        return
                    }
                    src.setAutoGain(true)
                }
                is DemoIqSource -> {
                    // Live mode never uses the demo source for ADS-B.
                }
            }
        } catch (e: Exception) {
            postStatusNote("ADS-B source setup failed: ${e.message}")
            return
        }
        adsbRunning = true
        adsbQueue.clear()
        adsbSource = src
        try {
            src.start { bytes, len ->
                if (!adsbRunning) return@start
                val n = len.coerceIn(0, bytes.size)
                if (n > 0) adsbQueue.offer(bytes.copyOf(n))
            }
        } catch (e: Exception) {
            adsbRunning = false
            adsbSource = null
            postStatusNote("ADS-B source start failed: ${e.message}")
            return
        }
        adsbThread = Thread({ adsbLoop() }, "SdrAdsb").apply { start() }
        syncWakeLockLocked()
        mainHandler.post { updateStatus() }
    }

    private fun stopAdsbPumpLocked() {
        if (demoTrafficRunning) {
            try {
                DemoTraffic.stop()
            } catch (_: Exception) {
            }
            demoTrafficRunning = false
        }
        if (!adsbRunning && adsbThread == null) {
            try {
                adsbSource?.stop()
            } catch (_: Exception) {
            }
            adsbSource = null
            return
        }
        adsbRunning = false
        try {
            adsbSource?.stop()
        } catch (_: Exception) {
        }
        adsbSource = null
        try {
            adsbThread?.join(500)
        } catch (_: InterruptedException) {
        }
        adsbThread = null
        syncWakeLockLocked()
    }

    private fun stopAllLocked() {
        stopVoicePumpLocked()
        stopAdsbPumpLocked()
        currentDrivers.forEach {
            try {
                it.close()
            } catch (_: Exception) {
            }
        }
        currentDrivers = emptyList()
        adsbDriver = null
        voiceDriver = null
        singleDriver = null
        stopAudioPlayerLocked()
        releaseWakeLock()
    }

    /** Retune the voice source to [tunedFreqHz]; no-op if it isn't running. */
    private fun retuneVoiceLocked() {
        if (!voiceRunning) return
        // M2: flush queues queued before the retune so stale IQ is never
        // demodulated / decoded as if it came from the new frequency.
        voiceQueue.clear()
        adsbQueue.clear()
        lastRetuneUptimeMs = SystemClock.uptimeMillis()
        try {
            when (val src = voiceSource) {
                is RtlSdrDriver -> {
                    // m6: PPM first, then a single tune. M9: check the result.
                    src.setFrequencyCorrectionPpm(ppmVoice)
                    if (!src.setCenterFrequencyHz(tunedFreqHz)) {
                        postStatusNote("Retune failed: ${src.lastError ?: "tune rejected"}")
                    }
                }
                is DemoIqSource -> src.setCenterFrequencyHz(tunedFreqHz)
            }
        } catch (e: Exception) {
            postStatusNote("Retune failed: ${e.message}")
        }
    }

    /**
     * M3: rebuild the FM demodulator for the tuned band — 75 kHz deviation
     * with de-emphasis for FM broadcast (88–108 MHz), 5 kHz deviation and
     * NO de-emphasis for narrowband (NOAA / 2 m / 70 cm). The driver worker
     * adds a 4th FmDemodulator parameter `applyDeemphasis: Boolean = true`.
     */
    private fun rebuildFmDemod() {
        val wide = tunedFreqHz in 88_000_000L..108_000_000L
        isFmWide = wide
        fmDemod = FmDemodulator(
            radioSpanHz,
            if (wide) 75000f else 5000f,
            24000,
            applyDeemphasis = wide
        )
    }

    /** v1.3: rebuild the AM demodulator for the current span rate. The AM
     *  demodulator is built with the IQ rate, so a span change must rebuild
     *  it too (mirror of [rebuildFmDemod]). */
    private fun rebuildAmDemod() {
        amDemod = AmDemodulator(radioSpanHz, 12000)
    }

    /** v1.3: text for the span toggle button. */
    private fun spanButtonText(): String =
        if (radioSpanHz == SdrConfig.RADIO_SAMPLE_RATE_WIDE) "Span: Wide 2.4 MHz"
        else "Span: Narrow 1.0 MHz"

    /** v1.3: the other span rate (the button cycles Narrow ↔ Wide). */
    private fun toggleSpanHz(): Int =
        if (radioSpanHz == SdrConfig.RADIO_SAMPLE_RATE_WIDE) SdrConfig.RADIO_SAMPLE_RATE
        else SdrConfig.RADIO_SAMPLE_RATE_WIDE

    /**
     * v1.3: switch the voice sample rate / display span (Narrow 1.024 MHz
     * or Wide 2.4 MHz). Runs on the UI thread; the live path is reconfigured
     * on the control thread: the choice is persisted, the demodulators are
     * rebuilt for the new rate, the shared span is re-based on it (zoom
     * stays relative to the new full span), and a running voice stream is
     * restarted at the new rate. The ADS-B pump is untouched — it always
     * runs at its own 2.4 MSPS.
     */
    private fun setRadioSpan(rateHz: Int) {
        val newRate = when (rateHz) {
            SdrConfig.RADIO_SAMPLE_RATE_WIDE -> SdrConfig.RADIO_SAMPLE_RATE_WIDE
            else -> SdrConfig.RADIO_SAMPLE_RATE
        }
        if (newRate == radioSpanHz) return
        radioSpanHz = newRate
        prefs.edit().putInt(KEY_SPAN_HZ, newRate).apply()
        spanButton.text = spanButtonText()
        rebuildAmDemod()
        rebuildFmDemod()
        viewSpan.setView(tunedFreqHz, radioSpanHz)
        postControl {
            if (voiceRunning) {
                stopVoicePumpLocked()
                startVoicePumpLocked()
            }
        }
        statusNote = "Span ${if (newRate == SdrConfig.RADIO_SAMPLE_RATE_WIDE) "2.4 MHz" else "1.0 MHz"}"
        updateStatus()
    }

    // M8: control-thread watchdog, ~1 s. Surfaces a new driver lastError on
    // the status bar and rebuilds the drivers when a running stream dies
    // (dongle closed / unplugged without a detach event).
    private val watchdogTick = object : Runnable {
        override fun run() {
            try {
                checkDriversLocked()
            } catch (_: Exception) {
            }
            try {
                controlHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
            } catch (_: Exception) {
            }
        }
    }

    private fun checkDriversLocked() {
        val drivers = listOfNotNull(adsbDriver, voiceDriver, singleDriver)
        for (d in drivers) {
            val err = try {
                d.lastError
            } catch (_: Exception) {
                null
            }
            if (err != null && err != lastDriverErrorSeen) {
                lastDriverErrorSeen = err
                postStatusNote("Dongle: $err")
            }
        }
        if ((!voiceRunning && !adsbRunning && !demoTrafficRunning) || demoModeActive) return
        val dead = drivers.any { d ->
            val inUse = (voiceRunning && (d === voiceDriver || d === singleDriver)) ||
                (adsbRunning && (d === adsbDriver || d === singleDriver))
            if (!inUse) return@any false
            try {
                !d.isOpen
            } catch (_: Exception) {
                true
            }
        }
        if (dead) {
            val now = SystemClock.uptimeMillis()
            if (now - lastWatchdogRebuildMs < 5000L) return // one rebuild per death
            lastWatchdogRebuildMs = now
            postStatusNote("Dongle stream died — rebuilding drivers")
            rebuildDriversLocked()
        }
    }

    // ---- audio player (guarded by audioLock; re-created per mode rate) ----

    private fun ensureAudioPlayerLocked() {
        // m16: AudioPlayer (AudioTrack) must be created off the main thread;
        // bounce to the control thread if a caller ever runs on main.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            postControl { ensureAudioPlayerLocked() }
            return
        }
        val rate = when (mode) {
            RadioMode.AM -> 12000
            RadioMode.FM -> 24000
            RadioMode.ADSB -> 0
        }
        synchronized(audioLock) {
            if (rate == 0) {
                stopAudioPlayerLocked()
                return
            }
            if (audioPlayer == null || audioPlayerRate != rate) {
                stopAudioPlayerLocked()
                try {
                    audioPlayer = AudioPlayer(rate).also {
                        it.start()
                        it.setMuted(true)
                    }
                    audioPlayerRate = rate
                    lastMuted = true
                } catch (e: Exception) {
                    audioPlayer = null
                    postStatusNote("Audio unavailable: ${e.message}")
                }
            }
        }
    }

    private fun stopAudioPlayerLocked() {
        synchronized(audioLock) {
            try {
                audioPlayer?.stop()
            } catch (_: Exception) {
            }
            audioPlayer = null
            audioPlayerRate = 0
        }
    }

    // ---- wake lock ----

    private fun syncWakeLockLocked() {
        val want = voiceRunning || adsbRunning || demoTrafficRunning
        val wl = wakeLock ?: return
        try {
            if (want && !wl.isHeld) wl.acquire()
            else if (!want && wl.isHeld) wl.release()
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
    }

    // =====================================================================
    // Voice processing loop (own thread)
    // =====================================================================

    private fun voiceLoop() {
        val block = ByteArray(BLOCK_BYTES)
        var filled = 0
        val pcm = ShortArray(8192)
        while (voiceRunning) {
            val chunk = try {
                voiceQueue.poll(100, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                null
            } ?: continue
            var off = 0
            while (off < chunk.size && voiceRunning) {
                val n = minOf(BLOCK_BYTES - filled, chunk.size - off)
                chunk.copyInto(block, filled, off, off + n)
                filled += n
                off += n
                if (filled == BLOCK_BYTES) {
                    processVoiceBlock(block, pcm)
                    filled = 0
                }
            }
        }
    }

    private fun processVoiceBlock(block: ByteArray, pcm: ShortArray) {
        // M6: FFT once per display frame (~66 ms) on the most recent block,
        // and only while the Radio screen is visible. Dsp.fftMagnitudesDb
        // still allocates its working arrays per call (DSP module owns that);
        // gating the call rate is the UI-side fix.
        val now = SystemClock.uptimeMillis()
        if (screen == Screen.RADIO && now - lastSpectrumMs >= 66) { // ~15 fps
            lastSpectrumMs = now
            val mags = try {
                Dsp.fftMagnitudesDb(block, BLOCK_BYTES, FFT_SIZE)
            } catch (_: Exception) {
                null
            }
            if (mags != null) {
                // M1: the span peak drives the meter only. Squelch and the
                // scanner key off power in a narrow window around the
                // centre bin(s): +/-12.5 kHz (or the demodulator bandwidth
                // for wide FM). Bin width is sampleRate / (FFT_SIZE/2).
                var spanPeak = -120f
                for (v in mags) if (v > spanPeak) spanPeak = v
                peakDb = spanPeak
                val halfWidthHz = if (mode == RadioMode.FM && isFmWide) 100_000.0 else 12_500.0
                // v1.3: bin width follows the selected span rate.
                val binWidthHz = radioSpanHz.toDouble() / (FFT_SIZE / 2)
                val halfBins = (halfWidthHz / binWidthHz).roundToInt().coerceAtLeast(1)
                val centre = mags.size / 2
                var centrePeak = -120f
                for (i in (centre - halfBins).coerceAtLeast(0)..(centre + halfBins).coerceAtMost(mags.size - 1)) {
                    if (mags[i] > centrePeak) centrePeak = mags[i]
                }
                centerPeakDb = centrePeak
                spectrumView.updateSpectrum(mags, tunedFreqHz, radioSpanHz)
                waterfallView.pushRow(mags)
                mainHandler.post { updateMeter() }
                if (now - lastIdentifyMs >= 500) {
                    lastIdentifyMs = now
                    try {
                        val sigs = SignalIdentifier.identify(
                            mags, tunedFreqHz, radioSpanHz
                        )
                        waterfallView.setSignals(sigs)
                        spectrumView.setSignals(sigs)
                    } catch (_: Exception) {
                    }
                }
            }
        }
        if (mode == RadioMode.AM || mode == RadioMode.FM) {
            try {
                val n = if (mode == RadioMode.AM) {
                    amDemod.demodulate(block, BLOCK_BYTES, pcm)
                } else {
                    fmDemod.demodulate(block, BLOCK_BYTES, pcm)
                }
                if (n > 0) {
                    // v1.6: in demo mode the demodulated audio is
                    // muted whenever clips or TTS own the audio
                    // (demoDemodMuted, set by the router) — the AM
                    // test tone and the FM warble must never sound
                    // underneath a clip or the TTS voice. Live mode
                    // is never gated here.
                    val muted = !audioOn || centerPeakDb < squelchDb ||
                        (demoModeActive && demoDemodMuted)
                    synchronized(audioLock) {
                        val ap = audioPlayer
                        if (ap != null) {
                            if (muted != lastMuted) {
                                ap.setMuted(muted)
                                lastMuted = muted
                            }
                            if (!muted) ap.write(pcm, n)
                        }
                    }
                    // m7: while squelched/muted, record silence, not noise.
                    if (recording) {
                        if (muted) writeRecSilence(n) else writeRecPcm(pcm, n)
                    }
                }
            } catch (_: Exception) {
                // A bad demod chunk must not kill the loop.
            }
        }
    }

    // =====================================================================
    // ADS-B processing loop (own thread)
    // =====================================================================

    private fun adsbLoop() {
        while (adsbRunning) {
            val chunk = try {
                adsbQueue.poll(100, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                null
            } ?: continue
            try {
                val frames = adsbDecoder.feedIq(chunk, chunk.size)
                for (f in frames) {
                    try {
                        tracker.onFrame(f)
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
                // A bad IQ chunk must not kill the loop.
            }
        }
    }

    // =====================================================================
    // Radar screen: refresh, GPS, range
    // =====================================================================

    private val radarRefresh = object : Runnable {
        override fun run() {
            try {
                if (screen == Screen.RADAR) refreshRadarNow()
            } catch (_: Exception) {
            }
            mainHandler.postDelayed(this, 500) // ~2 fps
        }
    }

    private fun refreshRadarNow() {
        try {
            tracker.prune(System.currentTimeMillis())
            val sorted = tracker.aircraft()
                .sortedBy { tracker.distanceNm(it) ?: Double.MAX_VALUE }
            // M11: clear the highlight / centre override when the
            // highlighted aircraft leaves the list.
            if (highlightedIcao != null && sorted.none { it.icao == highlightedIcao }) {
                highlightedIcao = null
                try {
                    radarView.highlight(null)
                    radarView.clearCenterOverride()
                    aircraftListView.setSelectedIcao(null)
                } catch (_: Exception) {
                }
            }
            radarView.setAircraft(sorted, radarCenterLat, radarCenterLon, rangeNm)
            aircraftListView.setAircraft(sorted, radarCenterLat, radarCenterLon)
            radarStatusView.text = "$radarStatusNote · ${sorted.size} aircraft"
        } catch (_: Exception) {
            // Never crash on a radar refresh.
        }
    }

    private fun updateRadarStatus() {
        radarStatusView.text = radarStatusNote
    }

    private fun applyRange() {
        rangeNm = RANGES_NM[rangeIdx]
        rangeLabel.text = "Range ${rangeNm.toInt()} NM"
        try {
            radarView.rangeNm = rangeNm
        } catch (_: Exception) {
        }
        refreshRadarNow()
    }

    // M18: re-checked on every Radar-screen entry, never trusted once.
    private fun ensureRadarLocation() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            locationDenied = false
            gpsRetryButton?.visibility = View.GONE
            applyLastKnownLocation()
            requestFreshLocation()
        } else if (!locationRequested) {
            locationRequested = true
            requestPermissions(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), REQ_LOCATION
            )
        } else {
            // Previously denied: show the retry button instead of silently
            // staying on the home position.
            gpsRetryButton?.visibility = View.VISIBLE
            radarStatusNote = "Location denied — using home position (Panama City, FL). Tap Retry GPS to allow it."
            updateRadarStatus()
        }
    }

    private fun useLocation(loc: Location, source: String) {
        radarCenterLat = loc.latitude
        radarCenterLon = loc.longitude
        tracker.setCenter(loc.latitude, loc.longitude)
        radarStatusNote = String.format(
            Locale.US, "Radar center: %s %.4f, %.4f", source, loc.latitude, loc.longitude
        )
        updateRadarStatus()
        refreshRadarNow()
    }

    private fun applyLastKnownLocation() {
        try {
            val nowNs = SystemClock.elapsedRealtimeNanos()
            fun fresh(loc: Location?): Location? {
                if (loc == null) return null
                val ageMs = (nowNs - loc.elapsedRealtimeNanos) / 1_000_000L
                return if (ageMs in 0..LOCATION_MAX_AGE_MS) loc else null
            }
            val loc = fresh(locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER))
                ?: fresh(locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER))
            if (loc != null) {
                useLocation(loc, "GPS")
            } else {
                radarStatusNote = "No fresh GPS fix yet — using home position (Panama City, FL)"
                updateRadarStatus()
                refreshRadarNow()
            }
        } catch (e: SecurityException) {
            radarStatusNote = "Location unavailable — using home position (Panama City, FL)"
            updateRadarStatus()
            refreshRadarNow()
        } catch (_: Exception) {
            radarStatusNote = "Location error — using home position (Panama City, FL)"
            updateRadarStatus()
            refreshRadarNow()
        }
    }

    /** Ask for one fresh fix; the listener removes itself on first fix. */
    private fun requestFreshLocation() {
        try {
            removeGpsUpdates()
            val listener = object : LocationListener {
                override fun onLocationChanged(loc: Location) {
                    useLocation(loc, "GPS")
                    removeGpsUpdates()
                }

                override fun onProviderEnabled(provider: String) {}
                override fun onProviderDisabled(provider: String) {}
            }
            gpsListener = listener
            locationManager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER, 0L, 0f, listener, Looper.getMainLooper()
            )
            // Give up after 15 s and stay on the last-known / home centre.
            mainHandler.postDelayed({ removeGpsUpdates() }, 15000L)
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
    }

    private fun removeGpsUpdates() {
        val l = gpsListener ?: return
        gpsListener = null
        try {
            locationManager.removeUpdates(l)
        } catch (_: Exception) {
        }
    }

    // =====================================================================
    // Aircraft detail dialog + ATC tap-to-tune
    // =====================================================================

    private fun showAircraftDetail(a: Aircraft) {
        val detailText = try {
            aircraftDetailText(a, radarCenterLat, radarCenterLon)
        } catch (e: Exception) {
            "Details unavailable: ${e.message}"
        }
        val scroll = ScrollView(this)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val textView = TextView(this).apply {
            text = detailText
            textSize = 15f
            setTextColor(Color.WHITE)
        }
        layout.addView(textView)

        // ATC estimate as its own tappable row, separate from the text block.
        // Shown ONLY when the tracker has an estimate — never an invented
        // frequency. The estimate stays visibly labeled as an estimate, with
        // the data-as-of date.
        val est = try {
            tracker.atcEstimateFor(a)
        } catch (_: Exception) {
            null
        }
        var dialog: AlertDialog? = null
        if (est != null) {
            val atcButton = Button(this).apply {
                text = "ATC (est.): ${fmtMhz(est.freqHz)} MHz · ${est.facility} (${est.kind}) — tap to listen"
                minHeight = dp(48)
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#2E5AAC"))
                setOnClickListener {
                    dialog?.dismiss()
                    tuneToAtc(est)
                }
            }
            layout.addView(atcButton, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            val note = TextView(this).apply {
                text = "Estimate only — not a certain frequency. Data as of ${AtcLookup.DATA_AS_OF}."
                textSize = 12f
                setTextColor(Color.parseColor("#9FB4D8"))
                setPadding(0, dp(6), 0, 0)
            }
            layout.addView(note)
        }
        scroll.addView(layout)
        dialog = AlertDialog.Builder(this)
            .setTitle(a.callsign?.takeIf { it.isNotBlank() } ?: a.icao)
            .setView(scroll)
            .setPositiveButton("Close", null)
            .create()
        detailDialog = dialog
        // v1.2: closing the detail view no longer clears the highlight or
        // the centre override — the selection is persistent until another
        // aircraft is picked or empty radar space is tapped.
        dialog.setOnDismissListener {
            detailDialog = null
        }
        dialog.show()
        // The radar keeps updating underneath: the refresh runnable is not
        // paused while this dialog is open.
    }

    /** Tune the receiver to an ATC estimate: AM, Radio screen, audio on. */
    private fun tuneToAtc(est: AtcEstimate) {
        stopScan()
        mode = RadioMode.AM
        prefs.edit().putString(KEY_MODE, "AM").apply()
        updateModeButtons()
        setAudioOn(true)
        setTunedFrequency(est.freqHz, FollowRule.HARD_CENTRE)
        showScreen(Screen.RADIO)
        statusNote = "Tuned to ATC (est.) ${fmtMhz(est.freqHz)} MHz — ${est.facility}"
        updateStatus()
    }

    // =====================================================================
    // Airband scanner (118–137 MHz, 25 kHz steps, 150 ms dwell)
    // =====================================================================

    private val scanTick = object : Runnable {
        override fun run() {
            if (!scanning) return
            val now = SystemClock.uptimeMillis()
            // M2/m15: dwell on the current channel until a fresh
            // post-retune block has been measured before judging it.
            if (now < scanDwellUntilMs || now - lastRetuneUptimeMs < SCAN_DWELL_MS) {
                mainHandler.postDelayed(this, SCAN_DWELL_MS)
                return
            }
            if (centerPeakDb > squelchDb) lastSignalMs = now
            val holding = now - lastSignalMs < SCAN_HOLD_MS
            if (!holding) {
                scanFreqHz += SCAN_STEP_HZ
                if (scanFreqHz > SCAN_HIGH_HZ) scanFreqHz = SCAN_LOW_HZ
                scanDwellUntilMs = now + SCAN_DWELL_MS
                setTunedFrequency(scanFreqHz, FollowRule.NUDGE)
            }
            mainHandler.postDelayed(this, SCAN_DWELL_MS)
        }
    }

    private fun startScan() {
        setMode(RadioMode.AM)
        scanning = true
        lastSignalMs = 0L
        scanFreqHz = if (tunedFreqHz in SCAN_LOW_HZ..SCAN_HIGH_HZ) tunedFreqHz else SCAN_LOW_HZ
        scanButton.text = "■ Stop scan"
        // m15: dwell on the starting channel first.
        scanDwellUntilMs = SystemClock.uptimeMillis() + SCAN_DWELL_MS
        setTunedFrequency(scanFreqHz, FollowRule.NUDGE)
        mainHandler.postDelayed(scanTick, SCAN_DWELL_MS)
        updateStatus()
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        mainHandler.removeCallbacks(scanTick)
        scanButton.text = "▶ Scan 118–137 MHz"
        updateStatus()
    }

    // =====================================================================
    // Bookmarks (SharedPreferences)
    // =====================================================================

    private fun loadBookmarks() {
        bookmarks = prefs.getStringSet(KEY_BOOKMARKS, emptySet())
            ?.mapNotNull { it.toLongOrNull() }
            ?.toMutableSet() ?: mutableSetOf()
    }

    // =====================================================================
    // User presets (v1.7, SharedPreferences)
    // =====================================================================

    private fun loadUserPresets() {
        userPresets = UserPresets.decode(prefs.getString(KEY_USER_PRESETS, null))
    }

    private fun saveUserPresets() {
        prefs.edit().putString(KEY_USER_PRESETS, UserPresets.encode(userPresets)).apply()
    }

    private fun saveBookmarks() {
        prefs.edit()
            .putStringSet(KEY_BOOKMARKS, bookmarks.map { it.toString() }.toSet())
            .apply()
    }

    private fun addBookmark() {
        if (bookmarks.add(tunedFreqHz)) {
            saveBookmarks()
            refreshBookmarkChips()
            toast("Saved ${fmtMhz(tunedFreqHz)} MHz")
        } else {
            toast("Already saved")
        }
    }

    private fun refreshBookmarkChips() {
        bookmarkRow.removeAllViews()
        if (bookmarks.isEmpty()) {
            bookmarkRow.addView(TextView(this).apply {
                text = "No bookmarks yet — tap + Add current to save this frequency"
                setTextColor(Color.parseColor("#5A7DB8"))
                textSize = 13f
                gravity = Gravity.CENTER_VERTICAL
                minHeight = dp(48)
            })
            return
        }
        for (hz in bookmarks.sorted()) {
            val chip = makeButton(fmtMhz(hz)).apply {
                setOnClickListener { userTune(hz, FollowRule.HARD_CENTRE) }
                setOnLongClickListener {
                    bookmarks.remove(hz)
                    saveBookmarks()
                    refreshBookmarkChips()
                    toast("Removed ${fmtMhz(hz)} MHz")
                    true
                }
            }
            bookmarkRow.addView(chip, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    // =====================================================================
    // PPM correction (per dongle role)
    // =====================================================================

    private fun loadPpm() {
        ppmAdsb = prefs.getInt(KEY_PPM_ADSB, 0).coerceIn(PPM_MIN, PPM_MAX)
        ppmVoice = prefs.getInt(KEY_PPM_VOICE, 0).coerceIn(PPM_MIN, PPM_MAX)
    }

    private fun currentPpm(role: String): Int = if (role == "adsb") ppmAdsb else ppmVoice

    private fun ppmText(ppm: Int): String = "$ppm ppm"

    private fun setPpm(role: String, value: Int) {
        val v = value.coerceIn(PPM_MIN, PPM_MAX)
        if (role == "adsb") {
            ppmAdsb = v
            prefs.edit().putInt(KEY_PPM_ADSB, v).apply()
            ppmAdsbValue.text = ppmText(v)
        } else {
            ppmVoice = v
            prefs.edit().putInt(KEY_PPM_VOICE, v).apply()
            ppmVoiceValue.text = ppmText(v)
        }
        postControl { applyPpmLocked(role) }
        updateStatus()
    }

    /** Apply a role's PPM to the dongle currently performing that role. */
    private fun applyPpmLocked(role: String) {
        try {
            if (role == "adsb") {
                adsbDriver?.setFrequencyCorrectionPpm(ppmAdsb)
                if (adsbRunning && singleDriver != null) {
                    singleDriver?.setFrequencyCorrectionPpm(ppmAdsb)
                }
            } else {
                voiceDriver?.setFrequencyCorrectionPpm(ppmVoice)
                if (voiceRunning && singleDriver != null) {
                    singleDriver?.setFrequencyCorrectionPpm(ppmVoice)
                }
            }
        } catch (e: Exception) {
            postStatusNote("PPM set failed: ${e.message}")
        }
    }

    // =====================================================================
    // WAV recording (demodulated PCM)
    // =====================================================================

    private fun toggleRecording() {
        if (recording) stopRecording() else startRecording()
    }

    private fun startRecording() {
        val rate = when (mode) {
            RadioMode.AM -> 12000
            RadioMode.FM -> 24000
            RadioMode.ADSB -> {
                toast("Recording needs AM or FM mode")
                return
            }
        }
        try {
            synchronized(recLock) {
                recFile = File(cacheDir, "sdr_rec.pcm").apply { if (exists()) delete() }
                recOut = FileOutputStream(recFile)
            }
            recRate = rate
            recSamples = 0L
            recording = true
            recordButton.text = "■ Stop recording"
            statusNote = "Recording…"
            updateStatus()
        } catch (e: Exception) {
            toast("Could not start recording: ${e.message}")
        }
    }

    private fun stopRecording() {
        recording = false
        recordButton.text = "● Record"
        val file: File?
        val rate: Int
        val samples: Long
        synchronized(recLock) {
            try {
                recOut?.close()
            } catch (_: Exception) {
            }
            recOut = null
            file = recFile
            recFile = null
            rate = recRate
            samples = recSamples
        }
        if (file == null || !file.exists() || samples <= 0) {
            statusNote = "Recording empty — nothing saved"
            updateStatus()
            return
        }
        // M15: MediaStore save on a background thread, streaming the temp
        // file in chunks — never the whole file in RAM, never on main.
        Thread({ saveWavStreaming(file, rate, samples) }, "SdrWavSave").start()
    }

    /** Stream the temp PCM file into a WAV in Downloads/SdrRadio. */
    private fun saveWavStreaming(pcmFile: File, rate: Int, samples: Long) {
        val dataLen = (samples * 2L).coerceAtMost((Int.MAX_VALUE - 44).toLong()).toInt()
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "SDR_$ts.wav"
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "audio/x-wav")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/SdrRadio")
                }
                val uri = contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                ) ?: throw IllegalStateException("MediaStore insert failed")
                contentResolver.openOutputStream(uri)?.use { os ->
                    os.write(wavHeader(dataLen, rate))
                    streamPcmInto(os, pcmFile, dataLen)
                } ?: throw IllegalStateException("Could not open $name for writing")
                statusNote = "Saved Downloads/SdrRadio/$name"
            } else {
                // Pre-Android 10 fallback: app-private external storage, no
                // permission needed.
                val dir = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "SdrRadio")
                    .apply { mkdirs() }
                FileOutputStream(File(dir, name)).use { os ->
                    os.write(wavHeader(dataLen, rate))
                    streamPcmInto(os, pcmFile, dataLen)
                }
                statusNote = "Saved $name (app storage — MediaStore needs Android 10+)"
            }
        } catch (e: Exception) {
            statusNote = "Recording save failed: ${e.message}"
        } finally {
            try {
                pcmFile.delete()
            } catch (_: Exception) {
            }
        }
        mainHandler.post { updateStatus() }
    }

    /** Copy at most [dataLen] PCM bytes from [pcmFile] to [os] in 64 KiB chunks. */
    private fun streamPcmInto(os: OutputStream, pcmFile: File, dataLen: Int) {
        pcmFile.inputStream().buffered(65536).use { inp ->
            val buf = ByteArray(65536)
            var remaining = dataLen.toLong()
            while (remaining > 0) {
                val n = inp.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (n <= 0) break
                os.write(buf, 0, n)
                remaining -= n
            }
        }
    }

    private fun writeRecPcm(pcm: ShortArray, n: Int) {
        synchronized(recLock) {
            val out = recOut ?: return
            try {
                val bytes = ByteArray(n * 2)
                for (i in 0 until n) {
                    val v = pcm[i].toInt()
                    bytes[i * 2] = (v and 0xFF).toByte()
                    bytes[i * 2 + 1] = (v shr 8 and 0xFF).toByte()
                }
                out.write(bytes)
                recSamples += n
            } catch (_: Exception) {
                recWriteFailed()
            }
        }
    }

    /** m7: write n samples of silence (squelched recording). */
    private fun writeRecSilence(n: Int) {
        synchronized(recLock) {
            val out = recOut ?: return
            try {
                var remaining = n * 2
                while (remaining > 0) {
                    val chunk = minOf(remaining, silenceBytes.size)
                    out.write(silenceBytes, 0, chunk)
                    remaining -= chunk
                }
                recSamples += n
            } catch (_: Exception) {
                recWriteFailed()
            }
        }
    }

    private fun recWriteFailed() {
        // Recording failed mid-stream: stop cleanly, keep the radio.
        recording = false
        mainHandler.post {
            recordButton.text = "● Record"
            statusNote = "Recording stopped (write error)"
            updateStatus()
        }
    }

    /** 44-byte PCM WAV header (16-bit mono). Sizes are final at write time. */
    private fun wavHeader(dataLen: Int, rate: Int): ByteArray {
        val out = ByteArrayOutputStream(44)
        fun w(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun i(v: Int) {
            out.write(v and 0xFF)
            out.write(v shr 8 and 0xFF)
            out.write(v shr 16 and 0xFF)
            out.write(v shr 24 and 0xFF)
        }
        fun s(v: Int) {
            out.write(v and 0xFF)
            out.write(v shr 8 and 0xFF)
        }
        w("RIFF")
        i(36 + dataLen)
        w("WAVE")
        w("fmt ")
        i(16)
        s(1) // PCM
        s(1) // mono
        i(rate)
        i(rate * 2) // byte rate
        s(2) // block align
        s(16) // bits per sample
        w("data")
        i(dataLen)
        return out.toByteArray()
    }

    // =====================================================================
    // Small helpers
    // =====================================================================

    private fun fmtMhz(hz: Long): String = String.format(Locale.US, "%.3f", hz / 1_000_000.0)

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
