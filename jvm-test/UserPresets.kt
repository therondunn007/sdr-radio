package com.therondunn007.sdr

import java.util.Locale

/**
 * v1.7 — user-saved presets (pure Kotlin, no Android imports, so
 * the JVM suite can test the model + persistence encoding).
 *
 * A preset is a name + tuned frequency + mode ("AM" / "FM" /
 * "ADSB"). Any band works — the mode is stored with the frequency,
 * so tapping a saved preset tunes through the same applyPreset path
 * as a built-in chip (frequency + mode together, so the v1.7 audio
 * fix applies). Built-in presets are NOT stored here and cannot be
 * deleted; only the user's own additions live in this list.
 *
 * Persisted as one SharedPreferences string: one preset per line,
 * "name|freqHz|modeName". Names are sanitised (no '|' or newline)
 * so the encoding round-trips. Malformed lines are skipped on load,
 * never crash it. Adding a preset with the same frequency + mode as
 * one already saved just replaces its name (no duplicate rows).
 */
object UserPresets {

    data class UserPreset(val name: String, val freqHz: Long, val modeName: String)

    /** Strip the encoding separators out of a name. */
    fun sanitizeName(name: String): String =
        name.replace('|', '/').replace('\n', ' ').replace('\r', ' ').trim()

    /** Encode a preset list for one SharedPreferences string. */
    fun encode(presets: List<UserPreset>): String =
        presets.joinToString("\n") { p ->
            "${sanitizeName(p.name)}|${p.freqHz}|${p.modeName}"
        }

    /** Decode a persisted string; malformed lines are skipped. */
    fun decode(text: String?): List<UserPreset> {
        if (text.isNullOrBlank()) return emptyList()
        return text.lines().mapNotNull { line ->
            val parts = line.split('|')
            if (parts.size != 3) return@mapNotNull null
            val freq = parts[1].toLongOrNull() ?: return@mapNotNull null
            val mode = parts[2]
            if (mode != "AM" && mode != "FM" && mode != "ADSB") return@mapNotNull null
            val name = sanitizeName(parts[0])
            if (name.isEmpty()) return@mapNotNull null
            UserPreset(name, freq, mode)
        }
    }

    /** Add a preset; same frequency + mode replaces the old name. */
    fun add(presets: List<UserPreset>, preset: UserPreset): List<UserPreset> {
        val clean = preset.copy(name = sanitizeName(preset.name))
        if (clean.name.isEmpty()) return presets
        val idx = presets.indexOfFirst { it.freqHz == clean.freqHz && it.modeName == clean.modeName }
        return if (idx >= 0) presets.toMutableList().also { it[idx] = clean }
        else presets + clean
    }

    /** Delete the preset at [index]; out of range is a no-op. */
    fun delete(presets: List<UserPreset>, index: Int): List<UserPreset> {
        if (index !in presets.indices) return presets
        return presets.toMutableList().also { it.removeAt(index) }
    }

    /** Default name for the "Add current" dialog: "118.100 AM". */
    fun defaultName(freqHz: Long, modeName: String): String {
        val modeLabel = if (modeName == "ADSB") "ADS-B" else modeName
        return "${String.format(Locale.US, "%.3f", freqHz / 1_000_000.0)} $modeLabel"
    }

    /** Display label for a mode name: "ADSB" reads "ADS-B". */
    fun modeLabel(modeName: String): String =
        if (modeName == "ADSB") "ADS-B" else modeName
}
