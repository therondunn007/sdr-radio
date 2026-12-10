package com.therondunn007.sdr

/**
 * Real ATC chatter clips for demo mode (v1.4). Pure Kotlin — no Android
 * imports, so the JVM suite can test the mapping.
 *
 * The clips are real air-traffic recordings from Freesound, bundled as
 * res/raw MP3s (file names without extension). Each clip is tagged by
 * facility type and the player picks the set matching the tuned
 * frequency's label, via [AtcLookup.kindForFrequencyHz]:
 *   - Tower label     -> short tower exchanges (James UK, CC0) + airband
 *   - Approach label  -> KBOS Boston Approach + Brisbane Approach (CC-BY)
 *   - Center label    -> airband chatter + Vancouver (general en-route feel)
 *   - anything else / unknown -> the general set, rotated
 * Within a category the player round-robins the clips instead of
 * repeating one. When no clip matches, or clips fail to play, the
 * caller falls back to the TTS voice (DemoAtcVoice), then the test tone.
 *
 * LiveATC is deliberately NOT in this file as a stream source: their
 * terms forbid playing their streams inside a third-party product, so
 * the app only LINKS to their site ([liveAtcUrlForFrequencyHz]) and
 * never embeds or plays a LiveATC stream URL.
 *
 * Clip sources (full credits in HISTORY.md and in the app's credits
 * line): "Airband chatter" by deleted_user_2906614 (CC0); James UK
 * tower clips atc3/atc6/atc7/atc9 (CC0); "KBOS - Boston Approach Final"
 * by digifishmusic (CC-BY 4.0); "Brisbane International Airport ATC
 * chatter" by -CASK- (CC-BY 4.0); "atc.mp3" (Vancouver) by 833-45
 * (CC-BY 3.0). The KBOS/Brisbane clips are trimmed to their first
 * 75 s and the Vancouver clip to its first 60 s to keep the APK small.
 */
object DemoAtcClips {

    enum class Category { TOWER, APPROACH, CENTER, GENERAL }

    /** Raw resource file names (without extension) per category. */
    fun clipFileNames(category: Category): List<String> = when (category) {
        Category.TOWER -> listOf(
            "atc_tower_1", "atc_tower_2", "atc_tower_3", "atc_tower_4",
            "atc_airband"
        )
        Category.APPROACH -> listOf("atc_approach_1", "atc_approach_2")
        Category.CENTER -> listOf("atc_airband", "atc_general_1")
        Category.GENERAL -> listOf("atc_airband", "atc_general_1")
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

    /** Tuned frequency -> clip category, via the bundled ATC table. */
    fun categoryForFrequencyHz(freqHz: Long): Category =
        categoryForKind(AtcLookup.kindForFrequencyHz(freqHz))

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
