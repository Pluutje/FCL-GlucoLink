package com.fclglucolink.app.calibration

import com.fclglucolink.app.sensor.SensorSlot
import com.fclglucolink.app.sensor.SensorType
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map

/**
 * RONDE 292 (op verzoek: "de vertraagde koppeling wil ik sowieso") / RONDE 293 (op verzoek, na het
 * bekijken van de eerste live-log: "ik denk dat het beter is om met deze nieuwe vertraagde opname
 * om de waarde bij beide sensoren (indien 2 sensoren aanwezig) direct te koppelen" — een vingerprik
 * wordt niet meer meteen gekoppeld. In plaats daarvan komt 'm hier te wachten tot
 * [PendingCalibrationResolver] een geschikte, latere meting ziet — zie dat bestand's kdoc voor de
 * volledige koppelregel. Sinds RONDE 293 geldt die regel voor BEIDE sloten tegelijk (elk met hun
 * eigen sensor-cadans en eigen delta-poort), niet alleen voor de sensor waar de vingerprik op
 * ingevoerd is — zie [PendingCalibration.origin]/[PendingCalibration.other] hieronder.
 *
 * Bewust GEEN database-tabel: dit is kortlevende werk-status (hooguit 15 minuten), geen
 * doseringsgevoelige of door de gebruiker ingevoerde data die een herstart moet overleven — gaat
 * de app/service tussentijds dood, dan vervalt de vingerprik gewoon stilletjes (net als wanneer de
 * sensor te lang zou wegvallen) en voert de gebruiker 'm desnoods opnieuw in.
 *
 * RONDE 293 (op verzoek: "de tekst over een pending vingerprik moet blijven staan, of hij moet al
 * in de lijst staan... bij beide sloten") — [pendingFlow] maakt dit een reactieve bron i.p.v. een
 * kale snapshot-functie, zodat CalibrationScreen.kt de lijst live kan tonen zonder zelf te hoeven
 * pollen.
 */
class PendingCalibration internal constructor(
    val id: Long,
    val createdAtMs: Long,
    val fingerstickMgdl: Double,
    val origin: Side,
    val other: Side
) {
    /** Eén kant van de koppeling: de sensor waar de vingerprik op ingevoerd is ([origin]), of de
     *  andere, gelijktijdig actieve sensor ([other] — [slot]/[sensorType] zijn dan null als die er
     *  niet is, en [done] staat dan al meteen op true met [value] = null, zie
     *  [PendingCalibrationQueue.enqueue]). */
    class Side(val slot: SensorSlot?, val sensorType: SensorType?) {
        var readingsSeen: Int = 0
        var shiftAttempted: Boolean = false
        var done: Boolean = slot == null
        var value: Double? = null
    }

    /** True zodra de herkomst-kant een waarde heeft (geslaagd) of definitief heeft opgegeven. */
    val originDone: Boolean get() = origin.done
    val bothDone: Boolean get() = origin.done && other.done
}

object PendingCalibrationQueue {
    private val nextId = AtomicLong(1)
    private val lock = Any()
    private val all = mutableListOf<PendingCalibration>()
    private val _pendingFlow = MutableStateFlow<List<PendingCalibration>>(emptyList())

    /** Alle nog openstaande vingerprikken, voor elke slot waar ze origin óf other voor zijn. */
    val pendingFlow: StateFlow<List<PendingCalibration>> = _pendingFlow

    /** Reactieve lijst voor precies [slot] — CalibrationScreen.kt's eigen weergave. */
    fun pendingFlowFor(slot: SensorSlot) =
        pendingFlow.map { list -> list.filter { it.origin.slot == slot || it.other.slot == slot } }

    private fun publish() {
        _pendingFlow.value = synchronized(lock) { all.toList() }
    }

    fun enqueue(
        slot: SensorSlot,
        createdAtMs: Long,
        fingerstickMgdl: Double,
        sensorType: SensorType,
        otherSlot: SensorSlot?,
        otherSensorType: SensorType?
    ) {
        synchronized(lock) {
            all.add(
                PendingCalibration(
                    id = nextId.getAndIncrement(),
                    createdAtMs = createdAtMs,
                    fingerstickMgdl = fingerstickMgdl,
                    origin = PendingCalibration.Side(slot, sensorType),
                    other = PendingCalibration.Side(otherSlot, otherSensorType)
                )
            )
        }
        publish()
    }

    /** Alle items relevant voor [slot] (origin óf other) — voor [PendingCalibrationResolver]. */
    fun snapshotFor(slot: SensorSlot): List<PendingCalibration> =
        synchronized(lock) { all.filter { it.origin.slot == slot || it.other.slot == slot } }

    /**
     * Atomisch: ALS [id] klaar is om afgerond te worden (de herkomst-kant heeft definitief
     * opgegeven, of beide kanten zijn klaar), haalt dit 'm uit de wachtrij en geeft 'm terug — de
     * aanroeper verwerkt 'm dan (droppen resp. opslaan). Anders `null`, en blijft het item gewoon
     * staan. Dit voorkomt dat beide kanten (bijna) gelijktijdig allebei denken dat ZIJ mogen
     * afronden.
     */
    fun tryClaimIfReady(id: Long): PendingCalibration? {
        val claimed = synchronized(lock) {
            val item = all.find { it.id == id } ?: return@synchronized null
            if (!item.origin.done) return@synchronized null
            if (item.origin.value == null || item.other.done) {
                all.remove(item)
                item
            } else null
        }
        if (claimed != null) publish()
        return claimed
    }

    /** Opgeroepen door [PendingCalibrationResolver] na elke statusverandering van een `Side`, zodat
     *  de UI (o.a. de "pending"-rij in de lijst) meteen meeverandert zonder apart pollen. */
    fun notifyChanged() = publish()
}
