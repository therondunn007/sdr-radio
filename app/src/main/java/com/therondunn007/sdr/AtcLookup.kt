package com.therondunn007.sdr

/**
 * Top-level alias so call sites can write `AtcEstimate` instead of
 * `AtcLookup.AtcEstimate` (MainActivity uses the short form).
 */
typealias AtcEstimate = AtcLookup.AtcEstimate

/**
 * Estimated ATC frequency for an aircraft, from its position + altitude.
 *
 * BUNDLED DATABASE — no network. All frequencies are real published
 * values; where a value was uncertain it was left out rather than
 * guessed. Sources: FAA NASR / NFDC and AirNav (FAA data effective
 * 22 Jan 2026, and FAA cycles 29 Oct / 26 Nov 2026 where noted);
 * ARTCC sector frequencies from RadioReference / LiveATC listings and
 * VATSIM ARTCC SOPs, which mirror FAA sector data (vZJX SOP v1.4 eff.
 * 22 Jan 2026; vZDC order eff. 3 Jun 2026). Airport coordinates are
 * FAA airport reference points (AirNav/NFDC); a few are street-level
 * geocodes within ~1-2 nm of the ARP, which is immaterial at the
 * 10/40 nm radii used here.
 *
 * This is an ESTIMATE, always labelled as one wherever it is shown:
 * the aircraft does not broadcast its frequency, sectors split and
 * combine, and handoffs happen constantly. [DATA_AS_OF] is shown with
 * every estimate. When no entry covers the position, [estimate]
 * returns null — it never invents a frequency.
 *
 * Logic:
 *  - below 10,000 ft and within 40 nm of a listed airport: that
 *    airport's Approach (or Tower when below 3,000 ft and within
 *    10 nm); Departure when listed and no Approach is published.
 *  - otherwise (or when no airport is near): the ARTCC whose rough
 *    bounding box contains the position. At/above FL340 the
 *    ultra-high sector frequency is used where one is bundled,
 *    otherwise the high-sector frequency.
 *  - outside every box: null.
 *
 * Known limits of the rough boxes (documented, not hidden): the boxes
 * are rectangles, so boundary areas are approximate. Jackson MS
 * (JAN) sits in Memphis Center (ZME) airspace, which is not bundled,
 * so en-route aircraft there return null rather than a wrong Center.
 * Huntsville AL falls in the Atlanta Center box here although it is
 * really Memphis Center airspace. ZJX is modelled with two rectangles
 * (a coastal strip and a panhandle/south-Georgia block) so that
 * Montgomery AL correctly falls to Atlanta Center while Dothan AL and
 * the Florida panhandle stay with Jacksonville Center.
 */
object AtcLookup {

    /** Snapshot date of the bundled frequency data. Shown with estimates. */
    const val DATA_AS_OF = "Dec 2026"

    data class AtcEstimate(
        val freqHz: Long,
        val facility: String, // e.g. "Jacksonville Center", "Panama City Approach"
        val kind: String // "Center", "Approach", "Departure" or "Tower"
    )

    private data class Airport(
        val code: String,
        val name: String, // display name used in the facility string
        val lat: Double,
        val lon: Double,
        val towerHz: Long?,
        val approachHz: Long?,
        val departureHz: Long?
    )

    private data class CenterBox(
        val name: String,
        val latMin: Double,
        val latMax: Double,
        val lonMin: Double,
        val lonMax: Double,
        val hiHz: Long, // representative high-altitude sector frequency
        val uhHz: Long? // representative ultra-high (>= FL340) sector, if known
    )

    // Frequencies in Hz. Tower/approach/departure per FAA NASR / AirNav.
    // Where an airport publishes several approach sectors, the primary /
    // initial one is bundled and the rest are noted in the comment.
    private val AIRPORTS = listOf(
        Airport("ECP", "Panama City", 30.35824, -85.79560, 118950000L, 125200000L, null), // Tyndall Apch 125.2 (above 5000 ft); JAX Ctr 120.825 when closed
        Airport("TLH", "Tallahassee", 30.39675, -84.35087, 118700000L, 128700000L, null), // Apch also 135.8 (001-180)
        Airport("VPS", "Eglin / Destin-Fort Walton", 30.48322, -86.52604, 118200000L, 125100000L, null), // Apch also 132.1 (090-270)
        Airport("PNS", "Pensacola", 30.4734, -87.1866, 119900000L, 118600000L, 125350000L), // Apch also 119.0 (340-159)
        Airport("MOB", "Mobile", 30.67345, -88.25134, 118300000L, 118500000L, null), // Apch also 121.0 (140-319)
        Airport("JAX", "Jacksonville", 30.49183, -81.67632, 118300000L, 119000000L, null), // Apch also 121.3 / 124.9 / 127.0
        Airport("ATL", "Atlanta", 33.64211, -84.42126, 119100000L, 128000000L, 121225000L), // Apch also 127.9; Dep also 125.65 / 133.475
        Airport("MGM", "Montgomery", 32.30476, -86.39055, 119700000L, 124000000L, null),
        Airport("BHM", "Birmingham", 33.564, -86.752, 119900000L, 123800000L, null), // Twr primary 119.9 (118.25 secondary); Apch also 127.675
        Airport("TPA", "Tampa", 27.97716, -82.53327, 119050000L, 118150000L, null), // Twr also 119.5; Apch also 118.5 / 134.25
        Airport("MCO", "Orlando", 28.42721, -81.30803, 118450000L, 119400000L, null), // Twr also 124.3; Apch also 120.15 / 124.8 / 135.3
        Airport("DAB", "Daytona Beach", 29.1851, -81.06028, 120700000L, 118850000L, null), // Twr also 118.1; Apch also 125.8 / 125.35
        Airport("SAV", "Savannah", 32.13449, -81.21439, 125975000L, 118400000L, null), // Apch also 120.4 / 125.3
        Airport("CHA", "Chattanooga", 35.03769, -85.19629, 118300000L, 125100000L, null), // FAA NASR Apch 125.1 (OurAirports lists 119.2/122.5 — FAA wins)
        Airport("HSV", "Huntsville", 34.63720, -86.77505, 127600000L, 118050000L, null), // Apch also 125.6 (005-184)
        Airport("GPT", "Gulfport-Biloxi", 30.407, -89.070, 123700000L, 124600000L, null), // Apch also 127.5 (310-129)
        Airport("MSY", "New Orleans", 29.993, -90.259, 119500000L, 125500000L, null), // Apch also 133.15 (East)
        Airport("BTR", "Baton Rouge", 30.533, -91.151, 118450000L, 120300000L, null), // Apch also 133.225 (East)
        Airport("DTS", "Destin Executive", 30.388, -86.46512, 118450000L, 132100000L, null), // Apch is Eglin 132.1
        Airport("DHN", "Dothan", 31.3129, -85.44905, 118400000L, 125400000L, null), // Apch is Cairns 125.4
        Airport("CSG", "Columbus", 32.516, -84.939, 120100000L, 125500000L, null), // Apch is Atlanta 125.5 (126.55 above 7000 ft)
        Airport("MCN", "Macon", 32.692, -83.650, 128200000L, 124200000L, null), // Apch is Atlanta 124.2
        Airport("CHS", "Charleston", 32.8843, -80.03662, 126000000L, 120700000L, null), // FAA NASR Oct 2026 Twr 126.0 (older 118.3 listings are stale); Apch also 121.275
        Airport("MYR", "Myrtle Beach", 33.679741, -78.928321, 128450000L, 119200000L, null), // Apch also 127.4 (171-321)
        Airport("ILM", "Wilmington", 34.27115, -77.90289, 119900000L, 118250000L, null), // Apch also 135.75 (344-163)
        Airport("GSO", "Greensboro", 36.1037, -79.94274, 119100000L, 124350000L, null), // NFDC Apch 124.35/126.6 (OurAirports lists 118.5 — NFDC wins)
        Airport("CLT", "Charlotte", 35.213, -80.951, 118100000L, 120050000L, null), // Apch also 128.325
        Airport("SRQ", "Sarasota", 27.395, -82.554, 120100000L, 119650000L, null), // Apch is Tampa 119.65 (124.95 secondary)
        Airport("RSW", "Fort Myers", 26.52292, -81.75293, 128750000L, 119750000L, null), // Apch also 124.125 / 126.8 / 127.05 / 134.425
        Airport("PIE", "St Pete-Clearwater", 27.9086336, -82.68651, 118300000L, 125300000L, null), // Twr also 128.4; Apch is Tampa 125.3
        Airport("ORL", "Orlando Executive", 28.55121, -81.3371, 118700000L, 119400000L, null), // Apch is Orlando 119.4 (124.8 also)
        Airport("JAN", "Jackson", 32.311, -90.076, 120900000L, 123900000L, null) // Apch also 125.25 (153-332)
    )

    // ARTCC boxes are rough rectangles (see class doc). Checked in this
    // order; earlier boxes win where they overlap. Frequencies are
    // representative high / ultra-high sectors (VHF only).
    private val CENTERS = listOf(
        // ZMA Miami — south Florida. Avon High 64 126.525; APOLO UH 17 128.65.
        CenterBox("Miami Center", 24.0, 27.6, -82.8, -79.5, 126525000L, 128650000L),
        // ZJX Jacksonville — coastal strip (FL + coastal GA/SC).
        // Mayo High 16 125.175; Ozark UH 32 120.325.
        CenterBox("Jacksonville Center", 27.6, 33.0, -83.0, -79.0, 125175000L, 120325000L),
        // ZJX Jacksonville — panhandle + south Georgia block.
        CenterBox("Jacksonville Center", 27.6, 32.0, -87.5, -83.0, 125175000L, 120325000L),
        // ZTL Atlanta — GA/AL/SC upstate. Macon High 22 119.375;
        // Gunter UH 02 126.825.
        CenterBox("Atlanta Center", 31.5, 36.5, -88.0, -80.0, 119375000L, 126825000L),
        // ZHU Houston — LA / MS Gulf coast. Mobile Hi 63 125.775;
        // Hattiesburg UH 37 126.875.
        CenterBox("Houston Center", 27.0, 31.5, -94.5, -87.5, 125775000L, 126875000L),
        // ZDC Washington — NC/SC coast + VA. Wilmington High 35 124.025;
        // Shenandoah Super-High 72 127.925.
        CenterBox("Washington Center", 33.0, 39.5, -80.5, -75.0, 124025000L, 127925000L)
    )

    fun estimate(lat: Double, lon: Double, altFt: Int?): AtcEstimate? {
        // Low aircraft near an airport: terminal frequency.
        if (altFt != null && altFt < 10_000) {
            var best: Airport? = null
            var bestDist = Double.MAX_VALUE
            for (ap in AIRPORTS) {
                val d = haversineNm(lat, lon, ap.lat, ap.lon)
                if (d < bestDist) {
                    bestDist = d
                    best = ap
                }
            }
            val ap = best
            if (ap != null && bestDist <= 40.0) {
                if (altFt < 3_000 && bestDist <= 10.0 && ap.towerHz != null) {
                    return AtcEstimate(ap.towerHz, "${ap.name} Tower", "Tower")
                }
                ap.approachHz?.let {
                    return AtcEstimate(it, "${ap.name} Approach", "Approach")
                }
                ap.departureHz?.let {
                    return AtcEstimate(it, "${ap.name} Departure", "Departure")
                }
                ap.towerHz?.let {
                    return AtcEstimate(it, "${ap.name} Tower", "Tower")
                }
                // Airport near but no usable terminal frequency: fall
                // through to the Center lookup below.
            }
        }
        // En-route (or no airport near): ARTCC box lookup.
        for (box in CENTERS) {
            if (lat >= box.latMin && lat <= box.latMax &&
                lon >= box.lonMin && lon <= box.lonMax
            ) {
                val hz = if (altFt != null && altFt >= 34_000 && box.uhHz != null) {
                    box.uhHz
                } else {
                    box.hiHz
                }
                return AtcEstimate(hz, box.name, "Center")
            }
        }
        return null
    }

    /**
     * v1.4: the facility kind ("Tower"/"Approach"/"Departure"/"Center")
     * for a tuned frequency, from the bundled airport + ARTCC tables.
     * Exact match on the published frequencies only. Returns null when
     * the frequency is not a bundled facility frequency, or when it is
     * one kind at some airports and a different kind at others (e.g.
     * 120.700 MHz is Daytona Tower and Charleston Approach) — the app
     * never guesses a facility it cannot pin down. A frequency shared
     * by several airports of the SAME kind (e.g. 118.300 MHz, Tower at
     * four airports) still returns that kind.
     */
    fun kindForFrequencyHz(freqHz: Long): String? {
        val kinds = HashSet<String>()
        for (ap in AIRPORTS) {
            if (ap.towerHz == freqHz) kinds.add("Tower")
            if (ap.approachHz == freqHz) kinds.add("Approach")
            if (ap.departureHz == freqHz) kinds.add("Departure")
        }
        for (box in CENTERS) {
            if (box.hiHz == freqHz || box.uhHz == freqHz) kinds.add("Center")
        }
        return if (kinds.size == 1) kinds.single() else null
    }

    /**
     * v1.4: the airport code (e.g. "ECP") whose tower/approach/
     * departure frequency matches [freqHz], for the LiveATC link
     * button. Returns null when no airport matches, when several do
     * (a frequency shared across airports), or when the match is an
     * ARTCC sector rather than an airport.
     */
    fun airportCodeForFrequencyHz(freqHz: Long): String? {
        val codes = HashSet<String>()
        for (ap in AIRPORTS) {
            if (ap.towerHz == freqHz || ap.approachHz == freqHz ||
                ap.departureHz == freqHz
            ) {
                codes.add(ap.code)
            }
        }
        return if (codes.size == 1) codes.single() else null
    }

    private fun haversineNm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val earthRadiusNm = 3440.065
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = kotlin.math.sin(dLat / 2) * kotlin.math.sin(dLat / 2) +
            kotlin.math.cos(Math.toRadians(lat1)) * kotlin.math.cos(Math.toRadians(lat2)) *
            kotlin.math.sin(dLon / 2) * kotlin.math.sin(dLon / 2)
        return 2.0 * earthRadiusNm * Math.asin(minOf(1.0, kotlin.math.sqrt(a)))
    }
}
