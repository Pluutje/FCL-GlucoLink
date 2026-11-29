package com.fclglucolink.app.sensor

import android.content.Context
import com.fclglucolink.app.data.AppSettings
import com.fclglucolink.app.logging.DiagnosticFileLogger
import java.util.Calendar

/**
 * ============================================================================
 * FCLGlucoLink — presoak-agendaherinnering (RONDE 269, Task A fase 4)
 * ============================================================================
 *
 * 29/11/2026 (editor, RONDE 269, op verzoek) — "een waarschuwing (agendapunt) waarbij de
 * gebruiker zelf een presoak-tijd kan ingeven (0-72u) zodat er op tijd een melding komt dat de
 * sensor binnenkort gaat verlopen" — vergelijkbaar met wat JugglucoNG bij elke scan doet
 * (`ScanNfcV.insertcalendar()`), maar dan STIL (geen `Intent(ACTION_INSERT)` die de agenda-app
 * opent en om bevestiging vraagt) en generiek voor elk sensortype, niet alleen Libre3.
 *
 * Tijdregel (letterlijk herhaald en bevestigd met de gebruiker voordat dit gebouwd werd): het
 * moment = (einde-draagtijd van de sensor) − (ingestelde presoak-uren). Valt dat moment tussen
 * 08:00-22:00, dan blijft het zo. Valt het in de nacht, dan is 03:00 de scheidslijn: 03:00-08:00
 * schuift naar 08:00 DIEZELFDE dag; 22:00-03:00 (over middernacht heen) schuift naar 22:00 VAN DIE
 * AVOND ERVOOR (dus bij een berekend moment van bijv. 01:00 's nachts naar 22:00 de avond
 * daarvóór, niet 22:00 diezelfde kalenderdag).
 *
 * Stil invoegen (geen agenda-app-UI) gebeurt via het gedeelde `CalendarEventHelper.kt` (RONDE
 * 271 — losgetrokken zodat `SensorEndOfWearScheduler.kt` hetzelfde mechanisme hergebruikt),
 * dat een rechtstreekse `ContentResolver.insert()` op `CalendarContract.Events` doet, met
 * `WRITE_CALENDAR`-permissie (MainActivity.kt's `requiredPermissions`) en een schrijfbare agenda.
 *
 * 29/11/2026 (editor, RONDE 270, op verzoek: "die presoak kaart wil ik bij iedere sensor kunnen
 * gebruiken die een presoak mogelijk heeft, dus de fsl en de caresens") — was Libre3-only en
 * app-breed; elke functie hier neemt nu een [SensorSlot] (net als AppSettings.kt's generieke
 * presoakEnabled(slot)/presoakHours(slot)/e.d.), zodat dit ook voor CareSens Air werkt en slot A
 * en slot B elk hun eigen agenda-item krijgen. Dexcom G6/G7 en Accu-Chek SmartGuide hebben GEEN
 * presoak (niet-vervangbare/niet-vooraf-weekbare sensor), dus die schermen roepen dit bewust
 * niet aan — zie PresoakReminderCard.kt's kdoc.
 */
object SensorPresoakScheduler {

    private const val NIGHT_CUTOFF_MINUTES = 3 * 60
    private const val DAY_START_MINUTES = 8 * 60
    private const val DAY_END_MINUTES = 22 * 60

    /** Berekent het geklemde herinneringsmoment — pure functie, geen I/O, apart testbaar. */
    fun computeReminderAtMs(sensorEndMs: Long, presoakHours: Int): Long {
        val target = sensorEndMs - presoakHours.coerceIn(0, 72) * 3_600_000L
        val cal = Calendar.getInstance().apply { timeInMillis = target }
        val minutesOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        when {
            minutesOfDay in DAY_START_MINUTES until DAY_END_MINUTES -> return target
            minutesOfDay in NIGHT_CUTOFF_MINUTES until DAY_START_MINUTES -> {
                cal.set(Calendar.HOUR_OF_DAY, 8)
            }
            minutesOfDay >= DAY_END_MINUTES -> {
                cal.set(Calendar.HOUR_OF_DAY, 22)
            }
            else -> { // < NIGHT_CUTOFF_MINUTES (00:00-03:00) -> 22:00 van de dag ERVOOR
                cal.add(Calendar.DAY_OF_MONTH, -1)
                cal.set(Calendar.HOUR_OF_DAY, 22)
            }
        }
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    /**
     * Zorgt dat er precies één agendaherinnering voor deze sensor-sessie bestaat, stil (geen
     * bevestigingsdialoog). Idempotent: bij een ONGEWIJZIGD moment (zelfde sensor, zelfde
     * instelling) gebeurt er niets; bij een gewijzigd moment wordt de vorige herinnering (als hij
     * nog bestaat) verwijderd en een nieuwe aangemaakt. Retourneert het geplande moment, of null
     * als het niet lukte (geen permissie, geen schrijfbare agenda gevonden).
     */
    suspend fun scheduleIfNeeded(
        context: Context,
        settings: AppSettings,
        slot: SensorSlot,
        sensorLabel: String,
        sensorEndMs: Long,
        presoakHours: Int
    ): Long? {
        if (!CalendarEventHelper.hasWriteCalendarPermission(context)) {
            DiagnosticFileLogger.log("SensorPresoakScheduler: geen WRITE_CALENDAR-permissie, overslaan")
            return null
        }
        val reminderAtMs = computeReminderAtMs(sensorEndMs, presoakHours)
        val previousAtMs = settings.getNextPresoakReminderAtMsOnce(slot)
        if (previousAtMs == reminderAtMs) {
            // Al gepland voor exact dit moment — niets te doen.
            return reminderAtMs
        }
        // Instelling of sensor is gewijzigd sinds de vorige planning: oude herinnering (als hij
        // nog bestaat) opruimen voordat de nieuwe erbij komt, anders stapelen ze op.
        settings.getPresoakCalendarEventIdOnce(slot)?.let { oldEventId -> CalendarEventHelper.deleteEvent(context, oldEventId) }
        val calendarId = CalendarEventHelper.findWritableCalendarId(context) ?: run {
            DiagnosticFileLogger.log("SensorPresoakScheduler: geen schrijfbare agenda gevonden")
            return null
        }
        val eventId = CalendarEventHelper.insertEvent(
            context, calendarId, reminderAtMs,
            title = "$sensorLabel: presoak nieuwe sensor",
            description = "FCLGlucoLink: tijd om een nieuwe sensor alvast te plaatsen (presoak), " +
                "zodat hij klaar is tegen de tijd dat de huidige $sensorLabel verloopt."
        )
        if (eventId == null) {
            DiagnosticFileLogger.log("SensorPresoakScheduler: agenda-item aanmaken mislukt")
            return null
        }
        settings.setPresoakCalendarEventId(slot, eventId)
        settings.setNextPresoakReminderAtMs(slot, reminderAtMs)
        DiagnosticFileLogger.log(
            "SensorPresoakScheduler: herinnering gepland op ${java.util.Date(reminderAtMs)} voor $sensorLabel " +
                "(slot=${slot.suffix}, presoak=${presoakHours}u, sensor-einde=${java.util.Date(sensorEndMs)})"
        )
        return reminderAtMs
    }

    /** Verwijdert een eerder geplande herinnering (bijv. als de gebruiker de instelling uitzet). */
    suspend fun cancel(context: Context, settings: AppSettings, slot: SensorSlot) {
        settings.getPresoakCalendarEventIdOnce(slot)?.let { eventId -> CalendarEventHelper.deleteEvent(context, eventId) }
        settings.setPresoakCalendarEventId(slot, null)
        settings.setNextPresoakReminderAtMs(slot, null)
    }
}
