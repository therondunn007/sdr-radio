package com.therondunn007.sdr

import java.util.Random

/**
 * Pure-Kotlin ATC phrase book for the demo voice (v1.2). No Android
 * imports, so the JVM suite can test it. Builds realistic
 * controller/aircraft transmissions from the simulated aircrafts'
 * callsigns (e.g. "DAL1234" -> spoken "Delta 1 2 3 4").
 */
object AtcPhraseBook {

    private val DIGIT_WORDS = listOf(
        "zero", "one", "two", "three", "four",
        "five", "six", "seven", "eight", "nine"
    )

    private val AIRLINES = mapOf(
        "DAL" to "Delta",
        "AAL" to "American",
        "UAL" to "United",
        "SWA" to "Southwest",
        "JBU" to "JetBlue",
        "FFT" to "Frontier",
        "ASA" to "Alaska",
        "BAW" to "Speedbird",
        "DLH" to "Lufthansa",
        "FDX" to "FedEx",
        "UPS" to "U P S"
    )

    private val FACILITIES = listOf(
        "Atlanta Center",
        "Jacksonville Center",
        "Panama City Tower",
        "Eglin Approach",
        "Tyndall Approach"
    )

    private val FREQUENCIES = listOf(
        "one two four point seven",
        "one two one point one",
        "one three three point four",
        "one one niner point one"
    )

    private val RUNWAYS = listOf(
        "two seven left",
        "two seven right",
        "one four",
        "three two"
    )

    private val FLIGHT_LEVELS = listOf(280, 300, 320, 350, 370, 380, 410)
    private val ALTITUDES_FT = listOf(3000, 5000, 8000, 10000, 12000)

    /** One digit at a time: 350 -> "three five zero". */
    fun spellDigits(n: Int): String =
        n.toString().map { DIGIT_WORDS[it - '0'] }.joinToString(" ")

    /** 3000 -> "three thousand"; 10000 -> "one zero thousand". */
    fun spellAltitudeFt(altFt: Int): String {
        if (altFt < 1000) return spellDigits(altFt)
        val thousands = altFt / 1000
        val rest = altFt % 1000
        val head = if (thousands >= 10) spellDigits(thousands) else DIGIT_WORDS[thousands]
        return if (rest == 0) "$head thousand" else "$head thousand ${spellDigits(rest)}"
    }

    /**
     * "DAL1234" -> "Delta 1 2 3 4"; "AAL567" -> "American 5 6 7".
     * An unknown airline code is spelled out letter by letter
     * ("N12345" -> "N 1 2 3 4"). Never returns blank for a non-blank input.
     */
    fun expandCallsign(callsign: String): String {
        val cs = callsign.trim().uppercase()
        if (cs.isEmpty()) return ""
        val letters = cs.takeWhile { it.isLetter() }
        // Digits only up to the first non-digit, so a tail letter in a
        // GA callsign such as "N45B" can never index the digit table.
        val digits = cs.drop(letters.length).takeWhile { it.isDigit() }
        val airline = AIRLINES[letters]
            ?: letters.map { it.toString() }.joinToString(" ")
        val spokenDigits = digits.map { it.toString() }.joinToString(" ")
        return listOf(airline, spokenDigits)
            .filter { it.isNotEmpty() }
            .joinToString(" ")
    }

    /**
     * One scripted transmission. Picks a callsign from the list when one
     * is available (otherwise a generic GA callsign), then a controller
     * instruction or an aircraft readback. The caller supplies the
     * Random so tests can seed it; production passes its own Random.
     */
    fun buildTransmission(callsigns: List<String>, rng: Random): String {
        val raw = if (callsigns.isNotEmpty()) {
            callsigns[rng.nextInt(callsigns.size)]
        } else {
            "N45B"
        }
        val cs = expandCallsign(raw).ifEmpty { "Cessna four five bravo" }
        val fac = FACILITIES[rng.nextInt(FACILITIES.size)]
        val fl = FLIGHT_LEVELS[rng.nextInt(FLIGHT_LEVELS.size)]
        val hdg = (rng.nextInt(36) + 1) * 10
        val alt = ALTITUDES_FT[rng.nextInt(ALTITUDES_FT.size)]
        val rwy = RUNWAYS[rng.nextInt(RUNWAYS.size)]
        val freq = FREQUENCIES[rng.nextInt(FREQUENCIES.size)]
        val squawk = listOf("1201", "3452", "4217", "5106", "6324")[rng.nextInt(5)]
        return when (rng.nextInt(10)) {
            0 -> "$cs, $fac, climb and maintain flight level ${spellDigits(fl)}."
            1 -> "$cs, turn left heading ${spellDigits(hdg)}, descend and maintain ${spellAltitudeFt(alt)}."
            2 -> "$cs, contact $fac on $freq."
            3 -> "$cs, cleared for takeoff, runway $rwy."
            4 -> "$cs, traffic is a Boeing seven three seven, ten o'clock, five miles, same altitude."
            5 -> "Climbing to flight level ${spellDigits(fl)}, $cs."
            6 -> "$cs, radar contact, squawk ${spellDigits(squawk.toInt())}."
            7 -> "$cs, hold short of runway $rwy."
            8 -> "$cs, descend and maintain ${spellAltitudeFt(alt)}, reduce speed to two five zero knots."
            else -> "$cs, $fac, cleared direct Panama City, maintain flight level ${spellDigits(fl)}."
        }
    }
}
