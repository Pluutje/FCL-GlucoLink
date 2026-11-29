package com.fclglucolink.app.sensor

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import java.util.TimeZone

/**
 * ============================================================================
 * FCLGlucoLink — gedeelde stille-agendapunt-helper (RONDE 271)
 * ============================================================================
 *
 * 29/11/2026 (editor, RONDE 271) — losgetrokken uit `SensorPresoakScheduler.kt` (die 'm tot nu toe
 * als eigen private functies had) zodat `SensorEndOfWearScheduler.kt` (nieuw, zelfde ronde — de
 * "echte einde"-melding die bij ELKE sensoractivatie in de agenda komt, niet alleen Libre/
 * CareSens) hetzelfde stille-insert-mechanisme kan hergebruiken zonder duplicatie: rechtstreekse
 * `ContentResolver.insert()` op `CalendarContract.Events` (géén `Intent(ACTION_INSERT)` die de
 * agenda-app opent), met `WRITE_CALENDAR`/`READ_CALENDAR`-permissie en een schrijfbare agenda.
 */
internal object CalendarEventHelper {

    /** Plaatst één stil agendapunt + bijbehorende alarm-herinnering. Retourneert het event-ID, of
     *  `null` als het invoegen mislukte. */
    fun insertEvent(context: Context, calendarId: Long, atMs: Long, title: String, description: String): Long? {
        val values = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calendarId)
            put(CalendarContract.Events.TITLE, title)
            put(CalendarContract.Events.DESCRIPTION, description)
            put(CalendarContract.Events.DTSTART, atMs)
            put(CalendarContract.Events.DTEND, atMs + 30 * 60_000L)
            put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
            put(CalendarContract.Events.HAS_ALARM, 1)
        }
        val uri = runCatching { context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values) }
            .getOrNull() ?: return null
        val eventId = ContentUris.parseId(uri)
        runCatching {
            val reminderValues = ContentValues().apply {
                put(CalendarContract.Reminders.EVENT_ID, eventId)
                put(CalendarContract.Reminders.MINUTES, 0)
                put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
            }
            context.contentResolver.insert(CalendarContract.Reminders.CONTENT_URI, reminderValues)
        }
        return eventId
    }

    /** Verwijdert een eerder geplaatst agendapunt (stil faalt als het al weg is). */
    fun deleteEvent(context: Context, eventId: Long) {
        runCatching {
            context.contentResolver.delete(
                ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId), null, null
            )
        }
    }

    /** Geeft de voorkeurs-schrijfbare agenda (primaire agenda als die er is, anders de eerste
     *  schrijfbare) — zelfde soort keuze die de agenda-app zelf maakt als standaard. */
    fun findWritableCalendarId(context: Context): Long? {
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.READ_CALENDAR)
            != PackageManager.PERMISSION_GRANTED
        ) return null
        val projection = arrayOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
            CalendarContract.Calendars.IS_PRIMARY
        )
        var fallback: Long? = null
        runCatching {
            context.contentResolver.query(CalendarContract.Calendars.CONTENT_URI, projection, null, null, null)
                ?.use { cursor ->
                    val idIdx = cursor.getColumnIndex(CalendarContract.Calendars._ID)
                    val accessIdx = cursor.getColumnIndex(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL)
                    val primaryIdx = cursor.getColumnIndex(CalendarContract.Calendars.IS_PRIMARY)
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idIdx)
                        val access = cursor.getInt(accessIdx)
                        if (access >= CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR) {
                            if (fallback == null) fallback = id
                            if (primaryIdx >= 0 && cursor.getInt(primaryIdx) != 0) return id
                        }
                    }
                }
        }
        return fallback
    }

    fun hasWriteCalendarPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, android.Manifest.permission.WRITE_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED
}
