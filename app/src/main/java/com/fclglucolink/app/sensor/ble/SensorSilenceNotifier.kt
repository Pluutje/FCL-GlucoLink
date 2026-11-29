package com.fclglucolink.app.sensor.ble

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.fclglucolink.app.MainActivity
import com.fclglucolink.app.data.AppSettings
import com.fclglucolink.app.logging.DiagnosticFileLogger
import com.fclglucolink.app.sensor.ConnectionState
import com.fclglucolink.app.sensor.SensorSlot
import com.fclglucolink.app.sensor.SensorType
import com.fclglucolink.app.ui.AppLanguage
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * ============================================================================
 * FCLGlucoLink — melding "al lang geen geldige meting" (RONDE 265)
 * ============================================================================
 *
 * 29/11/2026 (editor, RONDE 265, op verzoek na live-loganalyse van
 * `607307_fclglucolink_2026-11-28.txt`/`...-29.txt`: de FSL3 viel 's nachts van de arm,
 * waarbij de sensor eerst ruim anderhalf uur alleen `one-minute value ... is not valid`
 * gaf en daarna 7 uur lang, 377 keer op rij, direct na een geslaagde handshake weer
 * `disconnected status=257` liet zien — zonder dat de gebruiker dat merkte tot hij
 * 's ochtends zelf zag dat de sensor los hing) — dit object dekt beide symptomen met
 * ÉÉN generieke check: "al X minuten geen geldige, opgeslagen meting voor deze slot",
 * ongeacht de precieze oorzaak. Een reeks ongeldige 1-minuut-waarden en een
 * verbindingslus die nooit een meting oplevert zorgen allebei dat
 * `SlotRuntime.latestReadingAtMs` niet meer opschuift, dus die ene timestamp volstaat
 * — er is geen aparte teller voor "aantal ongeldige waarden op rij" nodig.
 *
 * In tegenstelling tot [BrokenPairingNotifier] (specifiek: "sensor verbreekt steeds
 * meteen na het inloggen, koppeling is waarschijnlijk kapot", drempel 1 uur) is dit
 * generiek voor ELK sensortype en ELKE stille-periode-oorzaak, met een kortere drempel
 * (20 min, user-gekozen) en de laatst bekende verbindingsstatus als extra aanwijzing in
 * de meldingstekst — dat onderscheidt "verbonden maar geen geldige meting" (zoals de
 * ongeldige-waarden-fase) van "steeds opnieuw aan het verbinden" (zoals de status=257-lus).
 */
object SensorSilenceNotifier {
    private const val NOTIFICATION_ID_BASE = 50
    private const val CHANNEL_ID = "fclglucolink_updates"
    private const val STALE_AFTER_MS = 20 * 60 * 1000L
    private const val MIN_RENOTIFY_INTERVAL_MS = 2 * 60 * 60 * 1000L

    private val lastNotifiedAtMs = ConcurrentHashMap<SensorSlot, Long>()

    /** Zet de drempel-klok terug voor [slot] — aanroepen zodra een slot opnieuw
     *  geconfigureerd wordt, zodat een oude "stil"-melding niet blijft meetellen
     *  voor een inmiddels andere sensor-sessie. */
    fun reset(slot: SensorSlot) {
        lastNotifiedAtMs.remove(slot)
    }

    fun checkAndNotifyIfDue(
        context: Context,
        slot: SensorSlot,
        sensorType: SensorType,
        lastValidReadingAtMs: Long,
        sessionStartedAtMs: Long,
        state: ConnectionState
    ) {
        val now = System.currentTimeMillis()
        // BEWUST GEEN val-terug op sessionStartedAtMs zoals checkCompetingApps() wel doet:
        // die functie heeft een TWEEDE, onafhankelijke poort (CompetingAppDetector moet ECHT
        // iets verdachts zien) die een warmup-periode zonder metingen vanzelf onschadelijk
        // maakt. Deze check heeft die tweede poort niet — puur op staleness afgaan zou bij
        // ELKE nieuwe sensor tijdens de warmup (Libre3 ~1 uur, Dexcom G6/G7 ~2 uur) een vals
        // alarm geven. Daarom: pas meedoen zodra er in déze sessie al minstens één geldige
        // meting is geweest (sessionStartedAtMs is bewust ongebruikt, alleen in de
        // functiesignatuur gehouden zodat een toekomstige, striktere variant 'm kan gebruiken).
        if (lastValidReadingAtMs <= 0L || now - lastValidReadingAtMs < STALE_AFTER_MS) return
        val last = lastNotifiedAtMs[slot] ?: 0L
        if (now - last < MIN_RENOTIFY_INTERVAL_MS) return
        lastNotifiedAtMs[slot] = now
        val app = context.applicationContext
        val minutesSilent = (now - lastValidReadingAtMs) / 60_000L
        CoroutineScope(Dispatchers.Default).launch {
            val nl = runCatching { AppSettings(app).getAppLanguageOnce() == AppLanguage.DUTCH }.getOrDefault(false)
            val sensorName = sensorType.displayName
            val stateText = describeForUser(state, nl)
            val title = if (nl)
                "$sensorName (${slot.displayLabel}): al $minutesSilent min geen geldige meting"
            else
                "$sensorName (${slot.displayLabel}): no valid reading for $minutesSilent min"
            val text = if (nl)
                "Al $minutesSilent minuten geen bruikbare meting binnengekregen. Huidige status: $stateText. " +
                    "Controleer of de sensor nog goed vastzit en in bereik is."
            else
                "No usable reading for $minutesSilent minutes. Current status: $stateText. " +
                    "Check whether the sensor is still attached and in range."
            val open = PendingIntent.getActivity(
                app, 7, Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(app, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            runCatching { NotificationManagerCompat.from(app).notify(NOTIFICATION_ID_BASE + slot.ordinal, n) }
            DiagnosticFileLogger.log(
                "Melding getoond: ${slot.name} ($sensorName) al $minutesSilent min geen geldige meting, status=$stateText"
            )
        }
    }

    private fun describeForUser(state: ConnectionState, nl: Boolean): String = when (state) {
        is ConnectionState.Disconnected -> if (nl) "niet verbonden" else "not connected"
        is ConnectionState.Scanning -> if (nl) "zoeken naar sensor" else "searching for sensor"
        is ConnectionState.Connecting -> if (nl) "aan het verbinden" else "connecting"
        is ConnectionState.Connected -> if (nl) "verbonden, maar geen geldige meting" else "connected, but no valid reading"
        is ConnectionState.Error -> if (nl) "fout: ${state.message}" else "error: ${state.message}"
    }
}
