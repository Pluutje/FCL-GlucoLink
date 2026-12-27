package com.fclglucolink.app.sensor

import android.content.Context
import com.fclglucolink.app.data.AppSettings
import com.fclglucolink.app.logging.DiagnosticFileLogger

/**
 * ============================================================================
 * FCLGlucoLink — "echte einde"-agendaherinnering voor ELKE sensoractivatie (RONDE 271)
 * ============================================================================
 *
 * 29/11/2026 (editor, RONDE 271, op verzoek: "de echte einde melding die mag bij elke nieuwe
 * sensor activatie in de agenda komen") — anders dan `SensorPresoakScheduler.kt` (dat alleen voor
 * FreeStyle Libre 3/CareSens Air geldt, met een door de gebruiker instelbare "hoeveel uur
 * vroeger"-schuif): dit hier is generiek voor ALLE sensortypes (ook Dexcom G6/G7 en Accu-Chek
 * SmartGuide, die geen presoak kennen) en heeft geen instelling — gewoon stil het EXACTE moment
 * waarop de huidige sensor opraakt in de agenda zetten, zodra dat moment bekend wordt (meteen bij
 * activering als de draagtijd al vooraf vaststaat, zoals CareSens Air's vaste 15 dagen; pas later
 * als de draagtijd pas via een device-respons binnenkomt, zoals Dexcom G7's `maxRuntimeDays` of
 * Accu-Chek SmartGuide's "CGM Session Run Time"-karakteristiek).
 *
 * Elke driver roept [scheduleIfNeeded] zelf aan zodra hij zowel een sessie-starttijd als een
 * betrouwbare draagtijd kent — zie de aanroep-plekken in CareSensAirDriver.kt (vast, 15 dagen),
 * DexcomG6Driver.kt (transmitter-gerapporteerd of de Anubis-gebruikersinstelling),
 * DexcomG7Driver.kt (sensor-gerapporteerde `maxRuntimeDays`) en AccuChekSmartGuideDriver.kt
 * (sensor-gerapporteerde "CGM Session Run Time"). Libre3 (NFC-activering) volgt zodra de echte
 * activering (fase 1b) gebouwd is — nu nog niet aangeroepen.
 *
 * Hergebruikt `SensorPresoakScheduler.computeReminderAtMs(sensorEndMs, presoakHours = 0)` voor het
 * tijdstip: met 0 presoak-uren is het doelmoment exact [sensorEndMs], nog steeds geklemd volgens
 * dezelfde 08:00-22:00-regel (geen melding midden in de nacht) — zie die functie's kdoc voor de
 * volledige tijdklem-uitleg. Eigen, GESCHEIDEN opslag (`endOfWearReminderAtMs`/
 * `endOfWearCalendarEventId`, per slot) zodat deze melding nooit de presoak-melding overschrijft
 * of andersom — een gebruiker kan allebei tegelijk aan hebben staan.
 */
object SensorEndOfWearScheduler {

    /**
     * Idempotent, net als `SensorPresoakScheduler.scheduleIfNeeded`: bij een ongewijzigd moment
     * (zelfde sensor, zelfde gerapporteerde draagtijd) gebeurt er niets; bij een gewijzigd moment
     * wordt de vorige herinnering (als hij nog bestaat) verwijderd en een nieuwe aangemaakt.
     */
    suspend fun scheduleIfNeeded(
        context: Context,
        settings: AppSettings,
        slot: SensorSlot,
        sensorLabel: String,
        sensorEndMs: Long
    ): Long? {
        // RONDE 274 (op verzoek: "hij moet alleen de eind melding plaatsen bij alle sensoren als
        // die aan staat") — gate, zie AppSettings.Keys.END_OF_WEAR_REMINDER_ENABLED's kdoc.
        // RONDE 274 voegde hier ook een uitzondering voor een Dexcom G6 Anubis-transmitter toe (bij
        // de aanroeper, DexcomG6Driver.kt); RONDE 301 draaide die weer terug — DexcomG6Driver.kt
        // gebruikt voor Anubis de gemiddelde-eind-duur-instelling (dexcomG6ExpectedLifespanDays)
        // als draagtijd, dus roept deze functie nu altijd aan zodra een draagtijd bekend is.
        // RONDE 277 (op verzoek: "1 keuze voor aan/uit die voor alle sloten en sensoren geldt") —
        // de schakelaar zelf is app-breed geworden (geen slot-parameter meer), dus hier ook zonder
        // slot aangeroepen — elke driver van elk slot respecteert zo automatisch dezelfde ENE
        // schakelaar, zonder dat deze functie of de aanroepers zelf iets hoeven te weten over
        // "andere" sloten.
        // Staat de schakelaar uit terwijl er nog een oude melding van vóór het uitzetten bestaat,
        // dan die opruimen — anders blijft een inmiddels ongewenste melding in de agenda staan.
        if (!settings.isEndOfWearReminderEnabledOnce()) {
            cancel(context, settings, slot)
            return null
        }
        if (!CalendarEventHelper.hasWriteCalendarPermission(context)) {
            DiagnosticFileLogger.log("SensorEndOfWearScheduler: geen WRITE_CALENDAR-permissie, overslaan")
            return null
        }
        val reminderAtMs = SensorPresoakScheduler.computeReminderAtMs(sensorEndMs, presoakHours = 0)
        val previousAtMs = settings.getEndOfWearReminderAtMsOnce(slot)
        if (previousAtMs == reminderAtMs) {
            return reminderAtMs
        }
        settings.getEndOfWearCalendarEventIdOnce(slot)?.let { oldEventId -> CalendarEventHelper.deleteEvent(context, oldEventId) }
        val calendarId = CalendarEventHelper.findWritableCalendarId(context) ?: run {
            DiagnosticFileLogger.log("SensorEndOfWearScheduler: geen schrijfbare agenda gevonden")
            return null
        }
        val eventId = CalendarEventHelper.insertEvent(
            context, calendarId, reminderAtMs,
            title = "$sensorLabel: sensor loopt af",
            description = "FCLGlucoLink: de huidige $sensorLabel-sensor bereikt rond dit moment het " +
                "einde van zijn draagtijd."
        )
        if (eventId == null) {
            DiagnosticFileLogger.log("SensorEndOfWearScheduler: agenda-item aanmaken mislukt")
            return null
        }
        settings.setEndOfWearCalendarEventId(slot, eventId)
        settings.setEndOfWearReminderAtMs(slot, reminderAtMs)
        DiagnosticFileLogger.log(
            "SensorEndOfWearScheduler: einde-melding gepland op ${java.util.Date(reminderAtMs)} voor $sensorLabel " +
                "(slot=${slot.suffix}, sensor-einde=${java.util.Date(sensorEndMs)})"
        )
        return reminderAtMs
    }

    /** Verwijdert een eerder geplande einde-melding (bijv. als de sensorsessie zelf gewist wordt). */
    suspend fun cancel(context: Context, settings: AppSettings, slot: SensorSlot) {
        settings.getEndOfWearCalendarEventIdOnce(slot)?.let { eventId -> CalendarEventHelper.deleteEvent(context, eventId) }
        settings.setEndOfWearCalendarEventId(slot, null)
        settings.setEndOfWearReminderAtMs(slot, null)
    }
}
