package com.therondunn007.sdr

/**
 * Real demo-mode audio clips (v1.4 ATC, v1.5 all bands). Pure Kotlin —
 * no Android imports, so the JVM suite can test the mapping.
 *
 * The clips are real recordings from Freesound, bundled as res/raw
 * MP3s (file names without extension). Each clip is tagged by band /
 * facility type and the player picks the set matching the tuned
 * frequency, via [categoryForFrequencyHz]:
 *   - Airband 118–137 MHz -> Tower / Approach / Center / General, from
 *     the bundled ATC table ([AtcLookup.kindForFrequencyHz], exact match
 *     only; anything unbundled or ambiguous is General, never guessed).
 *   - NOAA weather 162.4–162.55 MHz -> NOAA clips.
 *   - FM broadcast 88–108 MHz -> demo music clips (CC0 songs, labelled
 *     in-app as demo audio, NOT a real station's broadcast).
 *   - Ham 2 m (144–148 MHz) and 70 cm (420–450 MHz) -> repeater QSOs.
 *   - Shortwave 3–30 MHz -> HF QSO clip.
 *   - ADS-B 1090 / UAT 978 MHz -> NONE: data only, deliberately silent.
 *   - Anything else -> General (airband chatter), the v1.4 fallback.
 * Within a category the player round-robins the clips instead of
 * repeating one. When no clip matches, or clips fail to play, the
 * caller falls back to the TTS voice (airband sets only) or the test
 * tone (other bands).
 *
 * LiveATC is deliberately NOT in this file as a stream source: their
 * terms forbid playing their streams inside a third-party product, so
 * the app only LINKS to their site ([liveAtcUrlForFrequencyHz]) and
 * never embeds or plays a LiveATC stream URL.
 *
 * Clip sources (full credits in HISTORY.md and in the app's credits
 * line): ATC — "Airband chatter" by deleted_user_2906614 (CC0); James
 * UK tower clips atc3/atc6/atc7/atc9 (CC0); "KBOS - Boston Approach
 * Final" by digifishmusic (CC-BY 4.0); "Brisbane International Airport
 * ATC chatter" by -CASK- (CC-BY 4.0); "atc.mp3" (Vancouver) by 833-45
 * (CC-BY 3.0). NOAA — "noaa_oceanweather" by relwin (CC0); "RWT-
 * 2015-08-12" by MasterJake2000 (CC0). Ham — KB3JUV repeater QSOs
 * (CC-BY 4.0). Shortwave — "OK2BVG QSO" by ok1has (CC0). FM — "Tropical
 * Cruise" by code_box (CC0); "Funk Rock, 135 BPM" by carloseton (CC0).
 * Long clips are trimmed to their first 75 s to keep the APK small.
 */
object DemoAtcClips {

    enum class Category { TOWER, APPROACH, CENTER, GENERAL, NOAA, FM, HAM, SHORTWAVE, NONE }

    /** Raw resource file names (without extension) per category. */
    fun clipFileNames(category: Category): List<String> = when (category) {
        Category.TOWER -> listOf(
            "atc_tower_1", "atc_tower_2", "atc_tower_3", "atc_tower_4",
            "atc_airband"
        )
        Category.APPROACH -> listOf("atc_approach_1", "atc_approach_2")
        Category.CENTER -> listOf("atc_airband", "atc_general_1")
        Category.GENERAL -> listOf("atc_airband", "atc_general_1")
        Category.NOAA -> listOf("noaa_wx_1", "noaa_wx_2")
        Category.FM -> listOf("fm_1", "fm_2")
        Category.HAM -> listOf("ham_1", "ham_2")
        Category.SHORTWAVE -> listOf("sw_1")
        Category.NONE -> emptyList()
    }

    /**
     * AtcLookup kind string ("Tower"/"Approach"/"Departure"/"Center")
     * -> clip category. Anything else (including null) is general
     * chatter — the app never guesses a facility it does not know.
     */
    fun categoryForKind(kind: String?): Category = when (kind) {
        "Tower" -> Category.TOWER
        "Approach", "Departure" -> Category.APPROACH
        "Center" -> Category.CENTER
        else -> Category.GENERAL
    }

    /**
     * Tuned frequency -> clip category. Band first (the signal-ID
     * allocation table: NOAA / FM / ham / shortwave are ranges, so any
     * frequency in the band matches — no exact-frequency lookup
     * needed); inside the airband the facility kind comes from the
     * bundled ATC table, exact match only. ADS-B/UAT are data-only
     * (NONE, silent). Anything outside every known band falls back to
     * General rather than guessing.
     */
    fun categoryForFrequencyHz(freqHz: Long): Category = when {
        freqHz in 162_400_000L..162_550_000L -> Category.NOAA
        freqHz in 88_000_000L..108_000_000L -> Category.FM
        freqHz in 144_000_000L..148_000_000L -> Category.HAM
        freqHz in 420_000_000L..450_000_000L -> Category.HAM
        freqHz in 3_000_000L..30_000_000L -> Category.SHORTWAVE
        freqHz in 977_500_000L..978_500_000L -> Category.NONE
        freqHz in 1_089_500_000L..1_090_500_000L -> Category.NONE
        freqHz in 118_000_000L..137_000_000L ->
            categoryForKind(AtcLookup.kindForFrequencyHz(freqHz))
        else -> Category.GENERAL
    }

    /** True for the airband sets, where the TTS ATC voice is a sensible
     *  fallback when the clips fail. Other bands fall back to the test
     *  tone instead — ATC phraseology would be wrong on NOAA/FM/ham. */
    fun isAtcSet(category: Category): Boolean = when (category) {
        Category.TOWER, Category.APPROACH, Category.CENTER, Category.GENERAL -> true
        else -> false
    }

    // ---------- v1.7: mode-first category + mode bands ----------
    //
    // The v1.6 overlap survived the MODE button because the category
    // was frequency-only: tapping FM while tuned to 121.5 MHz left the
    // frequency (and therefore the category) unchanged, so the router
    // saw NO_CHANGE and the ATC clips kept playing under the FM
    // demodulator. The category is now mode first, then frequency:
    // the demodulator defines what you are listening to, the
    // frequency refines it within the mode.
    //
    //   - ADS-B mode is always silent (data only), whatever the
    //     frequency.
    //   - FM mode on an airband frequency (reached by dragging, or
    //     before a mode-button retune) plays FM music, not ATC
    //     clips: the demodulator is FM, and ATC chatter belongs to
    //     the AM demodulator. Every other FM-mode frequency keeps
    //     its band mapping (NOAA / ham / FM / shortwave).
    //   - AM mode keeps the plain frequency mapping (airband kind,
    //     shortwave, FM/NOAA/ham by band) — the v1.5 drag behaviour
    //     Theron confirmed working is unchanged there.
    /**
     * Clip category for a (mode, frequency) pair. [modeName] is
     * "AM" / "FM" / "ADSB" (RadioMode.name). */
    fun categoryForMode(modeName: String, freqHz: Long): Category = when (modeName) {
        "ADSB" -> Category.NONE
        "FM" -> if (freqHz in 118_000_000L..137_000_000L) Category.FM
            else categoryForFrequencyHz(freqHz)
        else -> categoryForFrequencyHz(freqHz)
    }

    /**
     * Home frequency for a mode — where the mode button tunes when
     * the current frequency is outside the mode's bands (a band
     * switch, like a preset): AM parks on 121.5 MHz, FM on 98.1 MHz.
     */
    fun homeFrequencyHz(modeName: String): Long = when (modeName) {
        "FM" -> 98_100_000L
        else -> 121_500_000L
    }

    /**
     * True when [freqHz] is in a band the mode's demodulator covers.
     * AM covers airband (118–137 MHz) and shortwave (3–30 MHz, AM
     * demod); FM covers broadcast (88–108 MHz), NOAA (162.4–162.55
     * MHz) and 2 m / 70 cm ham (FM demod). ADS-B has no voice band.
     */
    fun isFrequencyInModeBands(modeName: String, freqHz: Long): Boolean = when (modeName) {
        "AM" -> freqHz in 118_000_000L..137_000_000L ||
            freqHz in 3_000_000L..30_000_000L
        "FM" -> freqHz in 88_000_000L..108_000_000L ||
            freqHz in 162_400_000L..162_550_000L ||
            freqHz in 144_000_000L..148_000_000L ||
            freqHz in 420_000_000L..450_000_000L
        else -> false
    }

    /** Short label for a category, shown in the "Now playing" line. */
    fun labelForCategory(category: Category): String = when (category) {
        Category.TOWER -> "Tower"
        Category.APPROACH -> "Approach"
        Category.CENTER -> "Center"
        Category.GENERAL -> "Airband"
        Category.NOAA -> "NOAA weather"
        Category.FM -> "FM (demo music)"
        Category.HAM -> "Ham"
        Category.SHORTWAVE -> "Shortwave"
        Category.NONE -> "ADS-B (data only)"
    }

    /** Friendly display name for a bundled clip file (no extension). */
    fun displayNameForClip(name: String): String = when (name) {
        "atc_tower_1", "atc_tower_2", "atc_tower_3", "atc_tower_4" ->
            "Tower chatter (James UK)"
        "atc_airband" -> "Airband chatter"
        "atc_approach_1" -> "Boston Approach"
        "atc_approach_2" -> "Brisbane Approach"
        "atc_general_1" -> "Vancouver ATC"
        "noaa_wx_1" -> "NOAA weather report"
        "noaa_wx_2" -> "NOAA weekly test"
        "ham_1" -> "Ham repeater — Egg Harbor"
        "ham_2" -> "Ham repeater — Wilmington"
        "sw_1" -> "Shortwave QSO"
        "fm_1" -> "Tropical Cruise (demo music)"
        "fm_2" -> "Funk Rock (demo music)"
        else -> name
    }

    /**
     * LiveATC airport page for a tuned frequency, or null when the
     * frequency is not a single bundled airport's facility frequency.
     * US airports only (the bundled table is US): ICAO = "K" + code.
     */
    fun liveAtcIcaoForFrequencyHz(freqHz: Long): String? =
        AtcLookup.airportCodeForFrequencyHz(freqHz)?.let { "K$it" }

    /** LiveATC feed index — the fallback when no airport matches. */
    const val LIVEATC_INDEX_URL = "https://www.liveatc.net/feedindex.php"

    /**
     * The LiveATC page to open in the browser for a tuned frequency:
     * that airport's feed page when known, else the feed index. This
     * is a plain web link, never a stream URL.
     */
    fun liveAtcUrlForFrequencyHz(freqHz: Long): String {
        val icao = liveAtcIcaoForFrequencyHz(freqHz)
        return if (icao != null) "https://www.liveatc.net/search/?icao=$icao"
        else LIVEATC_INDEX_URL
    }
}
