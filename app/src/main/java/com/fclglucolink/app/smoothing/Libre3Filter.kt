package com.fclglucolink.app.smoothing

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sqrt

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
 *
 * RONDE 294 (op verzoek — "ik vraag me af of de filtering niet iets beter uitgewerkt kan worden...
 * een soort van zelflerend filter die op basis van de ruis van het afgelopen uur zijn eigen
 * sterkte bijstelt, binnen bepaalde marges... en dan kan mogelijk de in- en uitloop filtering weg
 * uit de instellingen") — deze drie waarden zijn niet langer de daadwerkelijke alpha/lead/max-lead
 * die het filter gebruikt, maar het MIDDEN van een band van 3 buur-ankers in [FILTER_ANCHORS]
 * hieronder (zie [centerAnchorIndex] en [Libre3Filter.computeAnchor]). De knop blijft dus bestaan
 * en blijft een duidelijk, constant verschil geven t.o.v. de andere twee knoppen (zie dat bestand's
 * kdoc bij [Libre3Filter.computeAnchor] voor de wiskundige garantie), maar het filter schuift er
 * ZELF binnen die band in rond, op basis van gemeten ruis — zie [Libre3Filter]'s eigen kdoc.
 */
enum class Libre3FilterStrength(
    /** RONDE 294 — index in [FILTER_ANCHORS] (0=losst/ULTRA_WEAK .. 4=strakst/ULTRA_STRONG) die
     *  deze knop als MIDDEN van zijn band gebruikt. Vervangt de vroegere eigen alpha/lead/
     *  maxLead-velden op deze enum zelf — die zijn nu verzameld in [FILTER_ANCHORS]. */
    val centerAnchorIndex: Int,
    val displayLabel: String
) {
    WEAK(1, "Weak"),
    MEDIUM(2, "Medium"),
    STRONG(3, "Strong")
}

/** RONDE 294 — alpha/leadMinutes/maxLeadMgdl van één punt op de glijdende schaal. */
private data class FilterAnchor(val alpha: Double, val leadMinutes: Double, val maxLeadMgdl: Double)

/**
 * RONDE 294 — vijf ankers op een rij, van losst (0) naar strakst (4). Ankers 1-3 zijn woordelijk
 * de oude, vaste WEAK/MEDIUM/STRONG-waarden uit RONDE 290 (ongewijzigd, zodat een gebruiker die nu
 * bij "gemiddelde" ruis zit precies hetzelfde gedrag ziet als vóór deze ronde). Anker 0
 * (ULTRA_WEAK) en anker 4 (ULTRA_STRONG) zijn NIEUW — één stap verder in dezelfde richting, met
 * dezelfde soort sprongen als tussen de bestaande drie. ULTRA_STRONG (alpha 0,15, geen lead) is
 * bewust hetzelfde getal als de oude, in RONDE 284 AFGESCHAFTE vaste STRONG-stand — die bleek toen
 * te traag als PERMANENTE instelling, maar hier wordt dit punt alleen tijdens een kort, écht
 * ruizig moment bereikt en laat vanzelf weer los zodra het rustiger wordt, dus dezelfde getallen
 * in een andere context (zie het gesprek bij deze ronde voor de volledige afweging).
 */
private val FILTER_ANCHORS = listOf(
    FilterAnchor(0.55, 2.0, 27.0),  // 0: ULTRA_WEAK
    FilterAnchor(0.45, 1.5, 22.0),  // 1: WEAK
    FilterAnchor(0.35, 1.0, 18.0),  // 2: MEDIUM
    FilterAnchor(0.25, 0.5, 12.0),  // 3: STRONG
    FilterAnchor(0.15, 0.0, 7.0)    // 4: ULTRA_STRONG
)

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
 * (`libre3HandleFiveMinuteSnapshot` in BleConnectionService.kt) is read straight from this filter's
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
 * RONDE 294 (op verzoek — "een soort van zelflerend filter die op basis van de ruis van het
 * afgelopen uur zijn eigen sterkte bijstelt") — toegevoegd BOVENOP het bovenstaande, als een derde
 * stap die plaatsvindt vóórdat stap 1/2 draaien:
 *  3. Ruis-gestuurde sterkte: in plaats van een vaste alpha/lead/maxLead per gekozen knop
 *     ([Libre3FilterStrength]) schat deze klasse zelf, uit de ruwe 1-minuutwaarden van het
 *     afgelopen uur, hoe ruizig de sensor OP DIT MOMENT is (zie [estimateNoiseMgdl] — dezelfde
 *     mediaan-van-absolute-tweede-verschillen-methode als `KalmanSmoother.kt`'s RONDE-239-
 *     ruispoort, maar met drempels/venster die passen bij 1-minuutdata i.p.v. 5-minutendata) en
 *     kiest daarmee een continu punt tussen twee buur-ankers in [FILTER_ANCHORS] (zie
 *     [computeAnchor]) — NOOIT een sprong tussen vaste standen, altijd een vloeiende interpolatie.
 *     Dit vervangt VOLLEDIG de oude, vaste-tijdschema-gebaseerde inloop-/uitloopdemping (die had
 *     — anders dan het algemene filter — geen eigen ruispoort, dempte dus een kraakheldere sensor
 *     net zo hard als een ruizige, en reageerde niet op ruis die MIDDEN in de looptijd optreedt).
 *     Een net gestarte sensor zonder genoeg geschiedenis (eerste ~10 minuten) kan nog geen ruis
 *     meten — valt dan terug op het strakke eind van de band (voorzichtig totdat er genoeg data
 *     is), zie [estimateNoiseMgdl]'s `null`-geval in [computeAnchor].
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
        val slopeMgdlPerMin: Double,
        /** RONDE 294 — gemeten ruis (robuuste sd, mg/dL) over het afgelopen uur; `NaN` = nog te
         *  weinig geschiedenis (het filter valt dan terug op het strakke eind van de band, zie
         *  klasse-kdoc). Alleen voor diagnose/logging, stuurt zelf niets buiten deze klasse aan. */
        val noiseMgdl: Double = Double.NaN
    )

    private var level: Double? = null
    private var lastTimestampMs: Long = 0L
    private val history = ArrayDeque<Pair<Long, Double>>()

    // RONDE 294 — ruwe (ongefilterde) 1-minuutwaarden van het afgelopen uur, voor [estimateNoiseMgdl].
    // Los van [history] hierboven (die houdt de GEGLADSTREKEN waarde bij, en maar 6 minuten, voor de
    // helling-berekening) — ruis moet op de RUWE meting gemeten worden, over een veel langer venster.
    private val rawHistory = ArrayDeque<Pair<Long, Double>>()

    /** Forget everything. Call this when a new physical sensor starts. */
    fun reset() {
        level = null
        lastTimestampMs = 0L
        history.clear()
        rawHistory.clear()
    }

    /**
     * @param strength de gekozen knop (RONDE 294: nu het MIDDEN van een band, zie klasse-/enum-
     *   kdoc) — de daadwerkelijke alpha/lead/maxLead voor déze meting wordt hieronder bepaald door
     *   [computeAnchor], op basis van de zojuist gemeten ruis.
     */
    fun filter(
        rawMgdl: Double,
        timestampMs: Long,
        strength: Libre3FilterStrength
    ): Output {
        rawHistory.addLast(timestampMs to rawMgdl)
        while (rawHistory.isNotEmpty() && timestampMs - rawHistory.first().first > NOISE_WINDOW_MS) {
            rawHistory.removeFirst()
        }
        val noiseMgdl = estimateNoiseMgdl()
        val anchor = computeAnchor(strength, noiseMgdl)

        val previous = level
        // A reading that is not newer than the last one (backfill, double delivery) does not
        // change the state. It is returned as it is.
        if (previous != null && timestampMs <= lastTimestampMs) {
            return Output(rawMgdl, rawMgdl, 0.0, noiseMgdl)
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
            val effectiveAlpha = lerp(anchor.alpha * FALL_ALPHA_SCALE, anchor.alpha, fallFactor).coerceIn(MIN_ALPHA, 1.0)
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
        val lead = (anchor.leadMinutes * slope.coerceAtLeast(0.0)).coerceIn(0.0, anchor.maxLeadMgdl) * leadFallFactor
        return Output(newLevel + lead, newLevel, slope, noiseMgdl)
    }

    /**
     * RONDE 294 — schat de ruis (robuuste sd, mg/dL) uit de ruwe metingen van het afgelopen uur:
     * de mediaan van de absolute tweede verschillen (robuust tegen echte stijgingen/dalingen en
     * losse uitschieters — zelfde methode als `KalmanSmoother.kt`'s RONDE-239-ruispoort
     * (`estimateNoiseMgdl()` daar), maar hier met een gat-tolerantie rond 1 minuut i.p.v. 5
     * minuten, passend bij Libre3's eigen 1-minuuttakt). `NaN` bij te weinig bruikbare drietallen
     * (nieuwe sensor, of veel gaten in het afgelopen uur).
     */
    private fun estimateNoiseMgdl(): Double {
        val w = rawHistory
        if (w.size < NOISE_MIN_TRIPLES + 2) return Double.NaN
        val list = w.toList()
        val diffs = ArrayList<Double>()
        for (i in 0 until list.size - 2) {
            val gap1 = list[i + 1].first - list[i].first
            val gap2 = list[i + 2].first - list[i + 1].first
            if (abs(gap1 - 60_000L) < 15_000L && abs(gap2 - 60_000L) < 15_000L) {
                diffs.add(abs(list[i].second - 2.0 * list[i + 1].second + list[i + 2].second))
            }
        }
        if (diffs.size < NOISE_MIN_TRIPLES) return Double.NaN
        diffs.sort()
        val median = diffs[diffs.size / 2]
        return 1.4826 * median / sqrt(6.0)
    }

    /**
     * RONDE 294 — vertaalt [noiseMgdl] (of `NaN`, nog te weinig geschiedenis) naar een continu punt
     * tussen twee buur-ankers in [FILTER_ANCHORS], gecentreerd op [strength]'s eigen anker (zie de
     * enum-kdoc). Ruis op of onder [NOISE_GATE_LOW_MGDL] geeft het losse randje van de band (anker
     * `centerAnchorIndex - 1`), ruis op of boven [NOISE_GATE_HIGH_MGDL] het strakke randje (anker
     * `centerAnchorIndex + 1`), daartussen vloeiend geïnterpoleerd — nooit een sprong.
     *
     * Wiskundige garantie (zie het gesprek bij deze ronde voor de volledige uitleg): omdat alle
     * drie de banden even breed zijn en telkens één anker verschoven t.o.v. elkaar, geldt op ELK
     * ruisniveau `positie(WEAK) = positie(MEDIUM) - 1 = positie(STRONG) - 2` — de drie knoppen
     * blijven dus altijd precies één ankerstap uit elkaar liggen, ongeacht hoe rustig of ruizig het
     * is. Wat de ruis verandert is alleen waar dat hele drietal samen op de schaal zit.
     *
     * `NaN` (nog geen betrouwbare schatting, bv. een net gestarte sensor) wordt behandeld als
     * "veronderstel voorzichtig ruizig" (score 1.0, het strakke randje) totdat er genoeg
     * geschiedenis is — zie klasse-kdoc.
     */
    private fun computeAnchor(strength: Libre3FilterStrength, noiseMgdl: Double): FilterAnchor {
        val score = if (noiseMgdl.isNaN()) {
            1.0
        } else {
            ((noiseMgdl - NOISE_GATE_LOW_MGDL) / (NOISE_GATE_HIGH_MGDL - NOISE_GATE_LOW_MGDL)).coerceIn(0.0, 1.0)
        }
        val position = strength.centerAnchorIndex + (2.0 * score - 1.0)
        val lo = floor(position).toInt().coerceIn(0, FILTER_ANCHORS.size - 1)
        val hi = (lo + 1).coerceAtMost(FILTER_ANCHORS.size - 1)
        val frac = (position - lo).coerceIn(0.0, 1.0)
        val a = FILTER_ANCHORS[lo]
        val b = FILTER_ANCHORS[hi]
        return FilterAnchor(
            alpha = lerp(a.alpha, b.alpha, frac),
            leadMinutes = lerp(a.leadMinutes, b.leadMinutes, frac),
            maxLeadMgdl = lerp(a.maxLeadMgdl, b.maxLeadMgdl, frac)
        )
    }

    companion object {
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

        // RONDE 294 — ruisschatting (zie [estimateNoiseMgdl]/[computeAnchor]): venster, minimum
        // aantal bruikbare drietallen, en de twee drempels (mg/dL) die de band bepalen. Uit een
        // analyse van 14 dagen eigen FSL3-data (deze mediaan-methode, 1-minuuttakt): de gemeten
        // ruis-sd lag vrijwel altijd tussen 0,0 en 1,2 mg/dL, met een duidelijk dag/nacht-patroon
        // ('s nachts doorgaans 0,0-0,2, rond etenstijd/avond regelmatig 0,6-1,2) — de onderstaande
        // drempels dekken die hele spreiding.
        private const val NOISE_WINDOW_MS = 60 * 60_000L
        private const val NOISE_MIN_TRIPLES = 8
        private const val NOISE_GATE_LOW_MGDL = 0.3
        private const val NOISE_GATE_HIGH_MGDL = 0.9

        private fun smooth01(x: Double, loEdge: Double, hiEdge: Double): Double =
            ((x - loEdge) / (hiEdge - loEdge)).coerceIn(0.0, 1.0)

        private fun lerp(a: Double, b: Double, t: Double): Double = a + (b - a) * t
    }
}
