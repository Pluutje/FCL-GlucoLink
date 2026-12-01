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
 * FCLGlucoLink — Doze-vrije wekker voor de LibreView-batch-upload (RONDE 281)
 * ============================================================================
 *
 * 30/11/2026 (editor, RONDE 281, op verzoek: "ik wil wel een inhaalslag... mijn gedachte met de
 * batterij is of het niet slimmer is om 1 keer per uur te connecten met libreview en dan 60
 * waarden in 1 keer sturen"; en vervolgens "LibreView mag geen gaten vertonen maar het moet ook
 * niet zo zijn dat iedere poging te zenden de telefoon iedere minuut een tijdje blokkeert") —
 * letterlijke kopie van [Libre3FiveMinuteAlarm]'s architectuur (zie die klasse's eigen kdoc voor
 * de volledige analyse van dit patroon, overgenomen van [PredictiveReconnectAlarm]), maar dan
 * voor de LibreView-upload-lus in BleConnectionService.kt (`libreViewUploadLoopForLibre3()`):
 * een eigen `AlarmManager.setExactAndAllowWhileIdle()`-wekker per [SensorSlot], Doze-vrij, met een
 * `CompletableDeferred` waar de lus op wacht tussen twee upload-pogingen in. Een eigen
 * `REQUEST_CODE_BASE` zodat deze wekker nooit de 5-minuten-AAPS-wekker of
 * `PredictiveReconnectAlarm`'s eigen wekker overschrijft.
 */
object Libre3LibreViewUploadAlarm {

    private const val REQUEST_CODE_BASE = 4411

    private val pendingSignals = ConcurrentHashMap<SensorSlot, CompletableDeferred<Unit>>()

    private fun requestCodeFor(slot: SensorSlot): Int = REQUEST_CODE_BASE + slot.ordinal

    private fun pendingIntent(context: Context, slot: SensorSlot): PendingIntent {
        val intent = Intent(context, Libre3LibreViewUploadAlarmReceiver::class.java).apply {
            putExtra(EXTRA_SLOT_ORDINAL, slot.ordinal)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCodeFor(slot),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun schedule(context: Context, slot: SensorSlot, delayMs: Long): CompletableDeferred<Unit> {
        val deferred = CompletableDeferred<Unit>()
        pendingSignals[slot] = deferred
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        if (alarmManager == null) {
            return deferred
        }
        val triggerAtElapsed = SystemClock.elapsedRealtime() + delayMs
        val pi = pendingIntent(context, slot)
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

    fun cancel(context: Context, slot: SensorSlot) {
        pendingSignals.remove(slot)
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        runCatching { alarmManager.cancel(pendingIntent(context, slot)) }
    }

    fun onFired(slotOrdinal: Int) {
        val slot = SensorSlot.entries.getOrNull(slotOrdinal) ?: return
        pendingSignals.remove(slot)?.complete(Unit)
    }
}

private const val EXTRA_SLOT_ORDINAL = "libre3LibreViewUploadSlotOrdinal"

class Libre3LibreViewUploadAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val slotOrdinal = intent.getIntExtra(EXTRA_SLOT_ORDINAL, -1)
        if (slotOrdinal >= 0) {
            Libre3LibreViewUploadAlarm.onFired(slotOrdinal)
        }
    }
}
