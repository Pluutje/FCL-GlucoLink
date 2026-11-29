package com.fclglucolink.app.sensor.libre3

import com.fclglucolink.app.sensor.SensorSlot
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * RONDE 272 (Task A fase 1b, op verzoek: "als je een nieuwe sensor via NFC activeert op
 * hetzelfde slot als de vorige, moet hij die vorige niet meer willen gebruiken — dan moet hij
 * ook gelijk automatisch het slot resetten") — losse, eenmalige "dit slot moet opnieuw
 * verbinden"-melding, zelfde soort bridge-object als [Libre3NfcBridge]/`ConnectionStatusBridge`.
 *
 * Waarom dit nodig is (en niet gewoon via de normale sensortype/adres-vergelijking in
 * `BleConnectionService.ensureSlotConnected()` kan): voor de Libre3/JugglucoDriver-sensor is het
 * "device-adres" in `AppSettings` altijd de vaste letterlijke tekst `"juggluco"` (zie
 * `FclGlucoLinkNavHost.kt`'s sensorkeuze) — de ECHTE BLE-adres zit in `Libre3State`
 * (`libre3_state.json`), niet in AppSettings. Een nieuwe activering verandert dus niets aan wat
 * `ensureSlotConnected()` vergelijkt, en zou zonder dit bestand nooit vanzelf een herstart
 * triggeren: de lopende `JugglucoDriver`/`Libre3Session` zou eindeloos het oude, dode adres
 * blijven proberen.
 *
 * `BleConnectionService` luistert hierop (zie `onCreate()`) en forceert, zodra er een slot
 * binnenkomt, een verse driver voor exact dat slot — de bestaande `ensureSlotConnected()`-logica
 * wordt hergebruikt (geen duplicatie), alleen de bijhoud-velden worden eerst gereset zodat die
 * functie's eigen "nog actief?"-check vanzelf "nee" zegt.
 */
object Libre3SlotRestartBridge {
    private val _restartRequests = MutableSharedFlow<SensorSlot>(extraBufferCapacity = 4)
    val restartRequests = _restartRequests.asSharedFlow()

    fun requestRestart(slot: SensorSlot) {
        _restartRequests.tryEmit(slot)
    }
}
