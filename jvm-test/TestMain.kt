package com.therondunn007.sdr

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * JVM self-test for the ADS-B module (NOT part of the app — lives in /tmp).
 * Run: kotlinc -include-runtime -d test.jar <app sources> TestMain.kt
 *      java -jar test.jar
 * Exits non-zero on any failure. Prints PASS/FAIL per check.
 *
 * NOTE: /tmp is wiped occasionally in this environment; a durable copy
 * of this file is kept at ~/workspace/sdr-radio/jvm-test/TestMain.kt.
 */
private var failures = 0

private fun check(name: String, cond: Boolean, detail: String = "") {
    if (cond) {
        println("PASS: $name${if (detail.isNotEmpty()) " — $detail" else ""}")
    } else {
        failures++
        println("FAIL: $name${if (detail.isNotEmpty()) " — $detail" else ""}")
    }
}

private fun checkNear(name: String, actual: Double, expected: Double, tol: Double) {
    check(name, abs(actual - expected) <= tol, "actual=$actual expected=$expected tol=$tol")
}

private fun hexBytes(hex: String): ByteArray {
    val clean = hex.replace(" ", "")
    val out = ByteArray(clean.length / 2)
    for (i in out.indices) {
        out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
    return out
}

// ---- Gillham encoder (inverse of AdsbDecoder.modeAToModeC + Gray encode) ----
// Used ONLY by this test to build known-good Gillham fields.
private fun grayEncode(v: Int): Int = v xor (v ushr 1)

private fun gillhamAc12(altFt: Int): Int {
    require(altFt % 100 == 0 && altFt >= -1000)
    val n = altFt / 100 // ModeAToModeC returns n; alt = 100 * n
    val total = n + 13
    var five = total / 5
    var rem = total % 5
    if (rem == 0) {
        five -= 1
        rem = 5
    }
    val oneRaw = if (five % 2 == 1) 6 - rem else rem
    // dump1090's ModeAToModeC swaps raw 5 <-> 7 and then rejects 7, so
    // the only raw 100-ft counts that decode are 1,2,3,4,7 (raw 5 is
    // invalid). A wanted count of 5 must therefore be encoded as 7.
    // (Cross-check: patent Gillham table, -800 ft is C1=1,C2=0,C4=0,
    // i.e. raw count 7 remapped to 5.)
    val oneToEncode = if (oneRaw == 5) 7 else oneRaw
    val g8 = grayEncode(five) // bits MSB->LSB: D2 D4 A1 A2 A4 B1 B2 B4
    val g3 = grayEncode(oneToEncode) // bits MSB->LSB: C1 C2 C4
    // 13-bit field, MSB->LSB: C1 A1 C2 A2 C4 A4 M(0) B1 Q(0) B2 D2 B4 D4
    var n13 = 0
    n13 = n13 or (((g3 ushr 2) and 1) shl 12) // C1
    n13 = n13 or (((g8 ushr 5) and 1) shl 11) // A1
    n13 = n13 or (((g3 ushr 1) and 1) shl 10) // C2
    n13 = n13 or (((g8 ushr 4) and 1) shl 9) // A2
    n13 = n13 or ((g3 and 1) shl 8) // C4
    n13 = n13 or (((g8 ushr 3) and 1) shl 7) // A4
    n13 = n13 or (((g8 ushr 2) and 1) shl 5) // B1
    n13 = n13 or (((g8 ushr 1) and 1) shl 3) // B2
    n13 = n13 or (((g8 ushr 7) and 1) shl 2) // D2
    n13 = n13 or ((g8 and 1) shl 1) // B4
    n13 = n13 or (((g8 ushr 6) and 1) shl 0) // D4
    // Remove the M bit (bit 6) to get the 12-bit AC12 field.
    return ((n13 ushr 1) and 0xFC0) or (n13 and 0x3F)
}

// ---- ID13 encoder (inverse of decodeId13Field) for DF5/DF21 test frames ----
private fun encodeId13(squawk: String): Int {
    require(squawk.length == 4)
    val a = squawk[0] - '0'
    val b = squawk[1] - '0'
    val c = squawk[2] - '0'
    val d = squawk[3] - '0'
    var id13 = 0
    id13 = id13 or ((c and 1) shl 12) // C1
    id13 = id13 or ((a and 1) shl 11) // A1
    id13 = id13 or (((c ushr 1) and 1) shl 10) // C2
    id13 = id13 or (((a ushr 1) and 1) shl 9) // A2
    id13 = id13 or (((c ushr 2) and 1) shl 8) // C4
    id13 = id13 or (((a ushr 2) and 1) shl 7) // A4
    id13 = id13 or ((b and 1) shl 5) // B1
    id13 = id13 or ((d and 1) shl 4) // D1
    id13 = id13 or (((b ushr 1) and 1) shl 3) // B2
    id13 = id13 or (((d ushr 1) and 1) shl 2) // D2
    id13 = id13 or (((b ushr 2) and 1) shl 1) // B4
    id13 = id13 or (((d ushr 2) and 1) shl 0) // D4
    return id13
}

private fun buildDf21(icao: Int, squawk: String): ByteArray {
    val id13 = encodeId13(squawk)
    val out = ByteArray(7)
    out[0] = ((21 shl 3) or 0).toByte() // DF21, FS 0
    out[1] = 0 // DR 0, UM 0
    out[2] = ((id13 ushr 8) and 0x1F).toByte()
    out[3] = (id13 and 0xFF).toByte()
    val ap = AdsbDecoder.crc24(out, 4) xor icao
    out[4] = (ap ushr 16).toByte()
    out[5] = (ap ushr 8).toByte()
    out[6] = ap.toByte()
    return out
}

// ---- 112-bit DF20/DF21 builders (real 14-byte Comm-B replies) ----
private fun buildDf21Long(icao: Int, squawk: String): ByteArray {
    val id13 = encodeId13(squawk)
    val out = ByteArray(14)
    out[0] = ((21 shl 3) or 0).toByte() // DF21, FS 0
    out[1] = 0 // DR 0, UM 0
    out[2] = ((id13 ushr 8) and 0x1F).toByte()
    out[3] = (id13 and 0xFF).toByte()
    // MB (bytes 4-10) all zero.
    val ap = AdsbDecoder.crc24(out, 11) xor icao
    out[11] = (ap ushr 16).toByte()
    out[12] = (ap ushr 8).toByte()
    out[13] = ap.toByte()
    return out
}

private fun buildDf20Long(icao: Int, ac13: Int): ByteArray {
    val out = ByteArray(14)
    out[0] = ((20 shl 3) or 0).toByte() // DF20, FS 0
    out[1] = 0 // DR 0, UM 0
    out[2] = ((ac13 ushr 8) and 0x1F).toByte()
    out[3] = (ac13 and 0xFF).toByte()
    // MB (bytes 4-10) all zero.
    val ap = AdsbDecoder.crc24(out, 11) xor icao
    out[11] = (ap ushr 16).toByte()
    out[12] = (ap ushr 8).toByte()
    out[13] = ap.toByte()
    return out
}

private fun buildDf4(icao: Int, ac13: Int): ByteArray {
    val out = ByteArray(7)
    out[0] = ((4 shl 3) or 0).toByte() // DF4, FS 0
    out[1] = 0 // DR 0, UM 0
    out[2] = ((ac13 ushr 8) and 0x1F).toByte()
    out[3] = (ac13 and 0xFF).toByte()
    val ap = AdsbDecoder.crc24(out, 4) xor icao
    out[4] = (ap ushr 16).toByte()
    out[5] = (ap ushr 8).toByte()
    out[6] = ap.toByte()
    return out
}

// 12-bit Q-bit altitude field for a 25-ft-step altitude.
private fun qbitAc12(altFt: Int): Int {
    val n = (altFt + 1000) / 25
    return ((n ushr 4) shl 5) or 0x10 or (n and 0x0F)
}

// Insert the M bit (0) at bit 6 of a 12-bit altitude code -> 13-bit AC field.
private fun ac13FromAc12(ac12: Int): Int = ((ac12 and 0xFC0) shl 1) or (ac12 and 0x3F)

// ---- IQ synthesiser: turn a 112-bit frame into 2.4 Msps unsigned I/Q ----
private fun synthIq(frame: ByteArray): ByteArray {
    val nSamples = 288
    val iq = ByteArray(nSamples * 2)
    fun bitAt(j: Int): Int {
        val byte = frame[j / 8].toInt() and 0xFF
        return (byte ushr (7 - (j % 8))) and 1
    }
    fun inPulse(tUs: Double): Boolean {
        // Preamble pulses.
        if (tUs < 0.5 || (tUs >= 1.0 && tUs < 1.5) ||
            (tUs >= 3.5 && tUs < 4.0) || (tUs >= 4.5 && tUs < 5.0)
        ) return true
        // Data bits: bit j spans [8+j, 9+j); pulse in first half if 1.
        if (tUs >= 8.0) {
            val j = tUs.toInt() - 8
            if (j in 0 until 112) {
                val frac = tUs - (8.0 + j)
                return if (bitAt(j) == 1) frac < 0.5 else frac >= 0.5
            }
        }
        return false
    }
    for (k in 0 until nSamples) {
        val tUs = (k + 0.5) / 2.4
        val mag = if (inPulse(tUs)) 120 else 5
        iq[k * 2] = (127 + mag).toByte()
        iq[k * 2 + 1] = 127.toByte()
    }
    return iq
}

fun main() {
    // ---------- 1. CRC-24 + callsign ----------
    val klmHex = "8D4840D6202CC371C32CE0576098"
    val klm = hexBytes(klmHex)
    val crc = AdsbDecoder.crc24(klm, 11)
    check("CRC-24 of KLM frame == parity 0x576098", crc == 0x576098, "crc=0x${crc.toString(16)}")
    val decoder = AdsbDecoder()
    val klmFrame = decoder.parseFrame(klm)
    check("KLM frame parses", klmFrame != null)
    check("KLM ICAO 4840D6", klmFrame?.icao == "4840D6", "icao=${klmFrame?.icao}")
    check("KLM callsign KLM1023", klmFrame?.callsign == "KLM1023", "callsign=${klmFrame?.callsign}")
    val corrupt = klm.copyOf()
    corrupt[5] = (corrupt[5].toInt() xor 0x01).toByte() // flip one ME bit
    check("Corrupted frame rejected (CRC)", decoder.parseFrame(corrupt) == null)
    // Callsign with an invalid charset index (27) in the middle: must
    // become a space, never '#'. KLM frame ME[3] 0x71 -> 0x5B swaps
    // char 3 ('1', idx 49) for idx 27; CRC recomputed.
    val badCall = klm.copyOf()
    badCall[7] = 0x5B.toByte()
    val badCallCrc = AdsbDecoder.crc24(badCall, 11)
    badCall[11] = (badCallCrc ushr 16).toByte()
    badCall[12] = (badCallCrc ushr 8).toByte()
    badCall[13] = badCallCrc.toByte()
    val badCallFrame = decoder.parseFrame(badCall)
    check("Callsign invalid index -> space, no '#'", badCallFrame?.callsign == "KLM 023", "callsign=${badCallFrame?.callsign}")

    // ---------- 2. CPR global decode (published pair) ----------
    val evenHex = "8D40621D58C382D690C8AC2863A7"
    val oddHex = "8D40621D58C386435CC412692AD6"
    val even = hexBytes(evenHex)
    val odd = hexBytes(oddHex)
    val crcEven = AdsbDecoder.crc24(even, 11)
    val crcOdd = AdsbDecoder.crc24(odd, 11)
    val parEven = ((even[11].toInt() and 0xFF) shl 16) or ((even[12].toInt() and 0xFF) shl 8) or (even[13].toInt() and 0xFF)
    val parOdd = ((odd[11].toInt() and 0xFF) shl 16) or ((odd[12].toInt() and 0xFF) shl 8) or (odd[13].toInt() and 0xFF)
    check("CPR even frame CRC valid", crcEven == parEven, "crc=0x${crcEven.toString(16)} parity=0x${parEven.toString(16)}")
    check("CPR odd frame CRC valid", crcOdd == parOdd, "crc=0x${crcOdd.toString(16)} parity=0x${parOdd.toString(16)}")
    // Feed odd first, then even, so the even frame is newer (the published
    // position 52.2572/3.91937 is the even-newer result).
    val d2 = AdsbDecoder()
    val fOddFirst = d2.parseFrame(odd)
    check("Odd frame alone: no position yet", fOddFirst?.lat == null && fOddFirst?.altitudeFt == 38000, "alt=${fOddFirst?.altitudeFt}")
    Thread.sleep(5) // make the even frame unambiguously newer
    val fEvenSecond = d2.parseFrame(even)
    println("INFO: CPR decoded position = ${fEvenSecond?.lat}, ${fEvenSecond?.lon} (published: 52.2572, 3.91937)")
    checkNear("CPR latitude 52.2572", fEvenSecond?.lat ?: 0.0, 52.2572, 0.001)
    checkNear("CPR longitude 3.91937", fEvenSecond?.lon ?: 0.0, 3.91937, 0.0005)
    check("CPR altitude 38000 ft", fEvenSecond?.altitudeFt == 38000, "alt=${fEvenSecond?.altitudeFt}")
    // Reverse order: odd newer gives the odd latitude (different, by design).
    val d3 = AdsbDecoder()
    d3.parseFrame(even)
    Thread.sleep(5) // make the odd frame unambiguously newer
    val fOddSecond = d3.parseFrame(odd)
    println("INFO: CPR odd-newer position = ${fOddSecond?.lat}, ${fOddSecond?.lon} (expected ~52.2661, ~3.9386)")
    checkNear("CPR odd-newer latitude", fOddSecond?.lat ?: 0.0, 52.2661, 0.002)
    checkNear("CPR odd-newer longitude", fOddSecond?.lon ?: 0.0, 3.9386, 0.002)
    // CPR pair that decodes to latitude ~123 deg (even) / ~123 deg (odd)
    // — passes the NL check (both NL 1) but is geographically
    // impossible, so it must be rejected. evenLat=65536 (latE 0.5),
    // oddLat=20316 (latO ~0.155): j=20, latEven = 6*(20+0.5) = 123.0.
    check(
        "CPR rejects impossible latitude pair (~123 deg)",
        AdsbDecoder.cprGlobalDecode(65536, 0, 20316, 0, true) == null
    )

    // ---------- 3. Velocity (published frame) ----------
    val vel = hexBytes("8D485020994409940838175B284F")
    val d4 = AdsbDecoder()
    val velFrame = d4.parseFrame(vel)
    check("Velocity frame parses", velFrame != null)
    checkNear("Velocity ground speed ~159 kt", velFrame?.speedKts ?: 0.0, 159.2, 1.0)
    checkNear("Velocity track ~183 deg", velFrame?.headingDeg ?: 0.0, 182.9, 1.0)
    check("Velocity vertical rate -832 fpm", velFrame?.verticalRateFpm == -832, "vr=${velFrame?.verticalRateFpm}")

    // ---------- 4. Altitude: Q-bit + Gillham ----------
    check("Q-bit altitude 0xC38 = 38000 ft", AdsbDecoder.decodeAc12Field(0xC38) == 38000)
    check("Gillham altitude 0x20A = 0 ft", AdsbDecoder.decodeAc12Field(0x20A) == 0, "got=${AdsbDecoder.decodeAc12Field(0x20A)}")
    check("Gillham altitude 0x08A = -200 ft", AdsbDecoder.decodeAc12Field(0x08A) == -200, "got=${AdsbDecoder.decodeAc12Field(0x08A)}")
    var gillhamBad = 0
    for (alt in -1000..40000 step 100) {
        val field = gillhamAc12(alt)
        val decoded = AdsbDecoder.decodeAc12Field(field)
        if (decoded != alt) {
            gillhamBad++
            if (gillhamBad <= 3) println("  Gillham mismatch: alt=$alt field=0x${field.toString(16)} decoded=$decoded")
        }
    }
    check("Gillham round-trip -1000..40000 ft step 100", gillhamBad == 0, "mismatches=$gillhamBad")
    check("Gillham max 126700 ft", AdsbDecoder.decodeAc12Field(gillhamAc12(126700)) == 126700)
    check("Gillham invalid code rejected", AdsbDecoder.decodeAc12Field(0x000) == null)

    // ---------- 5. Squawk via DF5/DF21 (Gillham ID field) ----------
    val d5 = AdsbDecoder()
    d5.parseFrame(klm) // registers ICAO 4840D6
    for (sq in listOf("1200", "7500", "7777", "0001", "4567")) {
        val f21 = d5.parseFrame(buildDf21(0x4840D6, sq))
        check("DF21 squawk $sq", f21?.squawk == sq && f21?.icao == "4840D6", "got=${f21?.squawk}/${f21?.icao}")
    }
    val d6 = AdsbDecoder() // fresh decoder: ICAO never seen in DF17
    check(
        "DF21 from unknown ICAO unattributed (null)",
        d6.parseFrame(buildDf21(0xABCDEF, "1200")) == null
    )
    // DF5 (short surveillance identity reply) uses the same ID/AP layout.
    val df5 = buildDf21(0x4840D6, "1200").copyOf()
    df5[0] = ((5 shl 3) or 0).toByte()
    val ap5 = AdsbDecoder.crc24(df5, 4) xor 0x4840D6
    df5[4] = (ap5 ushr 16).toByte()
    df5[5] = (ap5 ushr 8).toByte()
    df5[6] = ap5.toByte()
    val f5 = d5.parseFrame(df5)
    check("DF5 squawk 1200", f5?.squawk == "1200" && f5?.df == 5, "got=${f5?.squawk}/${f5?.df}")

    // ---------- 5b. DF21 (112-bit) / DF20 / DF4 — B7 fix ----------
    val d5b = AdsbDecoder()
    d5b.parseFrame(klm) // registers ICAO 4840D6
    for (sq in listOf("1200", "7500", "7777")) {
        val f21 = d5b.parseFrame(buildDf21Long(0x4840D6, sq))
        check("DF21 112-bit squawk $sq", f21?.squawk == sq && f21?.icao == "4840D6" && f21?.df == 21, "got=${f21?.squawk}/${f21?.icao}/${f21?.df}")
    }
    val d5c = AdsbDecoder() // fresh decoder: ICAO never seen in DF17
    check(
        "DF21 112-bit from unknown ICAO unattributed (null)",
        d5c.parseFrame(buildDf21Long(0xABCDEF, "1200")) == null
    )
    // Corrupted AP on a 112-bit DF21 must be rejected.
    val bad21 = buildDf21Long(0x4840D6, "1200")
    bad21[13] = (bad21[13].toInt() xor 0x01).toByte()
    check("DF21 112-bit with bad AP rejected", d5b.parseFrame(bad21) == null)
    // DF20 altitude: Q-bit 35000 ft, Gillham 12000 ft, metric 3008 m.
    val f20q = d5b.parseFrame(buildDf20Long(0x4840D6, ac13FromAc12(qbitAc12(35000))))
    check("DF20 112-bit altitude Q-bit 35000 ft", f20q?.altitudeFt == 35000 && f20q?.df == 20, "got=${f20q?.altitudeFt}/${f20q?.df}")
    val f20g = d5b.parseFrame(buildDf20Long(0x4840D6, ac13FromAc12(gillhamAc12(12000))))
    check("DF20 112-bit altitude Gillham 12000 ft", f20g?.altitudeFt == 12000, "got=${f20g?.altitudeFt}")
    val f20m = d5b.parseFrame(buildDf20Long(0x4840D6, ac13FromAc12(3008) or 0x40))
    check("DF20 112-bit altitude metric 3008 m -> 9868 ft", f20m?.altitudeFt == 9868, "got=${f20m?.altitudeFt}")
    check(
        "DF20 112-bit from unknown ICAO unattributed (null)",
        d5c.parseFrame(buildDf20Long(0xABCDEF, ac13FromAc12(qbitAc12(35000)))) == null
    )
    // DF4 (short surveillance altitude reply): Q-bit 35000 ft.
    val f4 = d5b.parseFrame(buildDf4(0x4840D6, ac13FromAc12(qbitAc12(35000))))
    check("DF4 altitude Q-bit 35000 ft", f4?.altitudeFt == 35000 && f4?.df == 4, "got=${f4?.altitudeFt}/${f4?.df}")
    check(
        "DF4 from unknown ICAO unattributed (null)",
        d5c.parseFrame(buildDf4(0xABCDEF, ac13FromAc12(qbitAc12(35000)))) == null
    )
    // 13-bit altitude field unit checks (decodeAc13Field directly).
    check("AC13 Q-bit 35000 ft", AdsbDecoder.decodeAc13Field(ac13FromAc12(qbitAc12(35000))) == 35000)
    check("AC13 Gillham 12000 ft", AdsbDecoder.decodeAc13Field(ac13FromAc12(gillhamAc12(12000))) == 12000)
    check("AC13 metric 3008 m -> 9868 ft", AdsbDecoder.decodeAc13Field(ac13FromAc12(3008) or 0x40) == 9868)
    check("AC13 M=1/Q=1 invalid -> null", AdsbDecoder.decodeAc13Field(ac13FromAc12(qbitAc12(35000)) or 0x40) == null)
    check("AC13 all zero -> null", AdsbDecoder.decodeAc13Field(0) == null)

    // ---------- 6. ATC lookup ----------
    val atcHi = AtcLookup.estimate(30.35824, -85.79560, 35000)
    check("ATC ECP 35000 ft -> Jacksonville Center", atcHi?.kind == "Center" && atcHi?.facility == "Jacksonville Center", "got=${atcHi?.facility} ${atcHi?.freqHz}")
    check("ATC ECP 35000 ft -> ultra-high 120.325 MHz", atcHi?.freqHz == 120325000L, "got=${atcHi?.freqHz}")
    val atcHi2 = AtcLookup.estimate(30.35824, -85.79560, 25000)
    check("ATC ECP 25000 ft -> high 125.175 MHz", atcHi2?.freqHz == 125175000L, "got=${atcHi2?.freqHz}")
    val atcTower = AtcLookup.estimate(30.35824, -85.79560, 2500)
    check("ATC ECP 2500 ft -> Tower 118.95", atcTower?.kind == "Tower" && atcTower?.freqHz == 118950000L, "got=${atcTower?.kind} ${atcTower?.freqHz}")
    val atcAppr = AtcLookup.estimate(30.35824, -85.79560, 8000)
    check("ATC ECP 8000 ft -> Approach 125.2", atcAppr?.kind == "Approach" && atcAppr?.freqHz == 125200000L, "got=${atcAppr?.kind} ${atcAppr?.freqHz}")
    check("ATC far outside coverage -> null", AtcLookup.estimate(0.0, 0.0, 35000) == null)
    val atcZdc = AtcLookup.estimate(35.9, -78.8, 35000)
    check("ATC Raleigh 35000 ft -> Washington Center", atcZdc?.facility == "Washington Center", "got=${atcZdc?.facility}")
    check("ATC Jackson MS 35000 ft -> null (ZME not bundled)", AtcLookup.estimate(32.311, -90.076, 35000) == null)
    val atcZhu = AtcLookup.estimate(30.67, -88.25, 30000)
    check("ATC Mobile 30000 ft -> Houston Center", atcZhu?.facility == "Houston Center", "got=${atcZhu?.facility}")
    val atcZma = AtcLookup.estimate(26.52, -81.75, 30000)
    check("ATC Fort Myers 30000 ft -> Miami Center", atcZma?.facility == "Miami Center", "got=${atcZma?.facility}")

    // ---------- 7. Tracker: sort, distance, bearing, detail text ----------
    val tracker = AircraftTracker(SdrConfig.HOME_LAT, SdrConfig.HOME_LON)
    val east = Aircraft(icao = "A00001", lat = 30.2139, lon = -84.6721, altFt = 35000, lastSeenMs = System.currentTimeMillis())
    val near = Aircraft(icao = "A00002", callsign = "DAL1", lat = 30.3139, lon = -85.6721, altFt = 5000, lastSeenMs = System.currentTimeMillis())
    tracker.onFrame(AdsbDecoder.AdsbFrame(icao = "A00001", df = 17, lat = 30.2139, lon = -84.6721, altitudeFt = 35000))
    tracker.onFrame(AdsbDecoder.AdsbFrame(icao = "A00002", df = 17, callsign = "DAL1", lat = 30.3139, lon = -85.6721, altitudeFt = 5000))
    val sorted = tracker.aircraft()
    check("Tracker sorts nearest first", sorted.firstOrNull()?.icao == "A00002", "first=${sorted.firstOrNull()?.icao}")
    checkNear("Distance 1 deg east ~51.9 nm", tracker.distanceNm(east) ?: 0.0, 51.9, 0.5)
    checkNear("Bearing due east 90 deg", tracker.bearingDeg(east) ?: 0.0, 90.0, 0.5)
    checkNear("Bearing due north 0 deg", tracker.bearingDeg(near) ?: 0.0, 0.0, 0.5)
    val detail = aircraftDetailText(near, SdrConfig.HOME_LAT, SdrConfig.HOME_LON)
    check("Detail text has callsign", detail.contains("DAL1"))
    check("Detail text has ATC estimate line", detail.contains("ATC (ESTIMATE)"))
    check("Detail text never invents squawk", detail.contains("Squawk: —"))
    val detailEast = aircraftDetailText(east, SdrConfig.HOME_LAT, SdrConfig.HOME_LON)
    check("Detail text high-altitude ECP area -> Jacksonville Center", detailEast.contains("Jacksonville Center"), detailEast.lines().last())
    tracker.prune(System.currentTimeMillis() + 61_000L)
    check("Prune drops aircraft unseen > 60 s", tracker.aircraft().isEmpty())

    // ---------- 8. Demodulator: synthetic IQ for the KLM frame ----------
    val d7 = AdsbDecoder()
    val iq = synthIq(klm)
    val decoded = d7.feedIq(iq, iq.size)
    check("feedIq demodulates synthetic KLM frame", decoded.size == 1 && decoded[0].callsign == "KLM1023", "got=${decoded.map { it.callsign }}")
    // Split-chunk: frame straddling two feedIq calls (carry buffer).
    val d8 = AdsbDecoder()
    val half = iq.size / 2
    val part1 = d8.feedIq(iq.copyOfRange(0, half), half)
    val part2 = d8.feedIq(iq.copyOfRange(half, iq.size), iq.size - half)
    check("feedIq split chunk: nothing early, frame on 2nd call", part1.isEmpty() && part2.size == 1 && part2[0].callsign == "KLM1023", "p1=${part1.size} p2=${part2.map { it.callsign }}")
    // Noise-only IQ decodes nothing.
    val d9 = AdsbDecoder()
    val noise = ByteArray(4096) { 127.toByte() }
    check("feedIq noise-only decodes nothing", d9.feedIq(noise, noise.size).isEmpty())
    // 112-bit DF21 through the IQ path (preamble + PPM + AP check).
    val d7b = AdsbDecoder()
    d7b.feedIq(synthIq(klm), 576) // registers ICAO 4840D6 via KLM
    val iq21 = synthIq(buildDf21Long(0x4840D6, "7500"))
    val dec21 = d7b.feedIq(iq21, iq21.size)
    check("feedIq demodulates synthetic 112-bit DF21 squawk 7500", dec21.size == 1 && dec21[0].squawk == "7500" && dec21[0].df == 21, "got=${dec21.map { it.squawk }}")

    // ---------- 9. DemoTraffic through the real IQ path ----------
    val d10 = AdsbDecoder()
    val t10 = AircraftTracker(SdrConfig.HOME_LAT, SdrConfig.HOME_LON)
    DemoTraffic.start(d10, t10)
    Thread.sleep(3500)
    DemoTraffic.stop()
    val demo = t10.aircraft()
    check("DemoTraffic produces 6 aircraft", demo.size == 6, "got=${demo.size}")
    check("Demo aircraft have positions", demo.all { it.lat != null && it.lon != null })
    check("Demo aircraft have callsigns", demo.all { it.callsign != null }, demo.map { it.callsign }.toString())
    check("Demo aircraft have altitudes", demo.all { it.altFt != null })
    check("Demo aircraft have speeds", demo.all { it.speedKts != null }, demo.map { it.speedKts }.toString())
    check("Demo aircraft have headings", demo.all { it.headingDeg != null })
    check(
        "Demo aircraft near home (<100 nm)",
        demo.all { (t10.distanceNm(it) ?: 999.0) < 100.0 },
        demo.map { "%.1f".format(t10.distanceNm(it) ?: -1.0) }.toString()
    )
    check("Demo aircraft have position trails (feedIq path)", demo.all { it.trail.size >= 2 }, demo.map { it.trail.size }.toString())
    check("DemoTraffic stop terminates (no hang)", true)

    // ---------- 10. Demo ATC phrase book (v1.2) ----------
    check("expandCallsign DAL1234", AtcPhraseBook.expandCallsign("DAL1234") == "Delta 1 2 3 4", AtcPhraseBook.expandCallsign("DAL1234"))
    check("expandCallsign AAL567", AtcPhraseBook.expandCallsign("AAL567") == "American 5 6 7", AtcPhraseBook.expandCallsign("AAL567"))
    check("expandCallsign SWA4321", AtcPhraseBook.expandCallsign("SWA4321") == "Southwest 4 3 2 1", AtcPhraseBook.expandCallsign("SWA4321"))
    check("expandCallsign UAL890", AtcPhraseBook.expandCallsign("UAL890") == "United 8 9 0", AtcPhraseBook.expandCallsign("UAL890"))
    check("expandCallsign FFT1357", AtcPhraseBook.expandCallsign("FFT1357") == "Frontier 1 3 5 7", AtcPhraseBook.expandCallsign("FFT1357"))
    check("expandCallsign JBU2468", AtcPhraseBook.expandCallsign("JBU2468") == "JetBlue 2 4 6 8", AtcPhraseBook.expandCallsign("JBU2468"))
    check("expandCallsign unknown code spelled", AtcPhraseBook.expandCallsign("N12345") == "N 1 2 3 4 5", AtcPhraseBook.expandCallsign("N12345"))
    check("spellDigits 350", AtcPhraseBook.spellDigits(350) == "three five zero", AtcPhraseBook.spellDigits(350))
    check("spellAltitudeFt 3000", AtcPhraseBook.spellAltitudeFt(3000) == "three thousand", AtcPhraseBook.spellAltitudeFt(3000))
    check("spellAltitudeFt 10000", AtcPhraseBook.spellAltitudeFt(10000) == "one zero thousand", AtcPhraseBook.spellAltitudeFt(10000))
    val tx1 = AtcPhraseBook.buildTransmission(listOf("DAL1234"), java.util.Random(42))
    check("buildTransmission uses the aircraft callsign", tx1.isNotBlank() && tx1.contains("Delta"), tx1)
    val txEmpty = AtcPhraseBook.buildTransmission(emptyList(), java.util.Random(7))
    check("buildTransmission with no callsigns still speaks", txEmpty.isNotBlank(), txEmpty)
    val txA = AtcPhraseBook.buildTransmission(listOf("DAL1234"), java.util.Random(123))
    val txB = AtcPhraseBook.buildTransmission(listOf("DAL1234"), java.util.Random(123))
    check("buildTransmission deterministic for a seeded Random", txA == txB, txA)
    var txBlank = false
    for (seed in 0 until 20) {
        if (AtcPhraseBook.buildTransmission(listOf("DAL1234", "AAL567"), java.util.Random(seed.toLong())).isBlank()) txBlank = true
    }
    check("buildTransmission never blank over 20 seeds", !txBlank)

    // ---------- 11. Shared view span: tap-to-focus, follow rule, pinch (v1.3) ----------
    fun freshSpan(): ViewSpan {
        val s = ViewSpan()
        s.setView(121_500_000L, 1_024_000)
        return s
    }
    val sp1 = freshSpan()
    check("setView at 1x: span = sample rate", sp1.viewSpanHz() == 1_024_000L, sp1.viewSpanHz().toString())
    check("setView at 1x: centre = tuned freq", sp1.zoomCenterHz == 121_500_000L, sp1.zoomCenterHz.toString())
    check("setView at 1x: low edge", sp1.viewLowHz() == 120_988_000L, sp1.viewLowHz().toString())
    // focusOn halves the span and centres on the tap.
    sp1.focusOn(121_600_000L)
    check("focusOn halves span (2x)", sp1.zoomFactor == 2f && sp1.viewSpanHz() == 512_000L, "${sp1.zoomFactor} ${sp1.viewSpanHz()}")
    check("focusOn centres on tap", sp1.zoomCenterHz == 121_600_000L, sp1.zoomCenterHz.toString())
    // setView moves the base only — it must NOT move the zoom centre.
    sp1.setView(121_700_000L, 1_024_000)
    check("setView keeps zoom centre while zoomed", sp1.zoomCenterHz == 121_600_000L && sp1.zoomFactor == 2f, "${sp1.zoomCenterHz} ${sp1.zoomFactor}")
    check("setView moves base centre", sp1.baseCenterHz == 121_700_000L, sp1.baseCenterHz.toString())
    // Zoom cap at 16x.
    val sp2 = freshSpan()
    repeat(6) { sp2.focusOn(121_500_000L) }
    check("focusOn caps at 16x", sp2.zoomFactor == 16f && sp2.viewSpanHz() == 64_000L, "${sp2.zoomFactor} ${sp2.viewSpanHz()}")
    // resetZoom returns to full span.
    sp2.resetZoom()
    check("resetZoom returns to 1x full span", sp2.zoomFactor == 1f && sp2.viewSpanHz() == 1_024_000L && sp2.zoomCenterHz == 121_500_000L, "${sp2.zoomFactor} ${sp2.viewSpanHz()} ${sp2.zoomCenterHz}")
    // zoomIn / zoomOut steps (v1.7: anchored on the tuned freq).
    val sp3 = freshSpan()
    sp3.zoomIn(121_500_000L)
    check("zoomIn steps to 2x", sp3.zoomFactor == 2f, sp3.zoomFactor.toString())
    sp3.zoomOut(121_500_000L)
    check("zoomOut steps back to 1x", sp3.zoomFactor == 1f, sp3.zoomFactor.toString())
    sp3.zoomOut(121_500_000L)
    check("zoomOut at 1x stays at 1x", sp3.zoomFactor == 1f, sp3.zoomFactor.toString())
    // freqToX / xToFreq deliberately do NOT clamp: the views hide the
    // tuned marker with `if (tx in 0f..w)` and show the chevron instead,
    // so an off-screen frequency must map outside [0, width]; and a drag
    // that leaves the view keeps tuning past the edge (the activity clamps
    // the tuned frequency to the legal band).
    val sp4 = freshSpan()
    val fx = sp4.xToFreq(250f, 1000)
    checkNear("xToFreq/freqToX round-trip", sp4.freqToX(fx, 1000).toDouble(), 250.0, 0.5)
    check("freqToX extrapolates below (negative x)", sp4.freqToX(sp4.viewLowHz() - 100_000L, 1000) < 0f, sp4.freqToX(sp4.viewLowHz() - 100_000L, 1000).toString())
    check("freqToX extrapolates above (x > width)", sp4.freqToX(sp4.viewLowHz() + sp4.viewSpanHz() + 100_000L, 1000) > 1000f, sp4.freqToX(sp4.viewLowHz() + sp4.viewSpanHz() + 100_000L, 1000).toString())
    check("xToFreq left of view maps below the span", sp4.xToFreq(-50f, 1000) == 120_936_800L, sp4.xToFreq(-50f, 1000).toString())
    check("xToFreq right of view maps above the span", sp4.xToFreq(1050f, 1000) == 122_063_200L, sp4.xToFreq(1050f, 1000).toString())
    // setView recentres at 1x.
    val sp5 = freshSpan()
    sp5.focusOn(121_600_000L)
    sp5.resetZoom()
    sp5.setView(121_700_000L, 1_024_000)
    check("setView at 1x recentres on the tuned freq", sp5.zoomCenterHz == 121_700_000L, sp5.zoomCenterHz.toString())
    // Pinch (v1.7): anchored on the TUNED frequency, not the focal
    // point — the tuned frequency keeps its on-screen position.
    // At 1x the tuned 121.5 MHz is at x=500 of 1000; a 2x pinch
    // keeps it at x=500.
    val sp6 = freshSpan()
    sp6.pinchTo(2f, 121_500_000L)
    check("pinch zooms to 2x", sp6.zoomFactor == 2f, sp6.zoomFactor.toString())
    checkNear("pinch keeps tuned freq at the same screen x", sp6.freqToX(121_500_000L, 1000).toDouble(), 500.0, 0.5)
    // Pinch out to 1x returns to the full span centred on the base.
    sp6.pinchTo(0.5f, 121_500_000L)
    check("pinch out returns to 1x full span", sp6.zoomFactor == 1f && sp6.zoomCenterHz == 121_500_000L, "${sp6.zoomFactor} ${sp6.zoomCenterHz}")
    // NUDGE: the view only moves when the tuned line nears the edge.
    val sp7 = freshSpan()
    sp7.zoomIn(121_500_000L)
    sp7.zoomIn(121_500_000L) // 4x: span 256 kHz, low 121,372,000, high 121,628,000
    sp7.followTuned(121_500_000L, FollowRule.NUDGE)
    check("NUDGE leaves centre alone when well inside", sp7.zoomCenterHz == 121_500_000L, sp7.zoomCenterHz.toString())
    sp7.followTuned(121_600_000L, FollowRule.NUDGE) // 28 kHz from the high edge (< 12% = 30,720)
    check("NUDGE shifts view to put tuned line 12% inside the edge", sp7.zoomCenterHz == 121_502_720L, sp7.zoomCenterHz.toString())
    // RECENTRE_IF_EDGE: off-screen recentres, inside does not.
    val sp8 = freshSpan()
    sp8.zoomIn(121_500_000L)
    sp8.zoomIn(121_500_000L) // 4x
    sp8.followTuned(121_550_000L, FollowRule.RECENTRE_IF_EDGE) // inside, > 18% from edges
    check("RECENTRE_IF_EDGE leaves centre alone when inside", sp8.zoomCenterHz == 121_500_000L, sp8.zoomCenterHz.toString())
    sp8.setView(122_000_000L, 1_024_000) // real flow: the base follows the tune first
    sp8.followTuned(122_000_000L, FollowRule.RECENTRE_IF_EDGE) // off-screen at 4x
    check("RECENTRE_IF_EDGE recentres when off-screen", sp8.zoomCenterHz == 122_000_000L, sp8.zoomCenterHz.toString())
    // HARD_CENTRE always centres.
    val sp9 = freshSpan()
    sp9.focusOn(121_600_000L)
    sp9.followTuned(121_300_000L, FollowRule.HARD_CENTRE)
    check("HARD_CENTRE centres on the tuned freq", sp9.zoomCenterHz == 121_300_000L, sp9.zoomCenterHz.toString())
    // offScreenDirection (chevron).
    val sp10 = freshSpan()
    check("offScreenDirection below = -1", sp10.offScreenDirection(120_000_000L) == -1, sp10.offScreenDirection(120_000_000L).toString())
    check("offScreenDirection inside = 0", sp10.offScreenDirection(121_500_000L) == 0, sp10.offScreenDirection(121_500_000L).toString())
    check("offScreenDirection above = +1", sp10.offScreenDirection(122_500_000L) == 1, sp10.offScreenDirection(122_500_000L).toString())
    // onChanged fires.
    val sp11 = freshSpan()
    var changed = 0
    sp11.onChanged = { changed++ }
    sp11.focusOn(121_600_000L)
    check("onChanged fires on focus", changed == 1, changed.toString())

    // ---------- 12. Demo ATC clips: label -> clip mapping (v1.4) ----------
    check("Clip kind ECP tower 118.95 -> Tower", AtcLookup.kindForFrequencyHz(118950000L) == "Tower", AtcLookup.kindForFrequencyHz(118950000L).toString())
    check("Clip kind ECP approach 125.2 -> Approach", AtcLookup.kindForFrequencyHz(125200000L) == "Approach", AtcLookup.kindForFrequencyHz(125200000L).toString())
    check("Clip kind JAX center hi 125.175 -> Center", AtcLookup.kindForFrequencyHz(125175000L) == "Center", AtcLookup.kindForFrequencyHz(125175000L).toString())
    check("Clip kind JAX center ultra-high 120.325 -> Center", AtcLookup.kindForFrequencyHz(120325000L) == "Center", AtcLookup.kindForFrequencyHz(120325000L).toString())
    check("Clip kind ATL center hi 119.375 -> Center", AtcLookup.kindForFrequencyHz(119375000L) == "Center", AtcLookup.kindForFrequencyHz(119375000L).toString())
    check("Clip kind 118.3 shared tower -> Tower (kind unambiguous)", AtcLookup.kindForFrequencyHz(118300000L) == "Tower", AtcLookup.kindForFrequencyHz(118300000L).toString())
    check("Clip kind 125.5 shared approach -> Approach", AtcLookup.kindForFrequencyHz(125500000L) == "Approach", AtcLookup.kindForFrequencyHz(125500000L).toString())
    check("Clip kind PNS departure 125.35 -> Departure", AtcLookup.kindForFrequencyHz(125350000L) == "Departure", AtcLookup.kindForFrequencyHz(125350000L).toString())
    check("Clip kind 120.7 Tower/Approach clash -> null", AtcLookup.kindForFrequencyHz(120700000L) == null, AtcLookup.kindForFrequencyHz(120700000L).toString())
    check("Clip kind 118.4 Tower/Approach clash -> null", AtcLookup.kindForFrequencyHz(118400000L) == null, AtcLookup.kindForFrequencyHz(118400000L).toString())
    check("Clip kind guard 121.5 -> null", AtcLookup.kindForFrequencyHz(121500000L) == null, AtcLookup.kindForFrequencyHz(121500000L).toString())
    check("Clip kind FM 98.1 -> null", AtcLookup.kindForFrequencyHz(98100000L) == null, AtcLookup.kindForFrequencyHz(98100000L).toString())
    check("Clip airport ECP tower -> ECP", AtcLookup.airportCodeForFrequencyHz(118950000L) == "ECP", AtcLookup.airportCodeForFrequencyHz(118950000L).toString())
    check("Clip airport ECP approach -> ECP", AtcLookup.airportCodeForFrequencyHz(125200000L) == "ECP", AtcLookup.airportCodeForFrequencyHz(125200000L).toString())
    check("Clip airport MOB approach 118.5 -> MOB", AtcLookup.airportCodeForFrequencyHz(118500000L) == "MOB", AtcLookup.airportCodeForFrequencyHz(118500000L).toString())
    check("Clip airport shared 118.3 -> null", AtcLookup.airportCodeForFrequencyHz(118300000L) == null, AtcLookup.airportCodeForFrequencyHz(118300000L).toString())
    check("Clip airport shared 125.5 -> null", AtcLookup.airportCodeForFrequencyHz(125500000L) == null, AtcLookup.airportCodeForFrequencyHz(125500000L).toString())
    check("Clip airport center freq -> null", AtcLookup.airportCodeForFrequencyHz(125175000L) == null, AtcLookup.airportCodeForFrequencyHz(125175000L).toString())
    check("Clip airport ambiguous 120.7 -> null", AtcLookup.airportCodeForFrequencyHz(120700000L) == null, AtcLookup.airportCodeForFrequencyHz(120700000L).toString())
    check("Clip category Tower", DemoAtcClips.categoryForKind("Tower") == DemoAtcClips.Category.TOWER)
    check("Clip category Approach", DemoAtcClips.categoryForKind("Approach") == DemoAtcClips.Category.APPROACH)
    check("Clip category Departure -> Approach", DemoAtcClips.categoryForKind("Departure") == DemoAtcClips.Category.APPROACH)
    check("Clip category Center", DemoAtcClips.categoryForKind("Center") == DemoAtcClips.Category.CENTER)
    check("Clip category null -> General", DemoAtcClips.categoryForKind(null) == DemoAtcClips.Category.GENERAL)
    check("Clip category unknown kind -> General", DemoAtcClips.categoryForKind("Ground") == DemoAtcClips.Category.GENERAL)
    check("Clip freq 118.95 -> TOWER category", DemoAtcClips.categoryForFrequencyHz(118950000L) == DemoAtcClips.Category.TOWER)
    check("Clip freq 125.2 -> APPROACH category", DemoAtcClips.categoryForFrequencyHz(125200000L) == DemoAtcClips.Category.APPROACH)
    check("Clip freq 125.175 -> CENTER category", DemoAtcClips.categoryForFrequencyHz(125175000L) == DemoAtcClips.Category.CENTER)
    check("Clip freq 121.5 -> GENERAL category", DemoAtcClips.categoryForFrequencyHz(121500000L) == DemoAtcClips.Category.GENERAL)
    check("Clip freq ambiguous 120.7 -> GENERAL category", DemoAtcClips.categoryForFrequencyHz(120700000L) == DemoAtcClips.Category.GENERAL)
    check("Tower clips = 5 incl airband", DemoAtcClips.clipFileNames(DemoAtcClips.Category.TOWER).size == 5 && "atc_airband" in DemoAtcClips.clipFileNames(DemoAtcClips.Category.TOWER), DemoAtcClips.clipFileNames(DemoAtcClips.Category.TOWER).toString())
    check("Approach clips = 2", DemoAtcClips.clipFileNames(DemoAtcClips.Category.APPROACH).size == 2, DemoAtcClips.clipFileNames(DemoAtcClips.Category.APPROACH).toString())
    check("Center clips = 2", DemoAtcClips.clipFileNames(DemoAtcClips.Category.CENTER).size == 2, DemoAtcClips.clipFileNames(DemoAtcClips.Category.CENTER).toString())
    check("General clips = 2", DemoAtcClips.clipFileNames(DemoAtcClips.Category.GENERAL).size == 2, DemoAtcClips.clipFileNames(DemoAtcClips.Category.GENERAL).toString())
    val allClipNames = DemoAtcClips.Category.values().flatMap { DemoAtcClips.clipFileNames(it) }
    check("No clip repeats within a category", DemoAtcClips.Category.values().all { DemoAtcClips.clipFileNames(it).toSet().size == DemoAtcClips.clipFileNames(it).size })
    check("Clip names are valid raw resource names", allClipNames.all { n -> n.isNotEmpty() && n == n.lowercase() && n.all { c -> c.isLetterOrDigit() || c == '_' } }, allClipNames.toString())
    check("LiveATC ICAO ECP tower -> KECP", DemoAtcClips.liveAtcIcaoForFrequencyHz(118950000L) == "KECP", DemoAtcClips.liveAtcIcaoForFrequencyHz(118950000L).toString())
    check("LiveATC ICAO shared 118.3 -> null", DemoAtcClips.liveAtcIcaoForFrequencyHz(118300000L) == null, DemoAtcClips.liveAtcIcaoForFrequencyHz(118300000L).toString())
    check("LiveATC URL ECP tower -> KECP search page", DemoAtcClips.liveAtcUrlForFrequencyHz(118950000L) == "https://www.liveatc.net/search/?icao=KECP", DemoAtcClips.liveAtcUrlForFrequencyHz(118950000L))
    check("LiveATC URL guard 121.5 -> feed index", DemoAtcClips.liveAtcUrlForFrequencyHz(121500000L) == "https://www.liveatc.net/feedindex.php", DemoAtcClips.liveAtcUrlForFrequencyHz(121500000L))
    check("LiveATC URL center freq -> feed index", DemoAtcClips.liveAtcUrlForFrequencyHz(125175000L) == "https://www.liveatc.net/feedindex.php", DemoAtcClips.liveAtcUrlForFrequencyHz(125175000L))
    check("LiveATC URL never a stream URL", DemoAtcClips.Category.values().all { true } && !DemoAtcClips.liveAtcUrlForFrequencyHz(118950000L).contains("d.liveatc") && !DemoAtcClips.LIVEATC_INDEX_URL.contains("d.liveatc"))

    // ---------- 13. Demo audio for every band (v1.5) ----------
    check("Band NOAA 162.55 -> NOAA", DemoAtcClips.categoryForFrequencyHz(162550000L) == DemoAtcClips.Category.NOAA)
    check("Band NOAA 162.4 -> NOAA", DemoAtcClips.categoryForFrequencyHz(162400000L) == DemoAtcClips.Category.NOAA)
    check("Band 162.6 (above NOAA) -> GENERAL", DemoAtcClips.categoryForFrequencyHz(162600000L) == DemoAtcClips.Category.GENERAL)
    check("Band FM 98.1 -> FM", DemoAtcClips.categoryForFrequencyHz(98100000L) == DemoAtcClips.Category.FM)
    check("Band FM 88.0 -> FM", DemoAtcClips.categoryForFrequencyHz(88000000L) == DemoAtcClips.Category.FM)
    check("Band FM 108.0 -> FM", DemoAtcClips.categoryForFrequencyHz(108000000L) == DemoAtcClips.Category.FM)
    check("Band FM 108.1 (above FM) -> GENERAL", DemoAtcClips.categoryForFrequencyHz(108100000L) == DemoAtcClips.Category.GENERAL)
    check("Band 2m 146.52 -> HAM", DemoAtcClips.categoryForFrequencyHz(146520000L) == DemoAtcClips.Category.HAM)
    check("Band 70cm 446.0 -> HAM", DemoAtcClips.categoryForFrequencyHz(446000000L) == DemoAtcClips.Category.HAM)
    check("Band shortwave 10 MHz -> SHORTWAVE", DemoAtcClips.categoryForFrequencyHz(10000000L) == DemoAtcClips.Category.SHORTWAVE)
    check("Band shortwave 3 MHz -> SHORTWAVE", DemoAtcClips.categoryForFrequencyHz(3000000L) == DemoAtcClips.Category.SHORTWAVE)
    check("Band shortwave 30 MHz -> SHORTWAVE", DemoAtcClips.categoryForFrequencyHz(30000000L) == DemoAtcClips.Category.SHORTWAVE)
    check("Band ADS-B 1090 -> NONE (silent)", DemoAtcClips.categoryForFrequencyHz(1090000000L) == DemoAtcClips.Category.NONE)
    check("Band UAT 978 -> NONE (silent)", DemoAtcClips.categoryForFrequencyHz(978000000L) == DemoAtcClips.Category.NONE)
    check("Band unknown 50 MHz -> GENERAL (never guesses)", DemoAtcClips.categoryForFrequencyHz(50000000L) == DemoAtcClips.Category.GENERAL)
    check("Band airband 121.5 still GENERAL", DemoAtcClips.categoryForFrequencyHz(121500000L) == DemoAtcClips.Category.GENERAL)
    check("Band airband 118.95 still TOWER", DemoAtcClips.categoryForFrequencyHz(118950000L) == DemoAtcClips.Category.TOWER)
    check("NOAA clips = 2", DemoAtcClips.clipFileNames(DemoAtcClips.Category.NOAA) == listOf("noaa_wx_1", "noaa_wx_2"), DemoAtcClips.clipFileNames(DemoAtcClips.Category.NOAA).toString())
    check("FM clips = 2", DemoAtcClips.clipFileNames(DemoAtcClips.Category.FM) == listOf("fm_1", "fm_2"), DemoAtcClips.clipFileNames(DemoAtcClips.Category.FM).toString())
    check("HAM clips = 2", DemoAtcClips.clipFileNames(DemoAtcClips.Category.HAM) == listOf("ham_1", "ham_2"), DemoAtcClips.clipFileNames(DemoAtcClips.Category.HAM).toString())
    check("SHORTWAVE clips = 1", DemoAtcClips.clipFileNames(DemoAtcClips.Category.SHORTWAVE) == listOf("sw_1"), DemoAtcClips.clipFileNames(DemoAtcClips.Category.SHORTWAVE).toString())
    check("NONE clips = 0", DemoAtcClips.clipFileNames(DemoAtcClips.Category.NONE).isEmpty())
    check("isAtcSet TOWER/APPROACH/CENTER/GENERAL", listOf(DemoAtcClips.Category.TOWER, DemoAtcClips.Category.APPROACH, DemoAtcClips.Category.CENTER, DemoAtcClips.Category.GENERAL).all { DemoAtcClips.isAtcSet(it) })
    check("isAtcSet false for NOAA/FM/HAM/SHORTWAVE/NONE", listOf(DemoAtcClips.Category.NOAA, DemoAtcClips.Category.FM, DemoAtcClips.Category.HAM, DemoAtcClips.Category.SHORTWAVE, DemoAtcClips.Category.NONE).none { DemoAtcClips.isAtcSet(it) })
    check("Label NONE = ADS-B (data only)", DemoAtcClips.labelForCategory(DemoAtcClips.Category.NONE) == "ADS-B (data only)")
    check("Label NOAA = NOAA weather", DemoAtcClips.labelForCategory(DemoAtcClips.Category.NOAA) == "NOAA weather")
    check("FM display name says demo music", DemoAtcClips.displayNameForClip("fm_1").contains("demo music") && DemoAtcClips.displayNameForClip("fm_2").contains("demo music"), DemoAtcClips.displayNameForClip("fm_1"))
    check("NOAA display name", DemoAtcClips.displayNameForClip("noaa_wx_1") == "NOAA weather report")
    check("Ham display name", DemoAtcClips.displayNameForClip("ham_1") == "Ham repeater — Egg Harbor")

    // ---------- 14. Tap-to-peak snap (v1.5) ----------
    val snapSignals = listOf(
        SignalInfo(121650000L, 25f, "Airband (AM)", Modulation.AM, 8000),
        SignalInfo(121300000L, 18f, "Airband (AM)", Modulation.AM, 8000)
    )
    // Narrow span 1.024 MHz across 344 px: ~2,977 Hz/px, 14 px ~ 41.7 kHz.
    check("Snap: tap 10 kHz off peak snaps to peak", SignalIdentifier.snapToPeak(121660000L, snapSignals, 121000000L, 1024000, 344) == 121650000L, SignalIdentifier.snapToPeak(121660000L, snapSignals, 121000000L, 1024000, 344).toString())
    check("Snap: tap on peak stays on peak", SignalIdentifier.snapToPeak(121650000L, snapSignals, 121000000L, 1024000, 344) == 121650000L)
    check("Snap: tap 150 kHz off peak does NOT snap", SignalIdentifier.snapToPeak(121800000L, snapSignals, 121000000L, 1024000, 344) == 121800000L)
    check("Snap: tap near second peak snaps to it", SignalIdentifier.snapToPeak(121310000L, snapSignals, 121000000L, 1024000, 344) == 121300000L)
    check("Snap: empty signals -> tapped freq", SignalIdentifier.snapToPeak(121660000L, emptyList(), 121000000L, 1024000, 344) == 121660000L)
    check("Snap: zero width -> tapped freq", SignalIdentifier.snapToPeak(121660000L, snapSignals, 121000000L, 1024000, 0) == 121660000L)
    check("Snap: zero span -> tapped freq", SignalIdentifier.snapToPeak(121660000L, snapSignals, 121000000L, 0, 344) == 121660000L)

    // ---------- 15. Demo scene anchor (v1.5) ----------
    check("Anchor 121.5 MHz -> 121.5 MHz", DemoIqSource.anchorHzFor(121500000L) == 121500000L, DemoIqSource.anchorHzFor(121500000L).toString())
    check("Anchor 121.65 MHz -> 121.5 MHz (same block)", DemoIqSource.anchorHzFor(121650000L) == 121500000L, DemoIqSource.anchorHzFor(121650000L).toString())
    check("Anchor 121.749999 MHz -> 121.5 MHz", DemoIqSource.anchorHzFor(121749999L) == 121500000L)
    check("Anchor 121.75 MHz -> 121.75 MHz (next block)", DemoIqSource.anchorHzFor(121750000L) == 121750000L)
    check("AM station does not move within a block", DemoIqSource.stationHzFor(121500000L, 150000.0) == 121650000L && DemoIqSource.stationHzFor(121650000L, 150000.0) == 121650000L)
    check("FM station does not move within a block", DemoIqSource.stationHzFor(121500000L, -200000.0) == 121300000L && DemoIqSource.stationHzFor(121650000L, -200000.0) == 121300000L)

    // ---------- 16. Fine-tune steps (v1.5) ----------
    check("FineTune next 1k -> 5k", FineTune.nextStepSize(1000L) == 5000L)
    check("FineTune next 5k -> 25k", FineTune.nextStepSize(5000L) == 25000L)
    check("FineTune next 25k -> 1k", FineTune.nextStepSize(25000L) == 1000L)
    check("FineTune next unknown -> 1k", FineTune.nextStepSize(9999L) == 1000L)
    check("FineTune label 1k", FineTune.stepLabel(1000L) == "±1 kHz")
    check("FineTune label 25k", FineTune.stepLabel(25000L) == "±25 kHz")
    check("FineTune apply +1k", FineTune.applyStep(121500000L, 1000L) == 121501000L)
    check("FineTune apply -1k", FineTune.applyStep(121500000L, -1000L) == 121499000L)
    check("FineTune clamps at band bottom", FineTune.applyStep(500000L, -1000L) == 500000L)
    check("FineTune clamps at band top", FineTune.applyStep(1766000000L, 25000L) == 1766000000L)

    // ---------- 17. Demo audio router: single-source invariant (v1.6) ----------
    // Theron (Dec 10, 2026 ~06:34 CST): switching AM -> FM left the
    // flight-traffic radio AND the FM audio sounding at the same time.
    // The router is the single source of truth: exactly one source
    // (CLIPS / TTS / TONE / SILENT) for any inputs, and a source change
    // is always stop-all-then-start. These tests assert the decision
    // and the transition for every path in the bug report.
    val r = DemoAudioRouter
    // Clips own the audio whenever proven OR still proving (null).
    check("router AM clips proven -> CLIPS", r.decide(true, true, DemoAtcClips.Category.GENERAL, true, null) == DemoAudioRouter.Source.CLIPS)
    check("router FM clips proven -> CLIPS", r.decide(true, true, DemoAtcClips.Category.FM, true, null) == DemoAudioRouter.Source.CLIPS)
    check("router NOAA clips proven -> CLIPS", r.decide(true, true, DemoAtcClips.Category.NOAA, true, null) == DemoAudioRouter.Source.CLIPS)
    check("router AM clips proving -> CLIPS", r.decide(true, true, DemoAtcClips.Category.TOWER, null, null) == DemoAudioRouter.Source.CLIPS)
    check("router FM clips proving -> CLIPS", r.decide(true, true, DemoAtcClips.Category.FM, null, true) == DemoAudioRouter.Source.CLIPS)
    // Clips failed: TTS only on airband sets, only when TTS is up.
    check("router AM clips fail + TTS up -> TTS", r.decide(true, true, DemoAtcClips.Category.TOWER, false, true) == DemoAudioRouter.Source.TTS)
    check("router CENTER clips fail + TTS up -> TTS", r.decide(true, true, DemoAtcClips.Category.CENTER, false, true) == DemoAudioRouter.Source.TTS)
    check("router FM clips fail + TTS up -> TONE", r.decide(true, true, DemoAtcClips.Category.FM, false, true) == DemoAudioRouter.Source.TONE)
    check("router NOAA clips fail + TTS up -> TONE", r.decide(true, true, DemoAtcClips.Category.NOAA, false, true) == DemoAudioRouter.Source.TONE)
    check("router HAM clips fail + TTS up -> TONE", r.decide(true, true, DemoAtcClips.Category.HAM, false, true) == DemoAudioRouter.Source.TONE)
    // Clips failed and TTS down/unproven: tone fallback everywhere.
    check("router AM clips fail + TTS down -> TONE", r.decide(true, true, DemoAtcClips.Category.GENERAL, false, false) == DemoAudioRouter.Source.TONE)
    check("router FM clips fail + TTS unproven -> TONE", r.decide(true, true, DemoAtcClips.Category.FM, false, null) == DemoAudioRouter.Source.TONE)
    // Silence: demo off, audio off, data-only band (ADS-B is silent).
    check("router demo off -> SILENT", r.decide(false, true, DemoAtcClips.Category.GENERAL, true, true) == DemoAudioRouter.Source.SILENT)
    check("router audio off -> SILENT", r.decide(true, false, DemoAtcClips.Category.GENERAL, true, true) == DemoAudioRouter.Source.SILENT)
    check("router ADS-B clips proven -> SILENT", r.decide(true, true, DemoAtcClips.Category.NONE, true, true) == DemoAudioRouter.Source.SILENT)
    check("router ADS-B clips proving -> SILENT", r.decide(true, true, DemoAtcClips.Category.NONE, null, null) == DemoAudioRouter.Source.SILENT)
    // The reported bug: AM -> FM and FM -> AM retunes stay in CLIPS
    // (one source, a retune — never a second source starting).
    check("router AM->FM retune stays CLIPS", r.decide(true, true, DemoAtcClips.Category.FM, true, null) == DemoAudioRouter.Source.CLIPS)
    check("router FM->AM retune stays CLIPS", r.decide(true, true, DemoAtcClips.Category.GENERAL, true, null) == DemoAudioRouter.Source.CLIPS)
    // Sweep: clips available always wins over TTS (except NONE), for
    // every category — TTS/tone can never sound while a clip plays.
    var sweepOk = true
    for (cat in DemoAtcClips.Category.values()) {
        val got = r.decide(true, true, cat, true, true)
        val want = if (cat == DemoAtcClips.Category.NONE) DemoAudioRouter.Source.SILENT else DemoAudioRouter.Source.CLIPS
        if (got != want) sweepOk = false
    }
    check("router sweep: clips available wins in every band", sweepOk)
    // Sweep: clips failed + TTS up -> TTS on ATC sets, TONE elsewhere.
    var sweepOk2 = true
    for (cat in DemoAtcClips.Category.values()) {
        val got = r.decide(true, true, cat, false, true)
        val want = when {
            cat == DemoAtcClips.Category.NONE -> DemoAudioRouter.Source.SILENT
            DemoAtcClips.isAtcSet(cat) -> DemoAudioRouter.Source.TTS
            else -> DemoAudioRouter.Source.TONE
        }
        if (got != want) sweepOk2 = false
    }
    check("router sweep: clips failed -> TTS on ATC sets, TONE elsewhere", sweepOk2)
    // Stateless: rapid successive retunes re-decide from scratch —
    // the same inputs always give the same source, so retunes can
    // never stack sources.
    var rapidOk = true
    val cats = listOf(DemoAtcClips.Category.GENERAL, DemoAtcClips.Category.FM, DemoAtcClips.Category.GENERAL, DemoAtcClips.Category.FM, DemoAtcClips.Category.NOAA, DemoAtcClips.Category.TOWER, DemoAtcClips.Category.FM)
    for (cat in cats) {
        if (r.decide(true, true, cat, true, null) != DemoAudioRouter.Source.CLIPS) rapidOk = false
    }
    check("router rapid retunes always decide CLIPS (stateless)", rapidOk)
    // Transitions: a category change inside CLIPS is a retune, not a
    // source switch; any real source change is stop-all-then-start.
    check("transition CLIPS->CLIPS cat change -> RETUNE_CLIPS", r.transition(DemoAudioRouter.Source.CLIPS, DemoAudioRouter.Source.CLIPS, true) == DemoAudioRouter.Transition.RETUNE_CLIPS)
    check("transition CLIPS->CLIPS same cat -> NO_CHANGE", r.transition(DemoAudioRouter.Source.CLIPS, DemoAudioRouter.Source.CLIPS, false) == DemoAudioRouter.Transition.NO_CHANGE)
    check("transition CLIPS->TTS -> STOP_ALL_THEN_START", r.transition(DemoAudioRouter.Source.CLIPS, DemoAudioRouter.Source.TTS, false) == DemoAudioRouter.Transition.STOP_ALL_THEN_START)
    check("transition TTS->CLIPS -> STOP_ALL_THEN_START", r.transition(DemoAudioRouter.Source.TTS, DemoAudioRouter.Source.CLIPS, false) == DemoAudioRouter.Transition.STOP_ALL_THEN_START)
    check("transition CLIPS->TONE -> STOP_ALL_THEN_START", r.transition(DemoAudioRouter.Source.CLIPS, DemoAudioRouter.Source.TONE, false) == DemoAudioRouter.Transition.STOP_ALL_THEN_START)
    check("transition TONE->CLIPS -> STOP_ALL_THEN_START", r.transition(DemoAudioRouter.Source.TONE, DemoAudioRouter.Source.CLIPS, false) == DemoAudioRouter.Transition.STOP_ALL_THEN_START)
    check("transition TTS->TONE -> STOP_ALL_THEN_START", r.transition(DemoAudioRouter.Source.TTS, DemoAudioRouter.Source.TONE, false) == DemoAudioRouter.Transition.STOP_ALL_THEN_START)
    check("transition SILENT->CLIPS -> STOP_ALL_THEN_START", r.transition(DemoAudioRouter.Source.SILENT, DemoAudioRouter.Source.CLIPS, false) == DemoAudioRouter.Transition.STOP_ALL_THEN_START)
    check("transition CLIPS->SILENT -> STOP_ALL_THEN_START", r.transition(DemoAudioRouter.Source.CLIPS, DemoAudioRouter.Source.SILENT, false) == DemoAudioRouter.Transition.STOP_ALL_THEN_START)
    check("transition TTS->TTS cat change -> NO_CHANGE", r.transition(DemoAudioRouter.Source.TTS, DemoAudioRouter.Source.TTS, true) == DemoAudioRouter.Transition.NO_CHANGE)
    check("transition TONE->TONE cat change -> NO_CHANGE", r.transition(DemoAudioRouter.Source.TONE, DemoAudioRouter.Source.TONE, true) == DemoAudioRouter.Transition.NO_CHANGE)
    check("transition SILENT->SILENT -> NO_CHANGE", r.transition(DemoAudioRouter.Source.SILENT, DemoAudioRouter.Source.SILENT, false) == DemoAudioRouter.Transition.NO_CHANGE)

    // ---------- 18. Mode-button audio fix: mode-first category (v1.7) ----------
    // Theron (Dec 10, 2026 ~07:23 CST): the v1.6 fix worked for
    // PRESETS but NOT for the MODE button — tapping mode still left
    // two audio sources playing. Root cause: the category was
    // frequency-only, and setMode never retuned, so a mode tap left
    // the frequency (and the category) unchanged and the router saw
    // NO_CHANGE. The category is now mode first, then frequency,
    // and setMode retunes to the mode's home frequency when the
    // tuned frequency is outside the mode's bands.
    check("mode FM + 121.5 -> FM (not ATC)", DemoAtcClips.categoryForMode("FM", 121500000L) == DemoAtcClips.Category.FM)
    check("mode AM + 121.5 -> GENERAL (frequency mapping)", DemoAtcClips.categoryForMode("AM", 121500000L) == DemoAtcClips.Category.GENERAL)
    check("mode FM + 98.1 -> FM", DemoAtcClips.categoryForMode("FM", 98100000L) == DemoAtcClips.Category.FM)
    check("mode FM + NOAA 162.55 -> NOAA", DemoAtcClips.categoryForMode("FM", 162550000L) == DemoAtcClips.Category.NOAA)
    check("mode FM + 2m 146.52 -> HAM", DemoAtcClips.categoryForMode("FM", 146520000L) == DemoAtcClips.Category.HAM)
    check("mode FM + tower 118.95 -> FM (FM demod owns it)", DemoAtcClips.categoryForMode("FM", 118950000L) == DemoAtcClips.Category.FM)
    check("mode AM + tower 118.95 -> TOWER", DemoAtcClips.categoryForMode("AM", 118950000L) == DemoAtcClips.Category.TOWER)
    check("mode AM + FM 98.1 -> FM (v1.5 drag behaviour kept)", DemoAtcClips.categoryForMode("AM", 98100000L) == DemoAtcClips.Category.FM)
    check("mode ADSB + 1090 -> NONE (silent)", DemoAtcClips.categoryForMode("ADSB", 1090000000L) == DemoAtcClips.Category.NONE)
    check("mode ADSB + 121.5 -> NONE (silent)", DemoAtcClips.categoryForMode("ADSB", 121500000L) == DemoAtcClips.Category.NONE)
    check("home FM = 98.1", DemoAtcClips.homeFrequencyHz("FM") == 98100000L)
    check("home AM = 121.5", DemoAtcClips.homeFrequencyHz("AM") == 121500000L)
    check("AM band: 121.5 in", DemoAtcClips.isFrequencyInModeBands("AM", 121500000L))
    check("AM band: 98.1 out", !DemoAtcClips.isFrequencyInModeBands("AM", 98100000L))
    check("AM band: shortwave 10 MHz in", DemoAtcClips.isFrequencyInModeBands("AM", 10000000L))
    check("FM band: 98.1 in", DemoAtcClips.isFrequencyInModeBands("FM", 98100000L))
    check("FM band: NOAA 162.55 in", DemoAtcClips.isFrequencyInModeBands("FM", 162550000L))
    check("FM band: 2m 146.52 in", DemoAtcClips.isFrequencyInModeBands("FM", 146520000L))
    check("FM band: 70cm 446.0 in", DemoAtcClips.isFrequencyInModeBands("FM", 446000000L))
    check("FM band: 121.5 out", !DemoAtcClips.isFrequencyInModeBands("FM", 121500000L))
    check("FM band: shortwave 10 MHz out", !DemoAtcClips.isFrequencyInModeBands("FM", 10000000L))
    check("ADSB band: 1090 out (no voice band)", !DemoAtcClips.isFrequencyInModeBands("ADSB", 1090000000L))
    // The reported bug, at the router level: AM/121.5 (GENERAL) ->
    // tap FM with the frequency UNCHANGED -> category FM, so the
    // router retunes the clips (one source switches, never two).
    val catAm1215 = DemoAtcClips.categoryForMode("AM", 121500000L)
    val catFm1215 = DemoAtcClips.categoryForMode("FM", 121500000L)
    val catFm981 = DemoAtcClips.categoryForMode("FM", 98100000L)
    val catAmHome = DemoAtcClips.categoryForMode("AM", DemoAtcClips.homeFrequencyHz("AM"))
    check("mode switch AM->FM unchanged freq changes category", catAm1215 != catFm1215 && catFm1215 == DemoAtcClips.Category.FM)
    check("mode switch AM->FM unchanged freq -> RETUNE_CLIPS", r.transition(DemoAudioRouter.Source.CLIPS, DemoAudioRouter.Source.CLIPS, catAm1215 != catFm1215) == DemoAudioRouter.Transition.RETUNE_CLIPS)
    check("mode switch FM->AM in-band -> RETUNE_CLIPS", r.transition(DemoAudioRouter.Source.CLIPS, DemoAudioRouter.Source.CLIPS, catFm1215 != catAm1215) == DemoAudioRouter.Transition.RETUNE_CLIPS)
    // FM/98.1 -> tap AM: the mode button retunes to the AM home
    // frequency 121.5, whose category is GENERAL -> RETUNE_CLIPS.
    check("mode switch FM->AM retunes home, category changes", catFm981 != catAmHome)
    check("mode switch FM->AM -> RETUNE_CLIPS", r.transition(DemoAudioRouter.Source.CLIPS, DemoAudioRouter.Source.CLIPS, catFm981 != catAmHome) == DemoAudioRouter.Transition.RETUNE_CLIPS)
    // Rapid mode toggles never stack: every decision in the toggle
    // sequence is the same single source (CLIPS).
    var toggleOk = true
    val toggleCats = listOf(catAm1215, catFm1215, catAm1215, catFm1215, catFm981, catAmHome, catFm981)
    for (c in toggleCats) {
        if (r.decide(true, true, c, true, null) != DemoAudioRouter.Source.CLIPS) toggleOk = false
    }
    check("rapid mode toggles always decide CLIPS (stateless)", toggleOk)
    // Preset switches still work as in v1.6 (frequency + mode together).
    check("preset AM 121.5 -> FM 98.1 retunes clips", r.transition(DemoAudioRouter.Source.CLIPS, DemoAudioRouter.Source.CLIPS, catAm1215 != catFm981) == DemoAudioRouter.Transition.RETUNE_CLIPS)
    check("preset FM 98.1 -> AM 121.5 retunes clips", r.transition(DemoAudioRouter.Source.CLIPS, DemoAudioRouter.Source.CLIPS, catFm981 != catAm1215) == DemoAudioRouter.Transition.RETUNE_CLIPS)

    // ---------- 19. User presets: add / delete / persist (v1.7) ----------
    val up1 = UserPresets.UserPreset("118.100 AM", 118100000L, "AM")
    val up2 = UserPresets.UserPreset("Home FM", 98100000L, "FM")
    val up3 = UserPresets.UserPreset("NOAA", 162550000L, "FM")
    val upEncoded = UserPresets.encode(listOf(up1, up2, up3))
    check("presets encode/decode round-trips", UserPresets.decode(upEncoded) == listOf(up1, up2, up3), upEncoded)
    check("presets decode empty -> empty", UserPresets.decode("") == emptyList<UserPresets.UserPreset>() && UserPresets.decode(null).isEmpty())
    check("presets decode skips malformed lines", UserPresets.decode("bad line\n${UserPresets.encode(listOf(up1))}\n123|xx|AM\n1|2|XX") == listOf(up1))
    check("presets add appends", UserPresets.add(listOf(up1), up2) == listOf(up1, up2))
    check("presets add same freq+mode replaces name", UserPresets.add(listOf(up1), UserPresets.UserPreset("Tower", 118100000L, "AM")) == listOf(UserPresets.UserPreset("Tower", 118100000L, "AM")))
    check("presets add same freq different mode keeps both", UserPresets.add(listOf(up1), UserPresets.UserPreset("118.100 FM", 118100000L, "FM")).size == 2)
    check("presets delete removes by index", UserPresets.delete(listOf(up1, up2, up3), 1) == listOf(up1, up3))
    check("presets delete out of range is a no-op", UserPresets.delete(listOf(up1), 5) == listOf(up1))
    check("presets default name AM", UserPresets.defaultName(118100000L, "AM") == "118.100 AM", UserPresets.defaultName(118100000L, "AM"))
    check("presets default name FM", UserPresets.defaultName(98100000L, "FM") == "98.100 FM")
    check("presets default name ADS-B", UserPresets.defaultName(1090000000L, "ADSB") == "1090.000 ADS-B")
    check("presets sanitize strips separators", UserPresets.sanitizeName("a|b\nc") == "a/b c")
    check("presets mode label ADS-B", UserPresets.modeLabel("ADSB") == "ADS-B" && UserPresets.modeLabel("AM") == "AM")

    // ---------- 20. Zoom anchoring: tuned freq stays put (v1.7) ----------
    // Tuned 121.55 MHz sits at 40.2% across a 2x view centred on
    // 121.6 MHz; zooming in/out keeps it at 40.2%.
    val za = freshSpan()
    za.focusOn(121_600_000L) // 2x, centre 121.6M, span 512 kHz
    za.setView(121_550_000L, 1_024_000) // base moves, zoom centre stays
    checkNear("zoom anchor: tuned freq at 40.2% before zoom", za.freqToX(121_550_000L, 1000).toDouble(), 402.34, 0.5)
    za.zoomIn(121_550_000L) // 4x
    check("zoomIn steps to 4x", za.zoomFactor == 4f, za.zoomFactor.toString())
    checkNear("zoomIn keeps tuned freq at the same screen x", za.freqToX(121_550_000L, 1000).toDouble(), 402.34, 0.5)
    za.zoomOut(121_550_000L) // back to 2x
    check("zoomOut steps back to 2x", za.zoomFactor == 2f, za.zoomFactor.toString())
    checkNear("zoomOut keeps tuned freq at the same screen x", za.freqToX(121_550_000L, 1000).toDouble(), 402.34, 0.5)
    za.zoomOut(121_550_000L) // back to 1x, centre = base (tuned) freq
    check("zoomOut to 1x centres on the tuned freq", za.zoomFactor == 1f && za.zoomCenterHz == 121_550_000L, "${za.zoomFactor} ${za.zoomCenterHz}")
    // Off-screen tuned frequency: zoom re-centres on it first.
    val zb = freshSpan()
    zb.focusOn(121_600_000L) // 2x, view 121.344–121.856 MHz
    zb.zoomIn(121_870_000L) // tuned off-screen above -> re-centre, then zoom
    check("zoomIn off-screen tuned freq re-centres", zb.zoomCenterHz == 121_870_000L && zb.zoomFactor == 4f, "${zb.zoomCenterHz} ${zb.zoomFactor}")
    checkNear("zoomIn off-screen tuned freq ends at centre", zb.freqToX(121_870_000L, 1000).toDouble(), 500.0, 0.5)
    zb.zoomOut(121_600_000L) // tuned off-screen below -> re-centre, then zoom
    check("zoomOut off-screen tuned freq re-centres", zb.zoomCenterHz == 121_600_000L && zb.zoomFactor == 2f, "${zb.zoomCenterHz} ${zb.zoomFactor}")
    checkNear("zoomOut off-screen tuned freq ends at centre", zb.freqToX(121_600_000L, 1000).toDouble(), 500.0, 0.5)
    // Pinch keeps the tuned fraction even near the edge (121.5 MHz
    // base, tuned 122.0 MHz at 98.8% across the 1x view).
    val zc = freshSpan()
    zc.pinchTo(2f, 122_000_000L)
    check("pinch zooms to 2x", zc.zoomFactor == 2f, zc.zoomFactor.toString())
    checkNear("pinch keeps tuned freq at the same screen x", zc.freqToX(122_000_000L, 1000).toDouble(), 988.28, 0.5)
    // Tap elsewhere still moves the tuned frequency (focusOn).
    val zd = freshSpan()
    zd.zoomIn(121_500_000L) // 2x centred on 121.5 MHz
    zd.focusOn(121_700_000L) // tap elsewhere: halves again, centres on the tap
    check("tap-to-focus still moves the tuned freq", zd.zoomCenterHz == 121_700_000L && zd.zoomFactor == 4f, "${zd.zoomCenterHz} ${zd.zoomFactor}")
    // Wide span (2.4 MHz): same anchoring at the other sample rate.
    val zw = ViewSpan()
    zw.setView(98_100_000L, 2_400_000)
    zw.focusOn(98_200_000L) // 2x, centre 98.2 MHz, span 1.2 MHz
    zw.zoomIn(98_100_000L) // 4x; tuned 98.1 MHz at 41.7% before and after
    checkNear("zoomIn (Wide) keeps tuned freq fraction", zw.freqToX(98_100_000L, 1000).toDouble(), 416.67, 0.5)

    // ---------- 21. Tune-vs-scroll gesture classification (v1.7) ----------
    // Theron (Dec 10, 2026 ~07:31 CST): scrolling up and down the
    // radio screen sometimes accidentally changed the frequency.
    // A drag only tunes once it is clearly horizontal past the
    // touch slop; a mostly-vertical gesture is a scroll.
    val gc = GestureClassify
    check("gesture no movement -> UNDECIDED", gc.classify(0f, 0f, 16f) == GestureClassify.DragKind.UNDECIDED)
    check("gesture below slop -> UNDECIDED", gc.classify(5f, 5f, 16f) == GestureClassify.DragKind.UNDECIDED)
    check("gesture exactly at slop -> UNDECIDED", gc.classify(16f, 5f, 16f) == GestureClassify.DragKind.UNDECIDED)
    check("gesture horizontal past slop -> TUNE", gc.classify(30f, 5f, 16f) == GestureClassify.DragKind.TUNE)
    check("gesture horizontal left -> TUNE", gc.classify(-30f, 5f, 16f) == GestureClassify.DragKind.TUNE)
    check("gesture vertical past slop -> SCROLL", gc.classify(5f, 30f, 16f) == GestureClassify.DragKind.SCROLL)
    check("gesture vertical up -> SCROLL", gc.classify(5f, -30f, 16f) == GestureClassify.DragKind.SCROLL)
    check("gesture 45-degree tie -> SCROLL (never tune on ambiguous)", gc.classify(20f, 20f, 16f) == GestureClassify.DragKind.SCROLL)
    check("gesture mostly horizontal with vertical wobble -> TUNE", gc.classify(40f, 15f, 16f) == GestureClassify.DragKind.TUNE)
    check("gesture mostly vertical with horizontal wobble -> SCROLL", gc.classify(15f, 40f, 16f) == GestureClassify.DragKind.SCROLL)

    // ---------- 22. Demo scene anchor freeze (v1.7) ----------
    // Theron (Dec 10, 2026 ~07:31 CST): the big yellow bar (FM
    // station, anchor -200 kHz) could never be tuned to — every tap
    // dropped the 250 kHz grid anchor a block and the station jumped
    // 250 kHz further left. The anchor is now frozen for the session
    // and only re-anchors when the centre goes more than half a span
    // away, so tapping any station tunes to it and it stays there.
    check("reanchor: same centre -> false", !DemoIqSource.shouldReanchor(121500000L, 121500000L, 1024000L))
    check("reanchor: 200 kHz away (Narrow) -> false", !DemoIqSource.shouldReanchor(121500000L, 121300000L, 1024000L))
    check("reanchor: 250 kHz away (Narrow) -> false", !DemoIqSource.shouldReanchor(121500000L, 121750000L, 1024000L))
    check("reanchor: 1 MHz away (Narrow) -> true", DemoIqSource.shouldReanchor(121500000L, 122500000L, 1024000L))
    check("reanchor: 1 MHz away (Wide) -> false", !DemoIqSource.shouldReanchor(121500000L, 122500000L, 2400000L))
    check("reanchor: 1.3 MHz away (Wide) -> true", DemoIqSource.shouldReanchor(121500000L, 122800000L, 2400000L))
    val dsrc = DemoIqSource(1_024_000, 121_500_000L)
    val da1 = dsrc.anchorFor(121_500_000L, 1_024_000)
    check("freeze: first anchor is the grid point", da1 == 121_500_000L, da1.toString())
    check("freeze: FM station at anchor -200 kHz", DemoIqSource.stationHzForAnchor(da1, DemoIqSource.FM_OFFSET_HZ) == 121_300_000L)
    // Tap the FM station: centre moves to 121.3 MHz — the anchor
    // must NOT move, so the station stays at 121.3 MHz.
    val da2 = dsrc.anchorFor(121_300_000L, 1_024_000)
    check("freeze: tapping the FM station does not move the anchor", da2 == 121_500_000L, da2.toString())
    check("freeze: FM station still at 121.3 MHz after the retune", DemoIqSource.stationHzForAnchor(da2, DemoIqSource.FM_OFFSET_HZ) == 121_300_000L)
    val da3 = dsrc.anchorFor(121_300_000L, 1_024_000)
    check("freeze: repeated taps converge", da3 == 121_500_000L, da3.toString())
    check("freeze: AM station still at 121.65 MHz", DemoIqSource.stationHzForAnchor(da2, DemoIqSource.AM_OFFSET_HZ) == 121_650_000L)
    check("freeze: tone still at 121.54 MHz", DemoIqSource.stationHzForAnchor(da2, DemoIqSource.TONE_OFFSET_HZ) == 121_540_000L)
    check("freeze: crossing a grid block does not move the anchor", dsrc.anchorFor(121_750_000L, 1_024_000) == 121_500_000L)
    check("freeze: far retune re-anchors", dsrc.anchorFor(122_500_000L, 1_024_000) == 122_500_000L)
    val dsrcW = DemoIqSource(2_400_000, 121_500_000L)
    dsrcW.anchorFor(121_500_000L, 2_400_000)
    check("freeze: wide span keeps the anchor 1 MHz away", dsrcW.anchorFor(122_500_000L, 2_400_000) == 121_500_000L)

    println()
    if (failures == 0) {
        println("ALL TESTS PASSED")
    } else {
        println("$failures TEST(S) FAILED")
    }
    kotlin.system.exitProcess(if (failures == 0) 0 else 1)
}
