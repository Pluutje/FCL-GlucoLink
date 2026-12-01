package com.fclglucolink.app.smoothing

import kotlin.math.pow

/**
 * RONDE 283 (op verzoek: "ipv de schuiven er een 3 knoppen systeem moet komen met weak/medium/
 * strong") — vervangt de drie losse sliders (alpha/lead/max-lead) op de FSL3-kaart
 * (Libre3SettingsCard.kt). Zelfde naamgeving/richting als [SmoothingStrength] hiernaast: WEAK =
 * bijna geen filtering (hoge alpha = weinig gladstrijken, plus de meeste lead), STRONG = de
 * sterkste filtering (lage alpha = veel gladstrijken, geen lead) — dus precies tegenovergesteld
 * aan hoe de vorige sliders stonden (lage alpha was daar "rustig", nu heet dat "Strong").
 *
 * RONDE 284 (op verzoek, na een dag live-gebruik op WEAK: "mijn gevoel zegt dat deze instellingen
 * beter bij medium zouden passen... alles 1 stap opschuiven naar beneden") — alle drie de niveaus
 * een stap opgeschoven: de oude WEAK is nu MEDIUM, de oude MEDIUM is nu STRONG, en er is een
 * NIEUWE, nog agressievere WEAK bijgekomen. De oude STRONG (alpha 0,15/geen lead) verviel daarmee
 * — bleek in de praktijk te traag, zie de live-melding hierboven.
 */
enum class Libre3FilterStrength(
    val alpha: Double,
    val leadMinutes: Double,
    val maxLeadMgdl: Double,
    val displayLabel: String
) {
    // RONDE 290 (op verzoek: "ik denk echter wel dat de lead en de max voorsprong iets minder
    // agressief kan") — lead/max-voorsprong ~25-30% teruggebracht bij alle drie de standen, alpha
    // ongewijzigd. Was WEAK(0.45, 2.0, 29.0)/MEDIUM(0.35, 1.5, 22.0)/STRONG(0.25, 1.0, 15.0).
    WEAK(0.45, 1.5, 22.0, "Weak"),
    MEDIUM(0.35, 1.0, 18.0, "Medium"),
    STRONG(0.25, 0.5, 12.0, "Strong")
}

/**
 * RONDE 260 (TEST) — filter for the 1-minute readings of the Libre 3 (via JugglucoNG).
 *
 * It is a causal filter: it only uses readings from the past. It has two steps:
 *  1. Smoothing: an exponential average. [alpha] is the weight of a new reading per minute
 *     (0.7 = follow the sensor closely, 0.3 = smooth a lot). It is time-based, so a reading that
 *     comes 2 minutes after the last one counts as two steps.
 *  2. Lead: the value is moved forward by [leadMinutes] minutes along the slope of the smoothed
 *     curve (the slope over about 3 minutes). The move is never more than [maxLeadMgdl]. This gives
 *     a rise a little earlier, at the price of a larger overshoot near a peak — only on a rise.
 *
 * RONDE 284/285 — this filter's output is NOT purely cosmetic: when this slot is the chosen
 * "Send BG to AAPS from" slot (SettingsScreen.kt), the 5-minute snapshot forwarded to AAPS/FCLvNext
 * (`aapsForwardLoopForLibre3` in BleConnectionService.kt) is read straight from this filter's
 * stored output. So a dosing-adjacent rule applies: no hard step in the output (CLAUDE.md's
 * "gradual transitions" rule). [fallFactor] (0 = clearly falling, 1 = clearly rising, both in
 * [filter]) replaced two earlier hard on/off switches with one shared, smooth ramp:
 *  - RONDE 284 originally made the lead a hard `if (slope > 0) ... else 0.0` — a 0.01 mg/dL wobble
 *    right at slope=0 could flip it between full lead and none on consecutive readings. Now it
 *    fades out over [FALL_RAMP_HALF_WIDTH_MGDL] around zero instead.
 *  - RONDE 285 (op verzoek: "ik wil de daling zwaarder dempen zonder knop" — no extra setting,
 *    always on) — [alpha] itself is scaled down by [FALL_ALPHA_SCALE] while clearly falling, fading
 *    smoothly back to the full, chosen [alpha] while clearly rising, through the same ramp. Safe for
 *    dosing: FCLvNext never doses on a fall, so slowing it down further there costs nothing — and,
 *    checked with a simulation (V-shaped dip-and-rebound, incl. a deep/long "compression low"-like
 *    one), damping the fall more does NOT create a bigger delta on the rebound that follows — the
 *    filtered value has LESS distance left to make up at that point, not more, so if anything the
 *    rebound delta is slightly smaller, never bigger.
 *
 * The numbers come from the offline analysis in `tools/libre3_filter_analyse.py`
 * (RONDE 260 chose alpha 0.7 and lead 2 minutes for speed. RONDE 261 changed the defaults to alpha 0.15
 * and no lead, because that choice was 3 times less calm than the Dexcom G6). They are still a test.
 * The raw 1-minute data is always kept (`libre3_minuut_*.csv` and the raw value in the database),
 * so another filter can be tried on the same data later.
 *
 * Not thread safe: use one instance per slot, from one coroutine.
 */
class Libre3Filter {

    data class Output(
        /** The value to show and store: smoothed level plus the lead. */
        val glucoseMgdl: Double,
        /** The smoothed level, without the lead. */
        val levelMgdl: Double,
        /** Slope of the smoothed level in mg/dL per minute (0 while there is not enough history). */
        val slopeMgdlPerMin: Double
    )

    private var level: Double? = null
    private var lastTimestampMs: Long = 0L
    private val history = ArrayDeque<Pair<Long, Double>>()

    /** Forget everything. Call this when a new physical sensor starts. */
    fun reset() {
        level = null
        lastTimestampMs = 0L
        history.clear()
    }

    /**
     * @param alpha weight of a new reading per minute, 0.05..1.0 — the full value used while
     *   clearly rising; scaled down by [FALL_ALPHA_SCALE] while clearly falling (see class kdoc).
     * @param leadMinutes how far to move the value forward, 0 = no lead.
     * @param maxLeadMgdl the largest forward move in mg/dL (only applied on a rise, see class kdoc).
     */
    fun filter(
        rawMgdl: Double,
        timestampMs: Long,
        alpha: Double,
        leadMinutes: Double,
        maxLeadMgdl: Double
    ): Output {
        val previous = level
        // A reading that is not newer than the last one (backfill, double delivery) does not
        // change the state. It is returned as it is.
        if (previous != null && timestampMs <= lastTimestampMs) {
            return Output(rawMgdl, rawMgdl, 0.0)
        }
        val dtMin = (timestampMs - lastTimestampMs) / 60_000.0
        val newLevel = if (previous == null || dtMin > MAX_GAP_MINUTES) {
            // First reading, or a long gap: start again at the raw value.
            history.clear()
            rawMgdl
        } else {
            // RONDE 285 — fallFactor (0 = clearly falling, 1 = clearly rising) from how far the
            // raw reading sits below/above the CURRENT level — known before this step's update,
            // so it can gate the alpha used for that same update (slope below is only known
            // afterwards, so it can't gate this; see class kdoc for why that's fine for lead).
            val fallFactor = smooth01(rawMgdl - previous, -FALL_RAMP_HALF_WIDTH_MGDL, FALL_RAMP_HALF_WIDTH_MGDL)
            val effectiveAlpha = lerp(alpha * FALL_ALPHA_SCALE, alpha, fallFactor).coerceIn(MIN_ALPHA, 1.0)
            val k = 1.0 - (1.0 - effectiveAlpha).pow(dtMin)
            previous + k * (rawMgdl - previous)
        }
        level = newLevel
        lastTimestampMs = timestampMs
        history.addLast(timestampMs to newLevel)
        while (history.isNotEmpty() && timestampMs - history.first().first > HISTORY_MS) history.removeFirst()

        // Slope: smoothed level now minus the level about 3 minutes ago.
        var slope = 0.0
        val reference = history.lastOrNull { timestampMs - it.first >= SLOPE_MIN_AGE_MS }
        if (reference != null) {
            slope = (newLevel - reference.second) / ((timestampMs - reference.first) / 60_000.0)
        }
        // RONDE 285 — same smooth ramp as above (raw vs. the just-updated level), reused instead of
        // a second, separate hard cutoff: lead fades out over the same band instead of switching
        // off instantly at slope=0.
        val leadFallFactor = smooth01(rawMgdl - newLevel, -FALL_RAMP_HALF_WIDTH_MGDL, FALL_RAMP_HALF_WIDTH_MGDL)
        val lead = (leadMinutes * slope.coerceAtLeast(0.0)).coerceIn(0.0, maxLeadMgdl) * leadFallFactor
        return Output(newLevel + lead, newLevel, slope)
    }

    companion object {
        // RONDE 283 — de losse DEFAULT_ALPHA/DEFAULT_LEAD_MINUTES/DEFAULT_MAX_LEAD_MGDL-constanten
        // (hier tot deze ronde) zijn vervangen door Libre3FilterStrength.MEDIUM hierboven — zelfde
        // getallen, nu onderdeel van de Weak/Medium/Strong-knoppen i.p.v. losse sliders.
        private const val MIN_ALPHA = 0.05
        private const val MAX_GAP_MINUTES = 5.0
        private const val HISTORY_MS = 6 * 60_000L
        // The slope looks back at least 2 minutes, normally about 3 (the oldest reading is at most 6 min old).
        private const val SLOPE_MIN_AGE_MS = 150_000L
        // RONDE 285/289 — how heavily a clear fall damps alpha. RONDE 289 (op verzoek, na live-
        // melding van twee nachtelijke compressie-lagen die de break-in/out-filters niet konden
        // opvangen — die kijken naar tijd-sinds-start/tot-einde, niet naar vorm, en deze sensor zat
        // op dat moment midden in haar looptijd) — verlaagd van 0.5 naar 0.3: steiler dempen maakt
        // ELKE daling vlakker (ruis, compressie-laag, of echt), zonder de stijging-kant te raken.
        // Bewust GEEN aparte "verdacht/nog-onbevestigde-dip"-gate gebouwd (zoals het algemene
        // filter die wel heeft): die onderscheidt alleen een korte (1-2 metingen) ruis-uitschieter
        // van een bevestigde trend — een compressie-laag duurt 25-35 minuten en "bevestigt"
        // zichzelf dus net als een ECHTE daling continu, puur op basis van deze ene sensor's eigen
        // metingen is dat principieel niet van elkaar te onderscheiden (alleen de two-sensor-
        // vergelijking met de Dexcom verried het). Deze blotere, symmetrische verzwaring is dus de
        // eerlijke, haalbare verbetering.
        private const val FALL_ALPHA_SCALE = 0.3
        // RONDE 285 — width (in mg/dL) of the smooth transition band around "raw equals level",
        // used for both the alpha fall-damping and the lead cutoff. Narrow enough to stay close to
        // the old hard switch's behaviour away from zero, wide enough that normal sensor noise
        // doesn't flip it on and off every reading.
        private const val FALL_RAMP_HALF_WIDTH_MGDL = 2.0

        private fun smooth01(x: Double, loEdge: Double, hiEdge: Double): Double =
            ((x - loEdge) / (hiEdge - loEdge)).coerceIn(0.0, 1.0)

        private fun lerp(a: Double, b: Double, t: Double): Double = a + (b - a) * t
    }
}
