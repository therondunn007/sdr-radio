# SDR Radio — history log

Package `com.therondunn007.sdr`. Working name "SDR Radio" (Theron can rename later).
Receive-only SDR app for Theron's Samsung Galaxy Z Fold 5, using his saved
"SDR kit": RTL-SDR Blog V4L dongle (RTL2832U + R828S, 500 kHz–1.766 GHz,
built-in HF upconverter) with dipole antenna kit, USB-C OTG adapter,
FlightAware 1090 MHz ADS-B antenna. Repo: github.com/therondunn007/sdr-radio
(public). Release URL pattern:
`https://github.com/therondunn007/sdr-radio/releases/download/v<ver>/sdr-radio.apk`

## Spec (Theron, Dec 9, 2026)
- Receive-only. NO transmit (needs a HackRF-type device + separate amateur
  license). Must use ALL of the kit equipment.
- Live spectrum display AND live waterfall graph.
- FM/AM demodulation with audio output; frequency entry + presets for
  airband 118–137 MHz, FM broadcast 88–108 MHz, NOAA weather ~162 MHz,
  2m/70cm ham, ADS-B 1090 MHz.
- ADS-B 1090 MHz decoding (Mode S DF17, CPR positions) with a RADAR-TYPE
  display: range rings, aircraft markers, all aircraft info (callsign,
  altitude, speed, heading, distance).
- DEMO/SIMULATED MODE: look the app over and adjust it BEFORE the equipment
  arrives; demo shows a simulated waterfall/spectrum and simulated aircraft
  on the radar with no dongle plugged in.
- USB permission flow (Android USB Host API, user grants access on plug-in).
- Waterfall signal identification: a peak standing out above the noise gets
  a label at the bottom of the waterfall under the signal — frequency,
  likely service from a built-in allocation table, modulation/bandwidth
  where determinable, signal strength. Unknown signals are labeled unknown
  with frequency + strength; never guess.
- Waterfall zoom: pinch and/or zoom buttons zoom into a band and back out to
  the full span; signal ID labels and frequency scale stay correct at every
  zoom level.
- Waterfall fine-tune: tap/drag on the waterfall moves the tuned frequency
  to that spot; fine step buttons and/or a fine slider for precise
  adjustment; tuned marker and signal ID labels follow the tuned frequency.
- Radar tap detail (required): tapping an aircraft target opens a detail
  view with everything it broadcasts — callsign, ICAO, lat/lon, altitude,
  ground speed, heading/track, vertical rate, squawk, distance/bearing from
  the phone. Radar keeps running underneath while details are open.
- Radar side list: a list panel next to the radar showing every aircraft
  detected, each row with callsign, altitude, distance, nearest first.
  Tapping a row opens the same detail view. List and radar stay in sync,
  updating live. Two-way link: tapping a list row also centers/highlights
  that target on the radar and shows its details.
- ATC frequency lookup (required): for each ADS-B aircraft, estimate the ATC
  frequency it is likely on from its position and altitude, using a bundled
  ATC frequency database (ARTCC sector frequencies for en-route aircraft at
  altitude; approach/departure/tower for low aircraft near an airport).
  Shown in the aircraft detail view, clearly labeled as an ESTIMATE (the
  aircraft does not broadcast its frequency; sectors split/combine and
  handoffs happen). Tapping the estimated frequency tunes the SDR receiver
  straight to it. Bundled snapshot carries a "data as of" date shown in
  the app, since sector data changes over time.
- Dual-dongle support (required): two RTL-SDR dongles at once via a USB hub —
  one stays parked on 1090 MHz for ADS-B, the second follows the tuned voice
  frequency, so ATC can be heard while ADS-B keeps running. The app manages
  two USB SDR devices and two sample streams at the same time, shows which
  dongle is doing what, and falls back gracefully to single-dongle mode when
  only one is plugged in (ADS-B and voice share that one dongle, with a clear
  note that they cannot run together on one dongle). USB permission is
  handled for both devices.
- Device profiles (required): the app ships with profiles for Theron's exact
  kit. Detecting the RTL-SDR Blog V4L (USB vendor/product IDs) loads the
  V4L-specific configuration: R828S tuner settings, 500 kHz–1.766 GHz range,
  gain tables and sample rates suited to that tuner, 1 PPM TCXO (minimal
  frequency error). Each dongle gets a role profile: ADS-B dongle on 1090 MHz
  paired with the FlightAware antenna, voice dongle paired with the dipole
  antenna kit. A per-dongle frequency-correction (PPM offset) setting lets
  any small error be calibrated once the hardware arrives. The app
  recognizes his kit as the supported, tested configuration — not a generic
  dongle.
- Sensible extras (authorized Dec 9, 2026): airband scanner (sweep 118–137,
  stop on active), squelch, audio WAV recording, favorite frequency
  bookmarks, signal-strength meter, ADS-B aircraft list sorted by distance,
  tap-an-aircraft for full details, position trails, phone GPS as radar
  center with range/bearing. Core first; extras audited too.
- HARD GATE (Theron, twice before on other builds): audit the code for bugs
  BEFORE publishing. Audit, fix, then publish. No unaudited release.

## Toolchain (proven Motion Watch pattern, no Gradle)
Android SDK `~/android-sdk` (build-tools 34.0.0, platform android-34),
Kotlin 1.9.24 at `~/kotlin/kotlinc`, Temurin JDK 17 at `~/jdk-17.0.21.1+2`.
aapt2 + kotlinc + d8 + zipalign + apksigner. minSdk 26, targetSdk 34
(do not raise blindly). Build: `./build.sh`. Pure-Kotlin RTL-SDR driver
via USB Host API (librtlsdr as protocol reference); no NDK.
Stable keystore `sdr-radio.keystore` (alias sdrradio) — NEVER regenerate.
`gh` CLI is present but NOT authenticated; GitHub repo + release upload go
through the parent agent's browser (Motion Watch pattern).

## Testing limits
No SDR dongle, no usable phone/emulator in this environment. The app
CANNOT be run against real hardware here. Verified here: clean compile,
badging (sdkVersion 26 / targetSdk 34), signature + cert fingerprint,
demo mode exercising waterfall + radar UI without hardware. Theron's phone
is the only real test; name untested-on-real-phone steps as untested.

## Version log
- v1.0 (code 1): first build. Full `./build.sh` passes (Dec 10, 2026 ~04:30 CST):
  SIGNATURE OK, package com.therondunn007.sdr, sdkVersion 26, targetSdk 34,
  APK 795,504 bytes.
  Stable signing cert SHA-256
  5ed343f441e1bb2bf43b6d1fce66ace75f7580a9af73240e0a669a46c55eb4d8 (CN=SDR Radio,
  O=Theron Dunn, C=US) — keystore `sdr-radio.keystore`, NEVER regenerate.
- Audit gate (Dec 10, 2026): full code audit of all 16 source files FAILED
  the first build — 7 blockers (GPIO5 polarity inverted, V4L band routing
  implemented as original V4, LNA AGC bit inverted, PLL fine-tune hardcoded,
  Demo/Live toggle never switched sources, HF bypass ordering, DF21 squawk
  dead), 24 majors, 16 minors. All fixed by three fix workers (driver/DSP,
  UI, ADS-B), then re-audited: RE-AUDIT PASS — all 7 blockers + 24 majors
  verified fixed in code with file:line evidence; JVM suite re-run 80/80.
  Four extra minors from the re-audit (28.8 MHz boundary, B4 comment,
  tracker-centre lock bypass, GPIO/band state ordering) fixed by the
  coordinator. Final build Dec 10, 2026 ~05:04 CST: SIGNATURE OK, same cert
  fingerprint, APK 807,792 bytes, SHA-256
  5e06565e9973a20df6b7c853cc6648feb5c7735905f2b2f14834ec918bc047a7.
  Downloadable copy: `~/workspace/your_files/sdr-radio/sdr-radio.apk`.
- v1.1 (code 2): STARTUP-CRASH FIX. v1.0 crashed on launch on Theron's Fold 5
  (Dec 10, 2026 ~00:58 CST, fresh install, no dongle): Android "app has a bug"
  dialog. Crash report (Downloads/SdrRadio) confirmed the cause:
  `IllegalArgumentException` at MainActivity.kt:295-298 — targetSdk 34 bans
  creating a PendingIntent with FLAG_MUTABLE and an implicit Intent, and the
  USB-permission Intent was implicit (action string only). Fix (MainActivity.kt:295-301):
  make the Intent explicit with `.setPackage(packageName)` and KEEP FLAG_MUTABLE
  (UsbManager.requestPermission must fill in EXTRA_DEVICE / EXTRA_PERMISSION_GRANTED
  when sending the broadcast, so FLAG_IMMUTABLE is wrong here). This is the
  Android 14 documented pattern for USB permission intents. Grep confirmed it
  is the only PendingIntent in the codebase — no other implicit-Intent
  PendingIntent-style call exists. Rebuilt Dec 10, 2026 ~07:02 CST: SIGNATURE OK,
  same cert SHA-256 5ed343f441e1bb2bf43b6d1fce66ace75f7580a9af73240e0a669a46c55eb4d8
  (keystore never regenerated), package com.therondunn007.sdr, versionCode 2,
  versionName 1.1, sdkVersion 26, targetSdk 34, APK 807,792 bytes, SHA-256
  ea346ef43e16e32b0081a2ae0508e3600ccaddcb3d27973634a1d40bab554668. JVM suite
  re-run after the fix: 80/80 PASS, 0 FAIL. Downloadable copy updated:
  `~/workspace/your_files/sdr-radio/sdr-radio.apk`.
- v1.1 CONFIRMED WORKING Dec 10, 2026 ~01:19 CST: launches on his Fold 5,
  demo mode works, test tone heard. His feedback: (1) demo has a test tone
  but NO simulated voice — wants simulated ATC voice in demo; (2) tapping a
  list row highlights the aircraft on the radar too briefly before the info
  screen pops up — wants the highlight to stay on the radar, with the detail
  popup opening on tap of the aircraft. Fix is v1.2 (below).
- v1.2 (code 3): LIST-TAP HIGHLIGHT + DEMO ATC VOICE. (1) List tap no
  longer opens the detail view: MainActivity.kt onRowTapped now only
  re-centres the radar and highlights the aircraft persistently
  (RadarView.highlight + amber callsign label, which already survived
  redraws; the problem was the dialog opening instantly and its dismiss
  listener clearing the highlight). The tapped row also stays selected
  (AircraftListView.setSelectedIcao, amber-tinted row). Tapping the
  highlighted aircraft on the radar opens the detail view, as does
  tapping any radar target directly. Closing the detail view no longer
  clears the highlight or centre override (showAircraftDetail dismiss
  listener now only clears the dialog ref, tracked in a detailDialog
  field; a list tap while a detail is open dismisses it and moves the
  highlight). The highlight clears only when another aircraft is picked,
  the highlighted aircraft leaves the list, or empty radar space is
  tapped (RadarView.onEmptySpaceTapped, new). (2) Demo voice: new
  DemoAtcVoice.kt speaks scripted ATC transmissions via Android
  TextToSpeech (US English, async init, 5–9 s cadence, skipped while
  speaking or when audio is off / below squelch), built by the pure-Kotlin
  AtcPhraseBook.kt from the simulated aircrafts' callsigns
  ("DAL1234" -> "Delta 1 2 3 4", controller instructions + readbacks,
  Atlanta/Jacksonville Center, Panama City Tower, Eglin/Tyndall Approach).
  While TTS is available the demo test tone is suppressed
  (DemoIqSource.toneEnabled=false leaves the AM carrier unmodulated but
  visible on the waterfall); if TTS init/language/engine is missing the
  tone stays as fallback and nothing crashes. TTS starts only in demo
  mode (syncDemoVoice from applyTopologyLocked), stops on pause/destroy
  and when leaving demo mode; live mode untouched, no network. JVM suite
  re-run after the changes: 94/94 PASS (was 80; +14 AtcPhraseBook checks —
  the suite caught two real bugs during development: a digit-table index
  crash on GA callsigns with a tail letter, and word-vs-numeral callsign
  spelling). Built Dec 10, 2026 ~07:27 CST: SIGNATURE OK, same cert
  SHA-256 5ed343f441e1bb2bf43b6d1fce66ace75f7580a9af73240e0a669a46c55eb4d8
  (keystore never regenerated), package com.therondunn007.sdr, versionCode 3,
  versionName 1.2, sdkVersion 26, targetSdk 34, APK 815,984 bytes, SHA-256
  9a42ccbbef2a06d3f97a58886d9e1ca42e43fe5689a003cdfd1affb4838d8f09.
  Downloadable copy updated: `~/workspace/your_files/sdr-radio/sdr-radio.apk`.
- v1.3 (code 4): TAP-TO-FOCUS + SHARED SPAN + WIDE SPAN OPTION + RESEARCH
  REFINEMENTS. (1) Tap-to-focus on the waterfall AND the spectrum analyzer
  (same gesture in both — Theron asked for the spectrum too): a single tap
  focuses the view on the tapped frequency — the display centres on it,
  the span halves around it (zoom 1x→2x→4x→8x→16x, capped at 16x), and the
  tuned marker moves there. Fine-tune step controls then adjust from that
  focused point; the view follows the tuned frequency per the three-tier
  rule below so the marker never disappears off-screen. Drag still tunes
  without changing zoom; pinch and the zoom buttons still work; double-tap
  or the always-visible "Full span" button returns both views to the full
  band span. (2) Shared span: new ViewSpan.kt holds one centre/span/zoom
  state for BOTH views (assigned by MainActivity to SpectrumView and
  WaterfallView); focusing/zooming in either updates the shared state so
  the other shows the same focused region. The FFT data and waterfall
  bitmap both still cover the FULL sample-rate span; the zoom window is
  applied only at draw time, so signal ID labels, the frequency scale and
  the tuned marker stay correct at every zoom level in both views.
  (3) Research refinements (SDRangel/GQRX/CubicSDR/AetherSDR/RF Analyzer):
  tap counts only if the finger moves <10 px and lifts within 300 ms
  (a drag never triggers a focus jump); pinch-zoom is anchored under the
  fingers (the frequency under the pinch point stays fixed — ViewSpan
  centre = focalFreq + span*(0.5 − fx/width)); +/- buttons zoom around
  the tuned frequency; three-tier follow rule — step/drag tuning only
  NUDGEs the view when the tuned line gets within 12% of the edge, a tap
  jump RECENTREs only if the target is off-screen or within 18% of an
  edge, a typed frequency / preset / bookmark / ATC jump HARD-CENTREs;
  an off-screen tuned frequency shows a tappable ◀ / ▶ chevron at the
  edge that hard-centres on it; long-press on empty space is Quick tune
  & zoom (jump-tune there and zoom in one gesture). (4) Span option: a
  "Span" button under the zoom row cycles Narrow 1.0 MHz (1.024 MSPS,
  default — current behaviour unchanged) ↔ Wide 2.4 MHz (2.4 MSPS, the
  RTL-SDR's stable maximum; 3.2 MSPS is NOT used, it drops samples).
  Persisted in prefs (KEY_SPAN_HZ) and restored on launch. Plumbing:
  radioSpanHz replaces the fixed RADIO_SAMPLE_RATE in the voice path —
  driver setSampleRateHz, DemoIqSource rate, AM + FM demodulator rebuilds
  (new rebuildAmDemod mirroring rebuildFmDemod), FFT bin width,
  spectrum/signal-ID input rates, and the shared span base; a span switch
  rebuilds both demodulators and restarts a running voice stream via
  postControl (stopVoicePumpLocked + startVoicePumpLocked). ADS-B is
  untouched — it always runs at its own 2.4 MSPS. Note: no driver change
  was needed — RtlSdrDriver.setSampleRateHzInternal ALREADY calls
  tunerSetBw(hz) with the actual rate, so the tuner IF filter tracks the
  stream rate (voice span or ADS-B 2.4 MSPS). JVM suite: 94 + 29 new ViewSpan checks (setView
  base-only semantics, focus halving + 16x cap, resetZoom, zoom steps,
  xToFreq/freqToX round-trip + unclamped-extrapolation contract, setView recentre at 1x, pinch
  focal pinning, NUDGE/RECENTRE_IF_EDGE/HARD_CENTRE behaviour,
  offScreenDirection, onChanged firing). The suite caught one real design
  question during development: freqToX/xToFreq do NOT clamp (the views
  hide the tuned marker with `if (tx in 0f..w)` and show the chevron
  instead, and a drag off the view edge keeps tuning) — the four
  clamping checks were corrected to assert the extrapolation contract.
  NOT built in v1.3 (follow-up recommendations): drag-a-rectangle-to-zoom
  as a primary gesture, palette changes, peak-hold, A/B markers.
  v1.4 follow-up (Theron's Dec 10, 2026 ~04:58 CST request, NOT in this
  build): real ATC chatter in demo mode matched to the tuned frequency's
  label — LiveATC streams are blocked by their terms (no third-party
  products / no dedicated app without consent), so the plan is bundled
  Freesound clips under CC0/CC-BY (tagged by facility: Tower/Approach/
  Center), crediting CC-BY authors in-app, keeping the LiveATC link
  button + TTS fallback.
  Built Dec 10, 2026 ~05:07 CST: SIGNATURE OK, same cert SHA-256
  5ed343f441e1bb2bf43b6d1fce66ace75f7580a9af73240e0a669a46c55eb4d8
  (keystore never regenerated), package com.therondunn007.sdr, versionCode 4,
  versionName 1.3, sdkVersion 26, targetSdk 34, APK 824,176 bytes, SHA-256
  6315a6325d617e2fd39ecf961acce0733f532f463541899b53450dfbde2682a3.
  JVM suite re-run after the changes: 123/123 PASS (was 94; +29 ViewSpan
  checks). Downloadable copy updated:
  `~/workspace/your_files/sdr-radio/sdr-radio.apk` (hash matches the build).
- v1.4 (code 5): REAL ATC CHATTER CLIPS IN DEMO MODE (matched to the
  tuned frequency's label) + LIVEATC LINK BUTTON. Theron's Dec 10, 2026
  ~04:58 CST request: actual chatter, not just the TTS voice, matched to
  the bands/labels. (1) Eight real ATC recordings from Freesound,
  bundled as res/raw MP3s (2,040,256 bytes total, verified valid MP3s
  with real audio, not silence — volumedetect mean -13 to -25 dB):
  Tower — atc_tower_1..4 (James UK tower clips atc3/atc6/atc7/atc9,
  3.9/6.9/13.9/10.0 s, CC0) + atc_airband; Approach — atc_approach_1
  (KBOS Boston Approach Final, trimmed to first 75 s, CC-BY 4.0) +
  atc_approach_2 (Brisbane North Approach, trimmed to first 75 s,
  CC-BY 4.0); Center/General — atc_airband ("Airband chatter",
  63 s, recorded on an RTL-SDR, CC0) + atc_general_1 (Vancouver Intl
  ATC, trimmed to first 60 s, CC-BY 3.0). Licenses verified from the
  Freesound pages (publicdomain/zero/1.0 for the CC0 clips;
  licenses/by/4.0 for KBOS/Brisbane; licenses/by/3.0 for Vancouver).
  Wikimedia/Internet Archive ATC files were NOT used — mostly
  crash/emergency recordings, unsuitable for demo chatter. (2) New pure
  DemoAtcClips.kt maps tuned frequency -> clip category via
  AtcLookup.kindForFrequencyHz (new: exact match on the bundled airport
  + ARTCC frequencies; null when unknown or ambiguous — e.g. 120.700
  MHz is Daytona Tower AND Charleston Approach, so it falls back to
  General rather than guessing; a frequency shared by several airports
  of the SAME kind still returns that kind). Category is re-read before
  every clip, so retuning switches the chatter; clips round-robin
  within a category. (3) New DemoAtcClipPlayer.kt (MediaPlayer) plays
  one clip at a time with a 2–6 s pause between transmissions, only
  when audio is on and the signal is above squelch (same gating as
  the TTS voice). A clip that fails to load/play is skipped for the
  session; if every clip in the category fails it reports unavailable
  and MainActivity falls back to the TTS voice, then the test tone.
  Clips play first and suppress TTS + tone while playing; TTS starts
  only on clip failure, so the two never speak over each other.
  Stops on pause/destroy and when leaving demo mode; live mode
  untouched, no network (bundled MP3s only). Clips play on the media
  stream; the SDR demod audio stays on its AudioTrack path. (4) "Listen
  on LiveATC" button under the Audio/Record/Mode row, with credit line
  "Audio via LiveATC.net". It opens liveatc.net in the browser — that
  airport's feed page (liveatc.net/search/?icao=Kxxx, verified URL
  pattern) when the tuned frequency is a single bundled airport's
  facility frequency, else the feed index
  (liveatc.net/feedindex.php). NO LiveATC stream URL is embedded or
  played in the app: their terms forbid third-party use of their
  streams in any third-party product. (5) CC-BY authors credited
  in-app (credits line under the LiveATC button: digifishmusic,
  -CASK-, 833-45) and here. JVM suite: 123 + 42 new v1.4 checks
  (kind/airport lookup incl. ambiguity cases, category mapping, clip
  lists, raw-name validity, LiveATC URLs incl. never-a-stream-URL).
  Built Dec 10, 2026 ~05:21 CST: SIGNATURE OK, same cert SHA-256
  5ed343f441e1bb2bf43b6d1fce66ace75f7580a9af73240e0a669a46c55eb4d8
  (keystore never regenerated), package com.therondunn007.sdr, versionCode 5,
  versionName 1.4, sdkVersion 26, targetSdk 34, APK 2,897,312 bytes, SHA-256
  9b286bbc66d880b0e57073a29c052cd6e4796c41af1d8fb0202abad8402d14ce.
  JVM suite re-run after the changes: 165/165 PASS (was 123; +42 v1.4
  checks). Downloadable copies updated:
  `~/workspace/your_files/sdr-radio/sdr-radio.apk` and
  `~/workspace/goals/sdr-receive-app/files/sdr-radio/sdr-radio.apk`
  (hashes match the build).
- v1.5 (code 6): DEMO AUDIO FOR EVERY BAND + RETUNE SWITCH FIX +
  TAP-A-SPIKE SNAP + FINE-TUNE ROW. Theron's Dec 10, 2026 ~05:46 CST
  request: more audio on the other selections (NOAA, 98.1 FM, all of
  them), plus two bug reports folded in from his v1.4 phone test.
  (1) Demo audio for every band (7 new Freesound clips, 3,493,683 bytes
  total, verified valid MP3s with real audio — volumedetect mean
  -14.8 to -27.7 dB): NOAA — noaa_wx_1 ("noaa_oceanweather" by
  relwin, 50 s, CC0) + noaa_wx_2 ("RWT-2015-08-12" by MasterJake2000,
  trimmed to first 75 s, CC0); Ham — ham_1 (KB3JUV Egg Harbor repeater
  QSO, 21 s, CC-BY 4.0) + ham_2 (KB3JUV Wilmington repeater QSO, 46 s,
  CC-BY 4.0); Shortwave — sw_1 ("OK2BVG QSO" by ok1has, trimmed to
  first 75 s, CC0); FM — fm_1 ("Tropical Cruise" by code_box, 35 s,
  CC0) + fm_2 ("Funk Rock, 135 BPM" by carloseton, trimmed to first
  75 s, CC0). Licenses verified from the Freesound pages. FM clips are
  CC0 demo music, labelled in-app as demo audio, NOT a real station's
  broadcast — commercial radio music cannot be bundled (copyright).
  NOT used: KGJones "ShortWAve.MP3" (CC-BY-NC — non-commercial is not
  an acceptable license here); audiomirage's NOAA clips (author
  forbids redistribution as stock material); no LiveATC streams
  anywhere. Mapping is band-first in DemoAtcClips.categoryForFrequencyHz
  (NOAA 162.4–162.55 / FM 88–108 / ham 144–148 + 420–450 / shortwave
  3–30 MHz ranges; airband keeps the exact-match facility kind;
  ADS-B 1090 / UAT 978 = NONE, deliberately silent, data only;
  anything else falls back to General rather than guessing). Same
  gating (audio-on + above squelch), same round-robin, same fallback
  chain — except the fallback is now band-aware: airband sets fall
  back to the TTS voice, other bands to the test tone (ATC
  phraseology would be wrong on NOAA/FM/ham).
  (2) Retune switch fix (Theron: "did NOT notice the chatter switching
  when he retuned"). Root causes found: (a) the category was only
  re-read at clip boundaries and the clips are 63–75 s long, so a
  retune mid-clip changed nothing audible until the current clip
  ended; (b) the exact-frequency match on bundled airport/ARTCC
  frequencies meant most tuned frequencies fell back to the same
  General set, so even at a boundary nothing audibly changed.
  Fixes: DemoAtcClipPlayer.retune() stops the current clip at once
  and starts a clip from the new category after a ~400 ms gap;
  MainActivity calls it from setTunedFrequency only when the audio
  category actually changes (dragging inside one band does not restart
  the audio); matching is now band-first (label/band ranges) with the
  exact facility match kept only inside the airband; a "Now playing"
  line under the frequency readout shows band + clip name
  ("Now playing: NOAA weather — NOAA weather report") so the switch
  is visible as well as audible, and it also shows the TTS/tone
  fallback states. The TTS voice was NOT the thing playing in his
  test — the clips were playing, but the same General set both before
  and after the retune, inside one long clip.
  (3) Tap-a-spike (Theron reinstated it, then: tap a spike should tune
  to that spike, or long-press, "whatever you think is right"). What
  was already working: a tap DID tune on touch-down (v1.3) and a
  long-press DID quick-tune & zoom. Why he would not notice it: (a)
  the tap tuned to the raw tapped pixel frequency, not the peak, so a
  finger a few pixels off a narrow spike landed off-peak; (b) in DEMO
  mode the simulated signals were fixed OFFSETS from the tuned centre,
  so tapping a spike moved the whole scene with the tune and the spike
  vanished from under the marker — it looked like nothing happened.
  Fixes: SignalIdentifier.snapToPeak (pure, tested) — a tap within
  ~14 px of an identified peak snaps to the peak's exact frequency in
  both views (long-press uses the same snap); tapping empty space
  keeps the exact tapped frequency. DemoIqSource now anchors its
  three simulated stations to a 250 kHz grid
  (DemoIqSource.anchorHzFor, pure, tested), so stations stay at
  absolute frequencies while retuning inside one block — a tapped
  spike stays under the marker. Live mode was never affected (real
  signals are absolute). The tuned marker, frequency readout and
  signal-ID label all move to the tapped spike immediately; the "Now
  playing" line also updates on the retune.
  (4) Fine-tune controls (Theron: "could NOT find the fine-tune
  controls"). Root cause: the "Fine tune" step buttons (±1k/±5k/±25k)
  and fine slider existed since v1.0 but sat BELOW the waterfall
  (230 dp) + zoom row + span button inside the scrolling radio
  screen — below the fold on the Fold 5 cover screen, so he never
  saw them. Fix: a dedicated fine-tune row right under the frequency
  readout — large − / + buttons (56 dp) stepping by the selected size
  and a middle step button cycling 1 kHz -> 5 kHz -> 25 kHz (same
  step values as before; new pure FineTune.kt, tested, clamps to the
  500 kHz–1.766 GHz radio range). The old step row and slider further
  down are kept as-is; drag-to-tune is unchanged.
  (5) CC-BY authors credited in-app (extended credits line: KB3JUV)
  and here. JVM suite: 165 + 52 new v1.5 checks (band mapping, clip
  lists, TTS-fallback gating, tap snap, demo anchor, fine-tune steps).
  Built Dec 10, 2026 ~05:57 CST: SIGNATURE OK, same cert SHA-256
  5ed343f441e1bb2bf43b6d1fce66ace75f7580a9af73240e0a669a46c55eb4d8
  (keystore never regenerated), package com.therondunn007.sdr, versionCode 6,
  versionName 1.5, sdkVersion 26, targetSdk 34, APK 6,371,166 bytes, SHA-256 00b08d31d944021c30f006e886328834413a66572c4b9dcf69505a03c38c34f7.
  JVM suite re-run after the changes: 217/217 PASS (was 165; +52 v1.5
  checks). Downloadable copies updated:
  `~/workspace/your_files/sdr-radio/sdr-radio.apk` and
  `~/workspace/goals/sdr-receive-app/files/sdr-radio/sdr-radio.apk`
  (hashes match the build).
- RELEASE STILL NEEDED (browser work, parent agent): publish release v1.5
  on github.com/therondunn007/sdr-radio with the v1.5 APK, then run
  `make_qr.py 1.5` and decode-verify the QR + share card against the
  release URL. `gh` CLI exists but is NOT authenticated — do not attempt
  a CLI release without auth.
- UNTESTED ON REAL HARDWARE (no dongle/phone/emulator here): driver register
  sequences, GPIO/band routing, PLL lock, PPM sign, DF20/DF21 reception,
  preamble thresholds on a live 1090 MHz signal, demo-mode rendering on the
  Fold 5. Theron's phone + dongle is the only real test: demo mode first,
  then live.

- v1.6 (code 7): DEMO-AUDIO SINGLE-SOURCE FIX (AM->FM overlap bug).
  BUG REPORT (Theron, Dec 10, 2026 ~06:34 CST, testing v1.5 on his
  phone): switching frequencies from AM (airband) to FM left the flight
  traffic radio AND the FM audio playing at the same time.
  ROOT CAUSES (traced end to end, MainActivity.setTunedFrequency ->
  DemoAtcClipPlayer, DemoAtcVoice, demod AudioTrack):
  (1) CERTAIN: demo mode has THREE independent audio outputs — MediaPlayer
  clips, TTS voice, demodulated AudioTrack audio — with no arbitrator.
  The v1.4/v1.5 "clips first" design only ever gated toneEnabled (the
  1 kHz AM tone); it never gated the demodulated audio itself. In FM
  mode the demo IQ always demodulates to loud warbly noise (the strong
  off-centre demo FM carrier beating against the AM carrier through the
  quadrature discriminator), so FM mode sounded a second source
  underneath the FM music clip.
  (2) CERTAIN: setMode() changes mode without changing frequency, so the
  frequency-based audio category never changed and retune() was never
  called — tapping the FM mode button while tuned to an airband
  frequency left the ATC clips playing while the FM demod audio started.
  That matches Theron's report exactly.
  (3) Structural: DemoAtcVoice.stop() re-enabled the test tone as a side
  effect (any TTS stop could switch the tone on under the clips);
  DemoAtcClipPlayer.playNextClip overwrote `player` without releasing
  a previous player; retune()/stop() were synchronized but tick/
  playNextClip were not; the 15 s guard could leave multiple ticks
  pending; after markUnavailable() the player was dead, so a later band
  change could never restart the clips while the TTS/tone fallback kept
  sounding. Audio-off also did not stop a playing clip.
  FIX — single-audio-source invariant, one stop then one start:
  (1) New pure DemoAudioRouter.kt (no Android imports, JVM-tested):
  decide(demoActive, audioOn, category, clipsAvailable, ttsAvailable)
  returns exactly one source — CLIPS (proven or still proving),
  TTS (airband sets only, clips failed, TTS up), TONE (clips failed,
  TTS not a sensible fallback), SILENT (demo/audio off, ADS-B data
  only). transition(from, to, categoryChanged): a category change
  inside CLIPS is a RETUNE_CLIPS; any real source change is
  STOP_ALL_THEN_START.
  (2) MainActivity.applyDemoAudioDecision() is now the ONLY place that
  starts/stops a demo source, called from setTunedFrequency, setMode
  (both exits), setAudioOn, syncDemoVoice, and both availability
  callbacks. A source change stops ALL sources first (clips, TTS,
  tone off, demod muted), then starts exactly one. A within-clips
  category change retunes only (keeps the v1.5 ~400 ms gap — the old
  player is released synchronously first, so the gap cannot overlap).
  (3) Demo-mode demod mute: a @Volatile demoDemodMuted flag, read in
  processVoiceBlock alongside the existing muted check — the demod
  AudioTrack is silent whenever clips/TTS own the audio, audible only
  in the TONE fallback state. Live mode is never gated.
  (4) DemoAtcClipPlayer hardening: single postTick() helper (removes
  any pending tick before posting, so at most one tick is ever queued);
  playNextClip/releasePlayer @Synchronized on the same monitor as the
  tick/retune/stop; release-before-create in playNextClip (never
  overwrite a live player); public isStarted for the router.
  (5) DemoAtcVoice.stop() no longer fires onAvailabilityChanged(false)
  and no longer touches the tone — the router owns the tone now.
  Genuine TTS failure still reports via markUnavailable().
  JVM suite: 217 + 33 new v1.6 router/transition checks (AM->FM and
  FM->AM stay in CLIPS; clips-available wins in every band; clips
  failed -> TTS on ATC sets, TONE elsewhere; rapid retunes stateless;
  every (from, to) transition is atomic stop-all-then-start).
  Built Dec 10, 2026 ~06:54 CST: SIGNATURE OK, same cert SHA-256
  5ed343f441e1bb2bf43b6d1fce66ace75f7580a9af73240e0a669a46c55eb4d8
  (keystore never regenerated), package com.therondunn007.sdr, versionCode 7,
  versionName 1.6, sdkVersion 26, targetSdk 34, APK 6,375,262 bytes, SHA-256 fe80609737288c173a01d358537a9aff3d365e651eb059a3eac143c436f4d230.
  JVM suite re-run after the changes: 250/250 PASS (was 217; +33 v1.6
  checks). Downloadable copies updated:
  `~/workspace/your_files/sdr-radio/sdr-radio.apk` and
  `~/workspace/goals/sdr-receive-app/files/sdr-radio/sdr-radio.apk`
  (hashes match the build).
- RELEASE STILL NEEDED (browser work, parent agent): publish release v1.6
  on github.com/therondunn007/sdr-radio with the v1.6 APK, then run
  `make_qr.py 1.6` and decode-verify the QR + share card against the
  release URL. `gh` CLI exists but is NOT authenticated — do not attempt
  a CLI release without auth.
- UNTESTED ON REAL HARDWARE (no dongle/phone/emulator here): the AM->FM
  overlap fix itself (Theron's phone is the test: AM airband -> FM 98.1
  must leave exactly one source sounding, and the FM warble must be
  silent under the FM music clip); driver register sequences, GPIO/band
  routing, PLL lock, PPM sign, DF20/DF21 reception, preamble thresholds
  on a live 1090 MHz signal, demo-mode rendering on the Fold 5. The clip
  player hardening is verified by code reading + router tests, not by a
  live MediaPlayer run. Theron's phone + dongle is the only real test:
  demo mode first, then live.
- FOLLOW-UP (not the reported bug, found while tracing): FmDemodulator
  has no DC blocker — a constant frequency offset becomes a DC offset
  in the demodulated output. Minor; revisit only if live FM audio
  sounds off.
- v1.7 (code 8): MODE-BUTTON OVERLAP FIX + PRESETS MENU + ZOOM ANCHORING
  + VERTICAL-SCROLL FIX + DEMO FM STATION RUNAWAY FIX.
  Theron's v1.6 test (Dec 10, 2026 ~07:23 CST): "It works for the
  presets but not the mode" — the v1.6 overlap fix worked via
  PRESETS but NOT via the MODE button; tapping mode still left two
  audio sources playing. Three more requests arrived the same
  morning and were folded into v1.7: a presets menu (add/delete,
  any band), zoom anchoring on the tuned frequency, and vertical
  scrolling never changing the frequency. A fifth bug arrived
  ~07:31 CST: the big yellow bar (demo FM station) could never be
  tuned to — every tap made it jump 250 kHz further left.
  ROOT CAUSES (all found by code tracing, not by guessing):
  (1) MODE BUTTON: the router's category was frequency-only, and
  setMode() never retuned, so tapping FM while tuned to 121.5 MHz
  left the frequency — and therefore the category — unchanged; the
  router saw NO_CHANGE and the ATC clips kept playing under the FM
  demodulator. Presets worked because applyPreset() retunes. The
  v1.6 "call the decider from setMode" change could not help: it
  re-decided with identical inputs. A second hole: the NO_CHANGE
  path never re-asserted demoDemodMuted, so a stale unmuted demod
  could sound under the clips.
  FIX — three parts, all in the same invariant (after any mode tap,
  exactly one source sounds, matching the new mode): (a) the mode
  button is now a band switch like a preset — setMode() retunes to
  the mode's home frequency (AM 121.5 MHz / FM 98.1 MHz) when the
  tuned frequency is outside the new mode's bands (AM: airband +
  shortwave; FM: broadcast + NOAA + 2m/70cm), through the normal
  setTunedFrequency path, so the router re-decides exactly like a
  preset does; (b) the category is now mode first, then frequency
  (DemoAtcClips.categoryForMode): FM mode on an airband frequency
  plays FM music, not ATC clips (the demodulator is FM); ADS-B mode
  is always silent; AM mode keeps the v1.5 frequency mapping, so
  the drag behaviour Theron confirmed working is unchanged. One
  shared audioCategory() feeds the router, the clip player and the
  "Now playing" line, so they can never disagree. (c) the
  demod-mute / tone state is re-asserted from the decided source
  on EVERY applyDemoAudioDecision() call, even NO_CHANGE, so no
  path can leave the demod unmuted under clips/TTS.
  (2) PRESETS MENU: a "Presets… — my saved presets" button under
  the preset chips opens a dialog listing the built-ins (same
  definition as the chips — one list, never out of sync) plus the
  user's own presets. Tapping any row tunes through applyPreset
  (frequency + mode together, so the audio fix applies). "Add
  current" saves the tuned frequency + mode, named in a small
  dialog defaulting to "118.100 AM" (editable). Any band works —
  airband, FM, NOAA, ham, shortwave, any tunable frequency. Each
  user preset has a × to delete it; built-ins cannot be deleted.
  Persisted in SharedPreferences (KEY_USER_PRESETS) as one
  "name|freqHz|modeName" line per preset, so they survive
  restarts. Pure model UserPresets.kt (encode/decode/add/delete/
  default name); malformed persisted lines are skipped, never
  crash the load. Small and simple: add, tap-to-tune, delete — no
  rename, reorder, import/export.
  (3) ZOOM ANCHORING: every zoom (pinch and +/- buttons, both
  views) now keeps the TUNED frequency at the same on-screen
  position (same fraction across the view) while the span changes.
  If the tuned frequency is off-screen when a zoom starts, the
  view re-centres on it first, then zooms around it. The pinch
  focal point no longer pins the zoom (v1.3 behaviour) — the tuned
  frequency is the anchor, so zooming can no longer drag the view
  away from the frequency being listened to. Tap elsewhere still
  retunes (focusOn); the three-tier follow rule is unchanged. All
  in the shared ViewSpan.kt (anchoredCenterHz), so spectrum and
  waterfall stay in sync. Found while testing: the anchored centre
  must be computed BEFORE the zoom factor changes (the fraction is
  measured on the OLD span) — the first build failed 3 checks on
  exactly that and was fixed.
  (4) VERTICAL SCROLL: two leaks stacked — the views tuned on
  ACTION_DOWN (so even the finger landing retuned) and every
  ACTION_MOVE tuned on the x position regardless of direction (so
  a mostly-vertical drag jittered the frequency). Fix: the tap
  tune is deferred to a clean ACTION_UP; a drag only tunes once
  GestureClassify says it is clearly horizontal (horizontal
  movement past the touch slop AND dominating vertical movement);
  a mostly-vertical gesture is handed to the parent ScrollView and
  never touches the frequency (ties go to scroll). The DOWN no
  longer disallows parent interception; a pinch claims the gesture
  in onScaleBegin instead. Tap-to-tune, long-press quick tune &
  zoom (now tunes in the long-press runnable, since the DOWN no
  longer does), double-tap reset, chevron re-centre and horizontal
  drag tuning are all unchanged. Applied identically to spectrum
  and waterfall.
  (5) DEMO FM STATION RUNAWAY: the v1.5 250 kHz grid fixed the
  spike-moving problem inside one block but not across a block
  boundary — the FM station sits at anchor -200 kHz, and tapping
  it sets the centre to anchor -200 kHz, which is in the block
  below, so the anchor dropped 250 kHz and the station jumped
  250 kHz further left on every tap. Fix: the anchor is now
  FROZEN for the session (DemoIqSource.anchorFor) and only
  re-anchors when the centre goes more than half a span away from
  it (a genuinely new part of the band). Tapping any station moves
  the centre by at most ~200 kHz — far inside half a span — so
  the station never moves under the tap; repeated taps converge.
  The AM carrier and tone keep working as before. Live mode is
  unaffected (real signals are already absolute).
  JVM suite: 250 + 84 new v1.7 checks (mode-first category +
  home frequencies + band membership + mode-switch transitions
  + rapid toggles + preset switches; user-preset encode/decode/
  add/delete/default names; zoom anchoring at Narrow + Wide,
  off-screen re-centre, pinch, tap-still-moves; gesture
  classification; anchor freeze/re-anchor at both spans).
  JVM suite re-run after the changes: 334/334 PASS (was 250; +84
  v1.7 checks). §11 pinch/zoomOut tests updated to the new
  anchored semantics (the v1.3 focal-pinning test was replaced,
  not left failing).
  Built Dec 10, 2026 ~07:49 CST: SIGNATURE OK, same cert SHA-256
  5ed343f441e1bb2bf43b6d1fce66ace75f7580a9af73240e0a669a46c55eb4d8
  (keystore never regenerated), package com.therondunn007.sdr, versionCode 8,
  versionName 1.7, sdkVersion 26, targetSdk 34, APK 6,383,454 bytes, SHA-256 904b083719740060d571c17a580bc19a95327b3b4e88387c1fcd9d3a7899d574.
  Downloadable copies updated:
  `~/workspace/your_files/sdr-radio/sdr-radio.apk` and
  `~/workspace/goals/sdr-receive-app/files/sdr-radio/sdr-radio.apk`
  (hashes match the build).
- RELEASE STILL NEEDED (browser work, parent agent): publish release v1.7
  on github.com/therondunn007/sdr-radio with the v1.7 APK, then run
  `make_qr.py 1.7` and decode-verify the QR + share card against the
  release URL. `gh` CLI exists but is NOT authenticated — do not attempt
  a CLI release without auth.
- UNTESTED ON REAL HARDWARE (no dongle/phone/emulator here): the v1.7
  items themselves (Theron's phone is the test: mode-button AM<->FM
  leaves exactly one source sounding and matching the new mode;
  presets menu add/tap/delete + persistence across restarts; zoom
  keeps the tuned frequency put on both views; a vertical scroll
  never changes the frequency; tapping the big yellow FM bar lands
  on it and it stays there); driver register sequences, GPIO/band
  routing, PLL lock, PPM sign, DF20/DF21 reception, preamble
  thresholds on a live 1090 MHz signal, demo-mode rendering on the
  Fold 5. The touch/gesture and zoom changes are verified by JVM
  tests + code inspection, not by a live touch run. Theron's phone
  + dongle is the only real test: demo mode first, then live.
- KNOWN QUIRK (pre-existing, out of v1.7 scope): returning from the
  radar screen forces the mode to AM (showScreen) without retuning,
  so coming back from ADS-B while parked on an FM-band frequency
  leaves FM audio playing in AM mode — the v1.5 drag behaviour, not
  an overlap (exactly one source still sounds). Revisit only if he
  reports it as wrong.
