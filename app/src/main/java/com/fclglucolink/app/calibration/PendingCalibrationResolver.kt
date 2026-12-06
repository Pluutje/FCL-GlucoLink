package com.fclglucolink.app.calibration

import com.fclglucolink.app.data.AppSettings
import com.fclglucolink.app.data.GlucoseReadingStore
import com.fclglucolink.app.sensor.SensorSlot
import com.fclglucolink.app.sensor.GlucoseReading
import com.fclglucolink.app.logging.DiagnosticFileLogger
import kotlinx.coroutines.flow.first
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * RONDE 292/293 — bepaalt WANNEER en MET WELKE meting een in [PendingCalibrationQueue] wachtende
 * vingerprik gekoppeld wordt, voor elke kant ([PendingCalibration.origin]/[PendingCalibration.other])
 * onafhankelijk — zie RONDE 293's kdoc bij [PendingCalibrationQueue] voor waarom er sinds die ronde
 * twee kanten zijn i.p.v. één.
 *
 * Koppelregel per kant (vervangt de oude "pak gewoon de meest recente meting" uit
 * `evaluateNewCalibrationEntry`, die blijft bestaan en hier hergebruikt wordt — alleen niet meer
 * met "nu" als koppelmoment, maar met het moment van de kandidaat-meting hieronder):
 *
 * 1. Niet de eerstvolgende meting an sich (die kan 0-1 minuut later zijn, te dicht op de
 *    vingerprik om het bloed-naar-sensor-tijdsverschil te dekken) — pas de eerste meting die
 *    MINSTENS 3,5 minuut na de vingerprik ligt. Komt die er met één keer te snel tussen (bv. een
 *    5-minuten-sensor net gemist), dan telt vanzelf de meting daarna (die dan vanzelf ergens
 *    tussen de 3,5 en ~8,4 minuut valt — geen aparte bovengrens nodig, dat volgt al uit de
 *    gebruikelijke 5-minuten-cadans).
 * 2. Op dat moment wordt de bestaande delta-poort ([evaluateNewCalibrationEntry]) getoetst, nu met
 *    het KANDIDAAT-moment als `now` i.p.v. het invoermoment. Haalt die het niet (BG veranderde op
 *    dat moment te snel), dan wordt er — eenmalig — nog één meting verder doorgeschoven. Faalt het
 *    dan weer, dan geeft deze KANT het op (nooit meer een waarde voor deze kant).
 * 3. Komen er binnen 15 minuten na de vingerprik geen 3 metingen binnen voor deze kant (sensor te
 *    stil/te onregelmatig om betrouwbaar te koppelen), dan geeft deze kant het sowieso op — dit is
 *    ook de harde maximale levensduur, ongeacht hoever de koppelpoging al kwam.
 *
 * Zodra de herkomst-kant ([PendingCalibration.origin]) definitief klaar is, wordt de hele
 * vingerprik afgerond: bij een geslaagde koppeling één gedeelde [CalibrationEntry] (met de andere
 * kant's waarde erbij als die inmiddels ook klaar is, anders `null` — exact zoals vóór RONDE 292/293
 * als er geen tweede sensor was); heeft de herkomst-kant het opgegeven, dan wordt de hele vingerprik
 * gedropt, ongeacht de status van de andere kant. [PendingCalibrationQueue.tryClaimIfReady] zorgt
 * dat dit precies één keer gebeurt, ook als beide kanten bijna gelijktijdig klaar worden.
 *
 * Voor de FreeStyle Libre 3 (1-minuut-stream, maar een losse 5-minuten-momentopname naar AAPS, zie
 * `BleConnectionService.libre3HandleFiveMinuteSnapshot()`) wordt deze functie voor die slot
 * UITSLUITEND vanuit die 5-minuten-momentopname aangeroepen, nooit vanuit de losse 1-minuut-
 * metingen — op verzoek: de kalibratie moet aan dezelfde waarde hangen die ook daadwerkelijk naar
 * AAPS gestuurd wordt.
 */
object PendingCalibrationResolver {

    private const val MIN_GAP_MS = 3L * 60_000L + 30_000L // 3,5 minuten
    private const val MAX_LIFETIME_MS = 15L * 60_000L
    private const val MIN_READINGS_BEFORE_EXPIRY = 3
    private const val LOOKBACK_MS = 15L * 60_000L

    private fun hhmmss(timestampMs: Long): String =
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(timestampMs))

    suspend fun onNewReading(
        settings: AppSettings,
        calibrationStore: CalibrationStore,
        readingStore: GlucoseReadingStore,
        slot: SensorSlot,
        reading: GlucoseReading
    ) {
        val pending = PendingCalibrationQueue.snapshotFor(slot)
        if (pending.isEmpty()) return

        for (item in pending) {
            if (item.origin.slot == slot && !item.origin.done) {
                resolveSide(item, item.origin, "herkomst", settings, calibrationStore, readingStore, slot, reading)
            }
            if (item.other.slot == slot && !item.other.done) {
                resolveSide(item, item.other, "andere", settings, calibrationStore, readingStore, slot, reading)
            }
            finalizeIfReady(item, calibrationStore)
        }
    }

    private suspend fun resolveSide(
        item: PendingCalibration,
        side: PendingCalibration.Side,
        label: String,
        settings: AppSettings,
        calibrationStore: CalibrationStore,
        readingStore: GlucoseReadingStore,
        slot: SensorSlot,
        reading: GlucoseReading
    ) {
        side.readingsSeen++
        val age = reading.timestampMs - item.createdAtMs
        if (age > MAX_LIFETIME_MS) {
            side.done = true
            side.value = null
            if (side.readingsSeen < MIN_READINGS_BEFORE_EXPIRY) {
                DiagnosticFileLogger.log(
                    "Kalibratie (slot=$slot, $label kant): vingerprik van ${hhmmss(item.createdAtMs)} vervallen — " +
                        "binnen 15 minuten maar ${side.readingsSeen} meting(en) gezien, minimaal $MIN_READINGS_BEFORE_EXPIRY nodig."
                )
            } else {
                DiagnosticFileLogger.log(
                    "Kalibratie (slot=$slot, $label kant): vingerprik van ${hhmmss(item.createdAtMs)} vervallen — " +
                        "geen bruikbaar koppelmoment binnen 15 minuten gevonden."
                )
            }
            PendingCalibrationQueue.notifyChanged()
            return
        }

        val gap = reading.timestampMs - item.createdAtMs
        if (gap < MIN_GAP_MS) return // te vroeg, wacht op een latere meting

        val sensorType = side.sensorType ?: return
        val since = item.createdAtMs - LOOKBACK_MS
        val recentRaw = readingStore.recentReadings(hours = 1, slot = slot).first()
            .filter { it.timestampMs in since..reading.timestampMs }
            .map { it.timestampMs to it.rawSensorMgdl }

        val sinceMs = settings.effectiveSensorSessionStartedAtMs(slot, sensorType)
        val existingEntries = calibrationStore.entriesOnce(sensorType, sinceMs)
        val nowForFit = System.currentTimeMillis()
        val activeFit = fitLinearCalibration(selectUsableEntries(existingEntries, nowForFit).used, nowForFit)

        val outcome = evaluateNewCalibrationEntry(
            now = reading.timestampMs,
            recentRawReadings = recentRaw,
            activeFit = activeFit
        )

        when (outcome) {
            is CalibrationEntryOutcome.Accepted -> {
                side.done = true
                side.value = outcome.sensorMgdlAtPairing
                DiagnosticFileLogger.log(
                    "Kalibratie (slot=$slot, $label kant): vingerprik van ${hhmmss(item.createdAtMs)} gekoppeld aan " +
                        "meting van ${hhmmss(reading.timestampMs)} (${gap / 60_000.0} min later)" +
                        if (outcome.warningMmolPer5Min != null) " — met waarschuwing (BG veranderde vrij snel)" else ""
                )
            }
            is CalibrationEntryOutcome.RejectedDeltaTooHigh -> {
                if (side.shiftAttempted) {
                    side.done = true
                    side.value = null
                    DiagnosticFileLogger.log(
                        "Kalibratie (slot=$slot, $label kant): vingerprik van ${hhmmss(item.createdAtMs)} opgegeven — " +
                            "BG bleef te snel veranderen, ook na één keer doorschuiven."
                    )
                } else {
                    side.shiftAttempted = true
                    DiagnosticFileLogger.log(
                        "Kalibratie (slot=$slot, $label kant): vingerprik van ${hhmmss(item.createdAtMs)} doorgeschoven " +
                            "naar de eerstvolgende meting — BG veranderde te snel op het eerste koppelmoment."
                    )
                }
            }
            CalibrationEntryOutcome.RejectedNoRecentReading -> {
                // Kan in de praktijk niet gebeuren: [reading] zelf zit altijd in [recentRaw].
            }
        }
        PendingCalibrationQueue.notifyChanged()
    }

    private suspend fun finalizeIfReady(item: PendingCalibration, calibrationStore: CalibrationStore) {
        val claimed = PendingCalibrationQueue.tryClaimIfReady(item.id) ?: return
        val originValue = claimed.origin.value
        if (originValue == null) {
            // Herkomst-kant heeft opgegeven: de hele vingerprik vervalt, ongeacht de andere kant.
            return
        }
        calibrationStore.add(
            CalibrationEntry(
                timestampMs = claimed.createdAtMs,
                fingerstickMgdl = claimed.fingerstickMgdl,
                sensorMgdlAtPairing = originValue
            ),
            sensorType = requireNotNull(claimed.origin.sensorType),
            otherSensorType = claimed.other.sensorType,
            otherSensorMgdlAtPairing = claimed.other.value
        )
    }
}
