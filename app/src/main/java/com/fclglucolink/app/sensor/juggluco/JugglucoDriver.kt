package com.fclglucolink.app.sensor.juggluco

import android.bluetooth.BluetoothDevice
import android.content.Context
import com.fclglucolink.app.logging.DiagnosticFileLogger
import com.fclglucolink.app.sensor.ConnectionState
import com.fclglucolink.app.sensor.libre3.JugglucoNgSecurity
import com.fclglucolink.app.sensor.libre3.Libre3Security
import com.fclglucolink.app.sensor.libre3.Libre3Session
import com.fclglucolink.app.sensor.libre3.Libre3State
import com.fclglucolink.app.sensor.libre3.Libre3StateStore
import com.fclglucolink.app.sensor.GlucoseReading
import com.fclglucolink.app.sensor.SensorDriver
import com.fclglucolink.app.sensor.SensorSlot
import com.fclglucolink.app.sensor.SensorType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * RONDE 256 — "sensor" that has no Bluetooth of its own: it takes the readings that JugglucoNG
 * sends in the xDrip broadcast (see [JugglucoBroadcastReceiver]). Meant for a Libre 3 / 3 Plus that
 * runs in JugglucoNG, so FCLGlucoLink can store, smooth and analyse its 1-minute readings.
 *
 * Choose it in the free slot. That slot must NOT be the AAPS slot: nothing from this sensor should
 * go to AAPS. The other slot (for example the G6) stays the only source for AAPS.
 *
 * Not tested against a real Libre 3 yet.
 */
class JugglucoDriver(@Suppress("unused") private val slot: SensorSlot) : SensorDriver {

    override val sensorType: SensorType = SensorType.JUGGLUCO_LIBRE3

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _readings = MutableSharedFlow<GlucoseReading>(extraBufferCapacity = 64)
    override val readings: SharedFlow<GlucoseReading> = _readings.asSharedFlow()

    private var scope: CoroutineScope? = null

    override fun startPairing(context: Context, onDeviceFound: (BluetoothDevice) -> Unit) {}
    override fun stopPairing() {}

    override fun connect(context: Context, deviceAddress: String) {
        // RONDE 274 — bulletproof-logging (live-melding "zegt nog steeds no connection" na een
        // Libre3-herstart): bevestigt dat deze NIEUWE driver-instantie zijn connect() daadwerkelijk
        // aangeroepen krijgt, los van of de directe modus (hasSensor) daarna wel/niet lukt.
        DiagnosticFileLogger.log("JugglucoDriver(slot=$slot): connect() aangeroepen (deviceAddress=$deviceAddress)")
        scope?.cancel()
        directSession?.stop()
        directSession = null
        // RONDE 263 (TEST) — direct mode: if a Libre 3 was set up (the export file of JugglucoNG is in
        // `Android/data/com.fclglucolink.app/files/libre3_import.json`) and JugglucoNG with the security
        // provider is installed, FCLGlucoLink talks to the sensor itself. Otherwise it listens to the
        // broadcast of JugglucoNG like before.
        if (Libre3StateStore.hasSensor(context, slot)) {
            val appContext = context.applicationContext
            _connectionState.value = ConnectionState.Connecting("libre3")
            // The check starts JugglucoNG and can take seconds: not on the caller's thread.
            val myGeneration = ++generation
            Thread({
                val security = JugglucoNgSecurity(appContext)
                val libreState = Libre3StateStore.load(appContext, slot)
                val available = security.isAvailable()
                if (myGeneration != generation) return@Thread // disconnect() or connect() came in between
                if (libreState != null && available) {
                    startDirect(appContext, libreState, security)
                } else {
                    DiagnosticFileLogger.log(
                        "Libre3: direct mode not possible (state=${libreState != null}, JugglucoNG security=$available), using the broadcast"
                    )
                    // RONDE 263 (bugfix) — this app WAS set up for direct mode (libreState != null);
                    // only the security library is missing right now (LibreHulp killed/removed).
                    // Reporting "Connected" here was misleading (nothing is actually sending a
                    // broadcast any more) and nothing ever tried direct mode again once LibreHulp
                    // came back — the user had to disconnect/reconnect by hand. Both are fixed by
                    // startBroadcastMode's degraded-mode path below.
                    startBroadcastMode(degradedFromDirect = libreState != null, appContext = appContext)
                }
            }, "Libre3Start").start()
            return
        }
        startBroadcastMode(degradedFromDirect = false, appContext = context.applicationContext)
    }

    @Synchronized
    private fun startBroadcastMode(degradedFromDirect: Boolean, appContext: Context) {
        scope?.cancel()
        val driverScope = CoroutineScope(SupervisorJob())
        scope = driverScope
        _connectionState.value = if (degradedFromDirect) {
            // Same status text as startDirect()'s onStatus mapping, so the UI (Libre3StatusScreen's
            // LibreHulp-missing banner, SensorInfoBlock) treats this exactly like a direct-mode
            // failure, not like a real connection.
            ConnectionState.Error("Libre 3: security library not available")
        } else {
            ConnectionState.Connected(
                deviceAddress = "juggluco",
                deviceName = "FreeStyle Libre 3 (via broadcast)"
            )
        }
        driverScope.launch {
            JugglucoBridge.readings.collect { r ->
                _readings.emit(
                    GlucoseReading(
                        glucoseMgdl = r.glucoseMgdl,
                        trendMgdlPerMin = r.trendMgdlPerMin,
                        timestampMs = r.timestampMs,
                        sensorStartedAtMs = if (r.sensorStartedAtMs > 0L) r.sensorStartedAtMs else r.timestampMs,
                        sensorType = SensorType.JUGGLUCO_LIBRE3
                    )
                )
            }
        }
        if (degradedFromDirect) {
            // RONDE 263 — keep checking in the background: once LibreHulp is reinstalled/woken, go
            // back to direct mode on its own, no disconnect/reconnect needed from the user.
            driverScope.launch {
                while (true) {
                    delay(60_000L)
                    val myGeneration = generation
                    val security = JugglucoNgSecurity(appContext)
                    val libreState = Libre3StateStore.load(appContext, slot)
                    if (libreState != null && security.isAvailable()) {
                        if (myGeneration != generation) return@launch // disconnect()/connect() ran meanwhile
                        DiagnosticFileLogger.log("Libre3: security library is back, switching back to direct mode")
                        // Stop this retry loop and the (idle, nothing was broadcasting) collector
                        // before switching: startDirect() does not touch `scope`, so without this
                        // both this loop and the collector above would keep running forever too.
                        driverScope.cancel()
                        startDirect(appContext, libreState, security)
                        return@launch
                    }
                }
            }
        }
    }

    @Volatile private var directSession: Libre3Session? = null
    @Volatile private var generation = 0

    private fun startDirect(appContext: Context, libreState: Libre3State, security: Libre3Security) {
        val startMs = libreState.sensorStartMs
        _connectionState.value = ConnectionState.Connecting(libreState.address)
        val session = Libre3Session(
            context = appContext,
            slot = slot,
            state = libreState,
            security = security,
            onReading = { r ->
                _readings.tryEmit(
                    GlucoseReading(
                        glucoseMgdl = r.glucoseMgdl,
                        trendMgdlPerMin = (r.rateMgdlPerMin ?: 0.0).toFloat(),
                        timestampMs = r.timestampMs,
                        sensorStartedAtMs = startMs,
                        sensorType = SensorType.JUGGLUCO_LIBRE3
                    )
                )
            },
            onStatus = { text ->
                _connectionState.value = when {
                    text.contains("not available") -> ConnectionState.Error(text)
                    text.contains("connected") && !text.contains("disconnected") ->
                        ConnectionState.Connected(libreState.address, "Libre 3 ${libreState.serial}")
                    text.contains("disconnected") -> ConnectionState.Disconnected
                    else -> ConnectionState.Connecting(libreState.address)
                }
            }
        )
        directSession = session
        session.start()
    }

    override fun disconnect() {
        generation++
        directSession?.stop()
        directSession = null
        scope?.cancel()
        scope = null
        _connectionState.value = ConnectionState.Disconnected
    }
}
