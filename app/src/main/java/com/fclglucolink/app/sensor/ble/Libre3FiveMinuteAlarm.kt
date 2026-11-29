package com.fclglucolink.app.sensor.ble

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import com.fclglucolink.app.sensor.SensorSlot
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred

/**
 * ============================================================================
 * FCLGlucoLink — Doze-vrije wekker voor de Libre3-5-minuten-poort (RONDE 264)
 * ============================================================================
 *
 * 28/11/2026 (editor, RONDE 264, BUGFIX na live-loganalyse van
 * `607307_fclglucolink_2026-11-26-30692fd5.txt`, op verzoek "het lijkt dat de 5 minuten
 * libre niet echt stabiel is") — `BleConnectionService.aapsForwardLoopForLibre3()` wachtte
 * tot nu toe met een kale coroutine-`delay()` tot de volgende 5-minuten-kloktik. Dat logbestand
 * liet precies hetzelfde patroon zien dat [PredictiveReconnectAlarm] hiernaast al in Ronde 36/192
 * voor een ANDER mechanisme oploste: intervallen tussen momentopnamen varieerden van 3m24s tot
 * 6m36s (i.p.v. een stabiele 5 min), met bijpassende metingnummer-sprongen (+3 resp. +7 i.p.v.
 * +5) — Android's Doze/CPU-sleep laat zo'n kale `delay()` een tijd "overslapen", en omdat de lus
 * daarna telkens de ECHTE huidige tijd gebruikt om de volgende tik te herberekenen, cascadeert
 * dat in zowel te-lange als te-korte sprongen.
 *
 * Dit object is een letterlijke kopie van [PredictiveReconnectAlarm]'s architectuur (eigen
 * `REQUEST_CODE_BASE`, dus een eigen, onafhankelijke PendingIntent-identiteit — nooit een wekker
 * van dat andere mechanisme overschrijvend), maar dan voor DEZE wektik: een
 * `AlarmManager.setExactAndAllowWhileIdle()`-wekker (Doze-vrij, geen zichtbare bijwerking in de
 * statusbalk zoals `setAlarmClock()` wel zou geven) per [SensorSlot], met een
 * `CompletableDeferred` waar de aanroepende lus op wacht. Zie [PredictiveReconnectAlarm]'s eigen
 * klasse-kdoc voor de volledige analyse van dit patroon — die geldt hier onverkort.
 */
object Libre3FiveMinuteAlarm {

    // Eigen, met PredictiveReconnectAlarm (4211+) niet-overlappende basis — anders zou
    // PendingIntent.FLAG_UPDATE_CURRENT de verkeerde wekker overschrijven zodra twee sloten
    // toevallig dezelfde ordinal-som zouden uitkomen.
    private const val REQUEST_CODE_BASE = 4311

    private val pendingSignals = ConcurrentHashMap<SensorSlot, CompletableDeferred<Unit>>()

    private fun requestCodeFor(slot: SensorSlot): Int = REQUEST_CODE_BASE + slot.ordinal

    private fun pendingIntent(context: Context, slot: SensorSlot): PendingIntent {
        val intent = Intent(context, Libre3FiveMinuteAlarmReceiver::class.java).apply {
            putExtra(EXTRA_SLOT_ORDINAL, slot.ordinal)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCodeFor(slot),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** Plant de wekker EN registreert een nieuw signaal — geeft dat signaal terug zodat de
     *  aanroeper er meteen op kan wachten. Overschrijft bewust een eventueel nog openstaand
     *  vorig signaal van DITZELFDE [slot] (er kan maar één actieve wektik per slot tegelijk
     *  zijn). */
    fun schedule(context: Context, slot: SensorSlot, delayMs: Long): CompletableDeferred<Unit> {
        val deferred = CompletableDeferred<Unit>()
        pendingSignals[slot] = deferred
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        if (alarmManager == null) {
            // Geen AlarmManager beschikbaar (zou nooit moeten gebeuren) — laat de aanroeper se
            // eigen withTimeoutOrNull()-bovengrens het overnemen.
            return deferred
        }
        val triggerAtElapsed = SystemClock.elapsedRealtime() + delayMs
        val pi = pendingIntent(context, slot)
        // Zelfde API-31+-nuance als PredictiveReconnectAlarm.schedule(): een gebruiker kan
        // exacte alarms via Instellingen intrekken — val dan terug op de inexacte, nog altijd
        // Doze-doorbrekende variant i.p.v. te crashen.
        val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
        runCatching {
            if (canExact) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsed, pi)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsed, pi)
            }
        }
        return deferred
    }

    /** Aanroepen zodra het wachten voor [slot] voorbij is (wekker afgegaan, of de defensieve
     *  timeout in de aanroeper) zodat een inmiddels overbodige wekker niet alsnog een tweede
     *  tik triggert bovenop de net al gestarte volgende cyclus. */
    fun cancel(context: Context, slot: SensorSlot) {
        pendingSignals.remove(slot)
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        runCatching { alarmManager.cancel(pendingIntent(context, slot)) }
    }

    /** Aangeroepen door [Libre3FiveMinuteAlarmReceiver] zodra de wekker voor [slotOrdinal]
     *  daadwerkelijk afgaat. */
    fun onFired(slotOrdinal: Int) {
        val slot = SensorSlot.entries.getOrNull(slotOrdinal) ?: return
        pendingSignals.remove(slot)?.complete(Unit)
    }
}

// File-private i.p.v. binnen het object, zodat zowel [Libre3FiveMinuteAlarm] als
// [Libre3FiveMinuteAlarmReceiver] (allebei in dit bestand) de sleutel kunnen gebruiken zonder
// een publieke constante op het object te hoeven zetten.
private const val EXTRA_SLOT_ORDINAL = "libre3FiveMinSlotOrdinal"

/**
 * De daadwerkelijke "tik": voltooit simpelweg het openstaande signaal van het juiste slot
 * (meegegeven als Intent-extra) zodat de wachtende coroutine in
 * `BleConnectionService.aapsForwardLoopForLibre3()` meteen verdergaat. Bewust GEEN eigen
 * selectie-/verzendlogica hier — die staat al in die functie en blijft daar; deze ontvanger is
 * puur de Doze-doorbrekende "wektik".
 */
class Libre3FiveMinuteAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val slotOrdinal = intent.getIntExtra(EXTRA_SLOT_ORDINAL, -1)
        if (slotOrdinal >= 0) {
            Libre3FiveMinuteAlarm.onFired(slotOrdinal)
        }
    }
}
