package com.fclglucolink.app.sensor.dexcomg6

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import com.fclglucolink.app.data.AppSettings
import com.fclglucolink.app.logging.DiagnosticFileLogger
import com.fclglucolink.app.sensor.ConnectionState
import com.fclglucolink.app.sensor.GlucoseReading
import com.fclglucolink.app.sensor.SensorDriver
import com.fclglucolink.app.sensor.SensorEndOfWearScheduler
import com.fclglucolink.app.sensor.SensorSlot
import com.fclglucolink.app.sensor.SensorType
import com.fclglucolink.app.sensor.ble.AapsSlotSchedule
import com.fclglucolink.app.sensor.ble.ActiveWorkWakeLock
import com.fclglucolink.app.sensor.ble.GattExclusivityGate
import com.fclglucolink.app.sensor.ble.PredictiveReconnectAlarm
import com.fclglucolink.app.sensor.ble.ScanRateLimiter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * ============================================================================
 * FCLGlucoLink — Dexcom G6-driver (RONDE 55/56)
 * ============================================================================
 *
 * 08/08/2026 (editor) — geport van xDrip+'s `Ob1G5CollectionService`/
 * `Ob1G5StateMachine` (broncode aangeleverd — deze werd altijd gebruikt en
 * was gewoon 99,9% stabiel), plus de crypto/
 * pakket-lagen in DexcomG6Crypto.kt/DexcomG6Protocol.kt. Zelfde architectuur
 * als CareSensAirDriver.kt (scan-dan-verbind, gedeelde ScanRateLimiter,
 * PredictiveReconnectAlarm) — met twee bewuste, aan xDrip+ ontleende
 * verschillen t.o.v. CareSens Air:
 *
 * 1) NA elke geslaagde meting wordt de GATT-verbinding actief gesloten
 *    (`gatt.disconnect()`), in plaats van open te blijven staan — mirror van
 *    xDrip+'s eigen `prepareToWakeup()`/`stopConnect()`-patroon, en precies
 *    het gedrag dat als 99,9% stabiel ervaren werd.
 * 2) Oplopende foutenbackoff (1s, +100ms per mislukking, tot 10s) i.p.v. een
 *    vaste 60s-fallback bij een mislukte verbindpoging.
 *
 * 08/08/2026 (editor, RONDE 56 — TWEE BELANGRIJKE CORRECTIES op ronde 55,
 * gevonden vóór de eerste live-test door dieper in xDrip+'s daadwerkelijke
 * `doGetData()`/`checkVersionAndBattery()`-methodes te kijken i.p.v. alleen
 * de boodschap-klassen zelf):
 *
 * A) VERKEERDE CHARACTERISTIC — ronde 55 stuurde/las sessie-start en
 *    glucose via wat het "Communication" noemde (F8083533). In xDrip+'s
 *    ECHTE verkeer wordt die UUID nergens gebruikt — alles (sessie starten/
 *    stoppen, glucose/batterij/versie opvragen) loopt via [DexcomG6Protocol.CONTROL]
 *    (F8083534). Tegen een echte transmitter zou ronde 55's driver dus
 *    nooit iets teruggekregen hebben.
 * B) GLUCOSE IS EEN VERZOEK, GEEN PUSH — ronde 55 nam aan dat de transmitter
 *    na het inschakelen van notificaties uit zichzelf een glucosewaarde
 *    stuurt. In werkelijkheid moet eerst een expliciet verzoek (opcode
 *    0x30, [DexcomG6Protocol.buildGlucoseRequest]) verstuurd worden — pas
 *    dán komt het antwoord (opcode 0x31). Zonder dit verzoek zou de driver
 *    voor altijd op een lege verbinding hebben zitten wachten.
 *
 * Verder deze ronde: sessie-start ondersteunt nu ook een sensor-code (nieuwe
 * fysieke sensor starten, zie DexcomG6CalibrationCode.kt) i.p.v. altijd het
 * "geen code"-pad, periodieke KeepAlive (opcode 0x06 via Authentication,
 * xDrip+'s eigen patroon om de verbinding tijdens een langere uitwisseling
 * open te houden), en batterij/temperatuur-polling (~8 uur).
 *
 * VOLGORDE PER VERBINDING (mirror van xDrip+'s doGetData/checkVersionAndBattery):
 *  connect -> discoverServices -> notify Authentication -> auth-handshake
 *  -> (bonden indien nodig) -> KeepAlive-taak start -> notify Control
 *  -> [ALLEEN als er een sensor-code klaarstaat: sessie-start-met-code
 *     versturen, antwoord afwachten] -> [ALLEEN als batterijdata >~8u oud
 *     is: batterijverzoek versturen, antwoord afwachten en bewaren]
 *  -> glucoseverzoek versturen -> glucose-antwoord afwachten -> meting
 *     doorgeven -> verbinding sluiten -> voorspellend opnieuw verbinden.
 *
 * Backfill (RONDE 236): na een gat van meer dan ~7 minuten vraagt de driver de
 * gemiste metingen op, zie [DexcomG6Backfill]. G6-vingerprik-
 * kalibratie-terugsturen is expliciet NIET geport (kalibratie gebeurt al in
 * CalibrationEngine.kt) — zie DexcomG6Protocol.kt's kdoc voor het verschil
 * met de sensor-code, die WEL geport is.
 *
 * Dit is, zoals CareSens Air's eerste versie destijds, gebaseerd op
 * protocol-analyse en nog niet tegen een echte G6-transmitter geverifieerd
 * — verwacht bijstellen na de eerste live-test.
 */
/**
 * 10/08/2026 (editor, RONDE 79 -- 2-sensoren-architectuur) -- [slot] is nieuw:
 * deze driver leest/schrijft intern zelf al zijn eigen transmitter-ID,
 * sessie-start-boekhouding, warmup/batterij-pollingstatus en kalibratiestatus
 * rechtstreeks via AppSettings (zie de vele settings.*(slot, ...)-aanroepen
 * verderop) -- dat is dieper ingebed dan de "drivers weten niet in welke
 * slot ze draaien"-aanname uit SensorDriver.kt's kdoc bij SensorSlot. Elke
 * driver-INSTANTIE hoort dus bij precies één slot, meegegeven bij aanmaak
 * (SensorRegistry.createDriver(sensorType, slot)) -- niet per losse
 * connect()-aanroep, want ook buildPairingListFilter() (aangeroepen door
 * PairingScreen VOORDAT er ooit connect() is aangeroepen) heeft deze
 * identiteit al nodig om de juiste slot's opgeslagen transmitter-ID te lezen.
 */
class DexcomG6Driver(private val slot: SensorSlot) : SensorDriver {

    override val sensorType: SensorType = SensorType.DEXCOM_G6

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _readings = MutableSharedFlow<GlucoseReading>(replay = 0, extraBufferCapacity = 8)
    override val readings: SharedFlow<GlucoseReading> = _readings.asSharedFlow()

    private var driverScope: CoroutineScope? = null
    private var bluetoothGatt: BluetoothGatt? = null
    private var leScanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null
    private var userStopped = false
    private var appContext: Context? = null

    private var transmitterId: String = ""


    private var charControl: BluetoothGattCharacteristic? = null
    private var charAuthentication: BluetoothGattCharacteristic? = null
    private var charBackfill: BluetoothGattCharacteristic? = null

    private var bondReceiver: BroadcastReceiver? = null
    private var connectScanCallback: ScanCallback? = null
    private var reconnectJob: Job? = null
    private var statusTickerJob: Job? = null
    private var keepAliveJob: Job? = null

    private var lastSuccessfulConnectionAtMs: Long? = null

    // 10/08/2026 (editor, RONDE 86 — mirror van CareSensAirDriver.kt's
    // zelfde-ronde-fix, zie dat bestand's kdoc bij computeReconnectCooldownMs()
    // voor de volledige analyse) — vast ankerpunt van deze connect()-sessie's
    // 5-minuten-raster, ÉÉN keer gezet bij de eerste geslaagde meting, reset
    // samen met lastSuccessfulConnectionAtMs. Voorkomt dat een eenmalige
    // vertraging (bv. een scanbotsing met de andere slot) de hele cadans
    // permanent laat verschuiven.
    private var cadenceAnchorAtMs: Long? = null
    private var sensorStartedAtMs: Long = 0L

    // 05/09/2026 (editor, RONDE 169 — na live-melding dat de status heel even
    // "last connected" toont maar al snel weer "connecting" wordt, met
    // continue reconnect-pogingen via bluetooth terwijl na de laatste
    // connectie gewoon 4 minuten gewacht kan worden) — zie de kdoc bij
    // de STATE_DISCONNECTED-tak hieronder voor de volledige analyse: de
    // oude `wasSuccessfulRead`-check (any successful read <60s geleden)
    // bleef de voorspellende computeReconnectCooldownMs() vertrouwen voor
    // ELKE mislukte reconnect-poging binnen dat venster, ook al had de
    // EERSTE poging in dat venster al aangetoond dat die voorspelling voor
    // deze cyclus fout was (near-zero cooldown -> meteen weer status=19).
    // Dit veld maakt het verschil tussen "deze specifieke GATT-poging
    // leverde een meting op" en "er was OOIT recent een meting" expliciet:
    // gereset bij het STARTEN van elke nieuwe GATT-verbindpoging
    // (connectToDevice()), pas op true gezet zodra handleGlucoseResult()
    // ECHT een meting binnenkrijgt tijdens diezelfde poging.
    private var gotReadingThisAttempt: Boolean = false

    // 08/08/2026 (editor) — xDrip+'s eigen oplopende backoff
    // (`error_backoff_ms`, Ob1G5CollectionService.java) i.p.v. CareSens
    // Air's vaste 60s-fallback — zie klasse-kdoc.
    private var errorBackoffMs = 1_000L
    private val maxErrorBackoffMs = 10_000L

    // ---- Auth-sessiestatus (per verbindpoging, gereset in resetAuthState()). ----
    private var myAuthToken: ByteArray? = null
    private var authenticated = false
    private var bonded = false

    // 08/08/2026 (editor, RONDE 56) — CompletableDeferreds die de
    // sequentiële Control-uitwisseling (sessie-start? -> batterij? ->
    // glucose) koppelen aan de asynchrone GATT-notificaties — zie
    // handleControlNotification()/runControlSequence()'s kdoc.
    private var pendingSessionStartDeferred: CompletableDeferred<DexcomG6Protocol.SessionStartRx?>? = null
    private var pendingBatteryDeferred: CompletableDeferred<DexcomG6Protocol.BatteryInfoRx?>? = null
    private var pendingGlucoseDeferred: CompletableDeferred<DexcomG6Protocol.GlucoseRx?>? = null
    // 09/08/2026 (editor, RONDE 66) — zelfde patroon als de drie hierboven,
    // nu voor de nieuwe stop-voor-start- en versie2-uitwisselingen — zie
    // runControlSequence()'s kdoc.
    private var pendingSessionStopDeferred: CompletableDeferred<DexcomG6Protocol.SessionStopRx?>? = null
    // RONDE 245 — telt achter elkaar uitgevoerde auto-stops waarna de transmitter
    // nog steeds een lopende sessie meldt. Bij MAX_AUTO_STOP_ATTEMPTS stoppen we
    // met stoppen en proberen we de start, zodat de fout zichtbaar wordt.
    private var consecutiveAutoStops = 0
    private var pendingVersionRequest2Deferred: CompletableDeferred<DexcomG6Protocol.VersionRequest2Rx?>? = null
    // 22/08/2026 (editor, RONDE 121) — zelfde patroon, voor de nieuwe
    // TransmitterTime-aanvraag (opcode 0x24/0x25) — zie
    // DexcomG6Protocol.TransmitterTimeRx's kdoc en runControlSequence()'s
    // nieuwe pendingCode-afhandeling hieronder.
    private var pendingTransmitterTimeDeferred: CompletableDeferred<DexcomG6Protocol.TransmitterTimeRx?>? = null

    // RONDE 236 — backfill (gemiste metingen achteraf ophalen).
    @Volatile private var pendingBackfillStatusDeferred: CompletableDeferred<DexcomG6Backfill.StatusRx?>? = null
    @Volatile private var backfillStream: DexcomG6Backfill.Stream? = null
    @Volatile private var lastBackfillPacketAtMs: Long = 0L
    private var backfillFailCount = 0

    // RONDE 237 — vaste meettijd. De transmitter meet op een vaste 5-minutenklok
    // (dexTime). De app verbindt soms 4 s en soms 90 s na zo'n meting, dus de
    // ontvangsttijd schommelt. Hier bewaren we per recente meting het verschil
    // "ontvangsttijd min dexTime". Het kleinste verschil hoort bij de snelste
    // verbinding en is dus het dichtst bij de echte meettijd.
    private val recentDexClockOffsetsMs = ArrayDeque<Long>()
    private var lastOffsetDexTime: Int? = null

    // RONDE 236 — diagnose van de verbinding (tijd sinds de verbinding tot stand kwam,
    // en of de transmitter ooit antwoordde op het inlogverzoek).
    @Volatile private var connectedAtElapsedMs: Long = 0L
    @Volatile private var authReplyReceived = false
    // RONDE 248 — in het log van een gebruiker kwam de login-uitdaging (opcode 3) en de
    // login-status (opcode 5) twee keer binnen, waardoor het inloggen en de control-reeks
    // dubbel liepen en de transmitter de verbinding afbrak (status 257). Per verbinding
    // behandelen we elke stap daarom maar één keer.
    private var authChallengeHandled = false
    private var authReady = false

    companion object {
        // 10/08/2026 (editor, RONDE 85 — op verzoek, na live-log-analyse dat
        // Dexcom gewoon om de 5 minuten zendt, en dat als je afgerond op
        // 5:11 en 9:48 uitkomt, er bij de 9:48 gewoon eentje wegvalt) — WAS
        // 280_000L (4m40s, dus maar 20s marge vóór de verwachte 300s-markering).
        // Analyse van fclglucolink_2026-08-10-c3960ea6.txt (21 metingen sinds
        // koppeling 19:33) liet een strikt patroon zien: seq+1/~311s ("raak",
        // 8x, opvallend consistent 311,1–311,8s) afgewisseld met seq+2/~588s
        // ("mis" — een hele 5-minuten-uitzending overgeslagen, moet dan
        // wachten op de VOLGENDE, 300s later). Root cause: de G6-transmitter
        // heeft — anders dan CareSens Air, die vrijwel continu adverteert,
        // zie CareSensAirDriver.kt's Ronde-31-kdoc — maar een KORT
        // verbindbaar venster rond elke 5-minuten-meting; met maar 20s marge
        // ving een reguliere scan-dispatch-vertraging (zie ScanFilter-kdoc
        // hieronder: eerder tot 117s gemeten) dat venster regelmatig net niet.
        // Zelfde soort fix als CareSens Air destijds al kreeg (Ronde 32:
        // leadtime verkort om meer marge te geven) — hier verlaagd naar
        // 240_000L (4m00s), dus 60s marge i.p.v. 20s. Dit lost het
        // scan-budget-conflict tussen de twee slots (Ronde 83) NIET op — dat
        // is een apart mechanisme — maar juist DIT patroon (consistent, ook
        // ruim vóór de Dexcom-koppeling van vanavond al zo, onafhankelijk van
        // welke slot de AAPS-actieve is) zit in de leadtime-marge zelf.
        //
        // 10/08/2026 (editor, RONDE 86 — vervolg-melding, zelfde avond, dat
        // de CareSens sinds enig moment om de 6 minuten kwam) — vervangen door twee losse
        // constanten. Zie computeReconnectCooldownMs()'s kdoc hieronder en
        // CareSensAirDriver.kt's zelfde-ronde-kdoc voor de volledige analyse:
        // een eenmalige scanbotsing tussen de twee slots verschoof CareSens
        // Air's cadans permanent, omdat de oude formule ("laatste meting +
        // leadtime") geen absoluut anker had om weer naar terug te snappen.
        // 240 000L hierboven (60s marge, ongewijzigd als GETAL) wordt nu twee
        // constanten: SENSOR_PERIOD_MS (300 000L) en SCAN_START_MARGIN_MS
        // (60 000L) — 300 000-60 000=240 000, dus dezelfde marge als net
        // ingesteld, nu binnen een zelf-corrigerende formule.
        private const val SENSOR_PERIOD_MS = 300_000L // 5 min — Dexcom G6's eigen meetcadans.

        /** 20/10/2026 (editor, RONDE 242) — zelfde fix als DexcomG7Driver.kt's
         *  RONDE 187 (zie daar de volledige analyse). Een meting die een
         *  fractie VROEGER binnenkomt dan haar 5-minuten-vak (in de log van
         *  20-10 maar 29 ms) werd door `Math.floor()` naar het VORIGE vak
         *  afgerond; de voorspelde volgende meting lag dan al in het verleden,
         *  `cooldownMs` werd 0 en de app maakte direct een tweede verbinding
         *  (herhaald elke 5 minuten). Bij echte metingen kan dat dezelfde
         *  sequence dubbel uitlezen. De marge hieronder vangt normale
         *  klok-/BLE-jitter op, en is veel te klein om het oude probleem
         *  (een structurele vertraging per cyclus) terug te halen. */
        private const val EARLY_ARRIVAL_TOLERANCE_MS = 10_000L
        private const val SCAN_START_MARGIN_MS = 60_000L // marge vóór het verwachte rasterpunt.

        // 08/08/2026 (editor, RONDE 56, op verzoek) — de spanning van de
        // batterij en de temperatuur moeten een keer per 8 uur
        // opgevraagd worden — xDrip+'s eigen standaardwaarde is 12 uur
        // (BATTERY_READ_PERIOD_MS), maar 8 uur is wat gewend was te zien —
        // dat aangehouden.
        private const val BATTERY_QUERY_INTERVAL_MS = 8L * 60 * 60 * 1000

        private const val KEEP_ALIVE_INTERVAL_MS = 45_000L
        private const val OTHER_CONNECTION_MAX_WAIT_MS = 25_000L
        private const val OTHER_CONNECTION_POLL_MS = 1_000L
        private const val BACKFILL_GAP_TRIGGER_SEC = 420
        private const val BACKFILL_MAX_AGE_SEC = 6 * 3600
        private const val BACKFILL_CCCD_TIMEOUT_MS = 3_000L
        private const val BACKFILL_STATUS_TIMEOUT_MS = 5_000L
        private const val BACKFILL_DATA_TIMEOUT_MS = 20_000L
        private const val BACKFILL_IDLE_MS = 2_500L
        private const val BACKFILL_MAX_FAILS = 3
        private const val DEX_OFFSET_HISTORY = 24
        private const val DEX_OFFSET_MAX_SPREAD_MS = 6 * 60_000L
        private const val CCCD_WRITE_RETRIES = 8
        private const val CHAR_WRITE_RETRIES = 8
        private const val CHAR_WRITE_RETRY_DELAY_MS = 100L
        private const val CCCD_WRITE_RETRY_DELAY_MS = 100L
        private const val SESSION_START_TIMEOUT_MS = 15_000L
        private const val BATTERY_TIMEOUT_MS = 10_000L
        private const val GLUCOSE_TIMEOUT_MS = 20_000L
        // 09/08/2026 (editor, RONDE 66) — zelfde stijl timeout als de
        // sessie-start hierboven.
        private const val SESSION_STOP_TIMEOUT_MS = 15_000L
        private const val VERSION_REQUEST2_TIMEOUT_MS = 10_000L
        // 22/08/2026 (editor, RONDE 121) — zelfde soort timeout als de
        // andere Control-aanvragen hierboven; TransmitterTime is een
        // triviaal, kort antwoord (net als VersionRequest2), dus dezelfde
        // 10s-marge.
        private const val TRANSMITTER_TIME_TIMEOUT_MS = 10_000L
        private const val MAX_AUTO_STOP_ATTEMPTS = 3
        // 09/08/2026 (editor, RONDE 66, VERKORT IN RONDE 68) — als een
        // transmitter/firmware dit verzoek simpelweg niet beantwoordt, moet
        // dat niet elke ~5 minuten opnieuw geprobeerd worden. Was 8 uur
        // (zelfde interval als de batterij-polling) — na ronde 68's fix
        // (zie DexcomG6Protocol.parseVersionRequest2()'s kdoc: een 0x53-
        // "short form"-antwoord werd tot dan onterecht als "geen antwoord"
        // behandeld) bleek dat een groot deel van de vroegere "timeouts" in
        // werkelijkheid GEEN echte hardware-limitatie was maar een bug in
        // de parser — een 8-uurs terugval-tijd zou zo'n al opgeloste
        // situatie onnodig lang laten "vastzitten" op het oude, foutieve
        // resultaat (precies het probleem dat optrad na de live-test op
        // v72: de eerste, mislukte poging blokkeerde alle volgende pogingen
        // voor de rest van de dag). 15 minuten is nog steeds ruim genoeg om
        // een ECHT niet-ondersteunende transmitter niet elke verbindcyclus
        // (~5 min) te blijven lastigvallen, maar laat een bugfix als deze
        // wél binnen een paar reconnects zichtbaar worden i.p.v. pas de
        // volgende dag.
        private const val VERSION_REQUEST2_RETRY_INTERVAL_MS = 15L * 60 * 1000

        // 09/08/2026 (editor, RONDE 76, CRITICAL — na live-melding dat de
        // Samsung-telefoon blijft hangen zodra het scherm zwart wordt en de
        // app niet meer verder loopt) — zie scheduleRearm()'s kdoc hieronder
        // voor de volledige analyse. Zelfde waarde (390s) als CareSens Air's
        // al langer bewezen SCAN_REARM_INTERVAL_MS (CareSensAirDriver.kt,
        // sinds ronde 26) — bewust hetzelfde getal overgenomen i.p.v. een
        // eigen gok, dit is geen Dexcom-specifieke afweging.
        private const val SCAN_REARM_INTERVAL_MS = 390_000L

        // 11/08/2026 (editor, RONDE 90 — na live-melding dat bij de Dexcom
        // een error stond terwijl er geen error was) — zelfde constante en
        // zelfde waarde als CareSensAirDriver.kt's
        // RECONNECT_STATUS_WARNING_MINUTES (sinds ronde 33): zie
        // updateConnectionStatusAfterDisconnect()'s kdoc hieronder voor de
        // volledige uitleg waarom deze driver nu ook pas ná deze drempel
        // een echte foutmelding toont i.p.v. bij elke routinematige
        // herverbinding.
        private const val RECONNECT_STATUS_WARNING_MINUTES = 7L
    }

    private fun bluetoothAdapter(context: Context): BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private fun advertisedNameFor(transmitterId: String): String? {
        if (transmitterId.length != 6) return null
        return "Dexcom" + transmitterId.takeLast(2)
    }

    /**
     * 08/08/2026 (editor) — de G6 heeft geen barcode/QR zoals CareSens Air:
     * de gebruiker typt de 6-karakter transmitter-ID in (zie
     * ui/DexcomG6SetupScreen.kt), en dat bepaalt de verwachte BLE-
     * advertentienaam ("Dexcom" + laatste 2 tekens).
     */
    override suspend fun buildPairingListFilter(context: Context): ((String?, String) -> Boolean)? {
        val id = AppSettings(context).getDexcomG6TransmitterIdOnce(slot) ?: return null
        val expectedName = advertisedNameFor(id) ?: return null
        return { deviceName, _ -> deviceName != null && deviceName.equals(expectedName, ignoreCase = true) }
    }

    override fun startPairing(context: Context, onDeviceFound: (BluetoothDevice) -> Unit) {
        val adapter = bluetoothAdapter(context)
        val scanner = adapter?.bluetoothLeScanner
        if (adapter == null || scanner == null) {
            _connectionState.value = ConnectionState.Error("Bluetooth isn't available or is turned off.")
            return
        }
        leScanner = scanner
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                onDeviceFound(result.device)
            }
            override fun onScanFailed(errorCode: Int) {
                _connectionState.value = ConnectionState.Error("Scanning failed (code $errorCode).")
            }
        }
        scanCallback = callback
        _connectionState.value = ConnectionState.Scanning
        runCatching { scanner.startScan(emptyList(), settings, callback) }
            .onFailure { _connectionState.value = ConnectionState.Error("Couldn't start scanning: ${it.message}") }
    }

    override fun stopPairing() {
        val callback = scanCallback ?: return
        runCatching { leScanner?.stopScan(callback) }
        scanCallback = null
    }

    override fun connect(context: Context, deviceAddress: String) {
        userStopped = false
        DiagnosticFileLogger.log("DexcomG6: connect() gestart — poging om sensor te verbinden (adres=$deviceAddress)")
        resetAuthState()
        lastSuccessfulConnectionAtMs = null
        cadenceAnchorAtMs = null
        gotReadingThisAttempt = false
        errorBackoffMs = 1_000L
        val settings = AppSettings(context)
        val scope = CoroutineScope(SupervisorJob())
        driverScope = scope
        val appCtx = context.applicationContext
        appContext = appCtx

        scope.launch {
            transmitterId = settings.getDexcomG6TransmitterIdOnce(slot).orEmpty()
            if (transmitterId.length != 6) {
                DiagnosticFileLogger.log("DexcomG6: geen geldige transmitter-ID opgeslagen (lengte ${transmitterId.length}) — verbinden afgebroken")
                _connectionState.value = ConnectionState.Error(
                    "No (valid) Dexcom G6 transmitter ID saved — pair the sensor again."
                )
                return@launch
            }
            // 08/08/2026 (editor) — zie AppSettings.kt's kdoc bij
            // getOrInitSensorStartedAtMs(): generieke fallback, net als
            // G7/SmartGuide zolang die niet geport zijn.
            sensorStartedAtMs = settings.getOrInitSensorStartedAtMs(slot)
        }

        val adapter = bluetoothAdapter(context)
        if (adapter == null || adapter.bluetoothLeScanner == null) {
            _connectionState.value = ConnectionState.Error("Bluetooth isn't available on this device.")
            return
        }
        if (runCatching { adapter.getRemoteDevice(deviceAddress) }.getOrNull() == null) {
            _connectionState.value = ConnectionState.Error("Unknown Bluetooth address: $deviceAddress")
            return
        }
        _connectionState.value = ConnectionState.Connecting(deviceAddress)
        registerBondReceiver(appCtx, deviceAddress)
        scheduleScanAttempt(scope, appCtx, deviceAddress, settings, cooldownMs = 0L)

        statusTickerJob?.cancel()
        statusTickerJob = scope.launch {
            while (true) {
                delay(60_000L)
                if (_connectionState.value !is ConnectionState.Connected) {
                    updateConnectionStatusAfterDisconnect()
                }
            }
        }
    }

    private fun resetAuthState() {
        myAuthToken = null
        authenticated = false
        authChallengeHandled = false
        authReady = false
        bonded = false
        pendingSessionStartDeferred?.complete(null)
        pendingBatteryDeferred?.complete(null)
        pendingGlucoseDeferred?.complete(null)
        pendingSessionStopDeferred?.complete(null)
        pendingVersionRequest2Deferred?.complete(null)
        pendingTransmitterTimeDeferred?.complete(null)
        pendingBackfillStatusDeferred?.complete(null)
        pendingBackfillStatusDeferred = null
        pendingSessionStartDeferred = null
        pendingBatteryDeferred = null
        pendingGlucoseDeferred = null
        pendingSessionStopDeferred = null
        pendingVersionRequest2Deferred = null
        pendingTransmitterTimeDeferred = null
    }

    override fun disconnect() {
        userStopped = true
        // 13/08/2026 (editor, RONDE 102) — mirror van CareSensAirDriver.kt's
        // identieke toepassing, zie AapsSlotSchedule.kt's klasse-kdoc bij
        // [clear]: zonder dit blijft Dexcom's laatste voorspelling staan
        // nadat de gebruiker Dexcom tussentijds stopt, en zou een dan nog
        // draaiende CareSens Air (RONDE 101) voor altijd om een spookraster
        // blijven schuiven i.p.v. gewoon zijn eigen 5-minuten-ritme aan te
        // houden.
        AapsSlotSchedule.clear(slot)
        reconnectJob?.cancel()
        statusTickerJob?.cancel()
        keepAliveJob?.cancel()
        appContext?.let { PredictiveReconnectAlarm.cancel(it, slot) }
        // RONDE 303 (na live-melding: herhaaldelijk herstarten/van sensor of
        // slot wisselen liet uiteindelijk ELKE scanpoging mislukken met
        // "scan failed code=2") — CareSensAirDriver.kt stopt in zijn eigen
        // disconnect() al langer een eventueel nog lopende connect-scan (zie
        // dat bestand's identieke blok); hier ontbrak dat. Zonder dit bleef
        // een scan die toevallig liep op het moment van disconnect() (de
        // gebruiker verlaat een scherm, wisselt van slot/transmitter, breekt
        // de restart-wizard af, enz.) voor altijd bij Android geregistreerd
        // staan — `reconnectJob?.cancel()`/`driverScope?.cancel()` stoppen
        // wel de coroutine die ooit `scanner.stopScan()` zou aanroepen, maar
        // niet de scan zelf. Android staat maar een beperkt aantal
        // gelijktijdige scan-registraties per app toe; genoeg van deze
        // lekken (bijvoorbeeld door een hele dag lang herhaaldelijk
        // proberen) putten dat op, waarna code=2 blijft terugkomen totdat
        // Bluetooth uit/aan gaat of de app herstart — ongeacht transmitter,
        // slot of sensor-code.
        connectScanCallback?.let { callback ->
            val ctxForScanStop = appContext
            if (ctxForScanStop != null) {
                runCatching { bluetoothAdapter(ctxForScanStop)?.bluetoothLeScanner?.stopScan(callback) }
            }
        }
        connectScanCallback = null
        runCatching { bluetoothGatt?.disconnect() }
        runCatching { bluetoothGatt?.close() }
        bluetoothGatt = null
        unregisterBondReceiver()
        driverScope?.cancel()
        driverScope = null
        // RONDE 187-vervolg: veiligheidsnet, zie DexcomG7Driver.kt's
        // identieke toevoeging in disconnect() voor de volledige kdoc
        // (gatt.close() vlak na gatt.disconnect() kan de STATE_DISCONNECTED-
        // callback op sommige toestellen onderdrukken).
        GattExclusivityGate.release(slot)
        _connectionState.value = ConnectionState.Disconnected
    }

    // ============================================================
    // Scan-dan-verbind — identiek patroon aan CareSensAirDriver.kt,
    // gedeelde ScanRateLimiter (zie sensor/ble/ScanRateLimiter.kt's kdoc).
    // ============================================================

    /**
     * 10/08/2026 (editor, RONDE 86 — mirror van CareSensAirDriver.kt's
     * zelfde-ronde-fix, zie dat bestand's kdoc bij deze zelfde functienaam
     * voor de volledige analyse) — anker-gebaseerde voorspelling i.p.v. kaal
     * "laatste meting + marge" doorrekenen. `lastSuccessfulConnectionAtMs`
     * wordt gesnapt naar het dichtstbijzijnde veelvoud van SENSOR_PERIOD_MS
     * sinds `cadenceAnchorAtMs` (afgerond, niet afgekapt) — zo trekt een
     * eenmalige vertraging (bijvoorbeeld door een scanbotsing met de andere
     * slot) de cadans niet permanent scheef; de eerstvolgende voorspelling
     * mikt gewoon weer op het oorspronkelijke rasterpunt.
     *
     * 28/08/2026 (editor, RONDE 155, KRITIEKE FIX — zie DexcomG7Driver.kt's
     * identieke kdoc bij dezelfde functienaam voor de volledige analyse,
     * hier één-op-één van toepassing want letterlijk dezelfde formule) —
     * `Math.round` hierboven bleek fragiel: zodra een cyclus consistent net
     * over de helft van een vak (2,5 min) te laat binnenkwam, rondde de
     * afronding naar het VOLGENDE rasterpunt i.p.v. het vak waar de meting
     * echt bij hoorde, waarna de fout zichzelf oneindig herhaalde (elke
     * cyclus weer 10 minuten i.p.v. 5). `Math.floor` i.p.v. `Math.round`:
     * kent een late meting toe aan het LAATST al verstreken vak (in lijn met
     * hoe de sensor zijn eigen data pas bij de ECHTE volgende meting
     * overschrijft, zie kdoc hierboven), zodat een eenmalige vertraging
     * nooit meer een heel extra vak doorschuift.
     */
    private fun computeReconnectCooldownMs(): Long {
        val lastReadingAtMs = lastSuccessfulConnectionAtMs ?: return SENSOR_PERIOD_MS - SCAN_START_MARGIN_MS
        var anchor = cadenceAnchorAtMs ?: lastReadingAtMs
        var periodsElapsed = Math.floor(
            (lastReadingAtMs - anchor + EARLY_ARRIVAL_TOLERANCE_MS) / SENSOR_PERIOD_MS.toDouble()
        ).toLong()
        if (periodsElapsed <= 0 && lastReadingAtMs > anchor) {
            // RONDE 242 — zie DexcomG7Driver.kt: deze meting is niet degene die
            // het anker zette, maar valt toch in vak 0 (het anker liep een
            // fractie voor). Opnieuw ankeren op déze meting.
            anchor = lastReadingAtMs
            cadenceAnchorAtMs = anchor
            periodsElapsed = 0
            DiagnosticFileLogger.log(
                "DexcomG6: computeReconnectCooldownMs: anker liep vóór op sensor se fase — her-ankerd op lastReadingAt=$lastReadingAtMs (RONDE 242)"
            )
        }
        val gridReadingAtMs = anchor + periodsElapsed * SENSOR_PERIOD_MS
        val predictedNextReadingAtMs = gridReadingAtMs + SENSOR_PERIOD_MS
        // 12/08/2026 (editor, RONDE 100) — onvoorwaardelijk publiceren, zie
        // AapsSlotSchedule.kt's klasse-kdoc en CareSensAirDriver.kt's
        // identieke toepassing hiervan.
        AapsSlotSchedule.publish(slot, predictedNextReadingAtMs)
        val remainingMs = predictedNextReadingAtMs - SCAN_START_MARGIN_MS - System.currentTimeMillis()
        val result = remainingMs.coerceAtLeast(0L)
        DiagnosticFileLogger.log(
            "DexcomG6: computeReconnectCooldownMs: lastReadingAt=$lastReadingAtMs anchor=$anchor gridReadingAt=$gridReadingAtMs -> cooldownMs=$result (voorspeld, zelf-corrigerend)"
        )
        return result
    }

    private fun scheduleScanAttempt(
        scope: CoroutineScope, appCtx: Context, deviceAddress: String,
        settings: AppSettings, cooldownMs: Long
    ) {
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            awaitCooldown(appCtx, cooldownMs)
            // 10/08/2026 (editor, RONDE 83) — zie ScanRateLimiter.kt's kdoc
            // en CareSensAirDriver.kt's identieke toepassing hiervan: deze
            // slot krijgt voorrang op het gedeelde scan-budget zodra hij de
            // AAPS-zendende slot is. Verse lezing bij elke scanpoging.
            val currentAapsSlot = settings.aapsActiveSlot.first()
            // 13/08/2026 (editor, RONDE 103) — zie AapsSlotSchedule.kt's
            // klasse-kdoc bij [publishAapsActiveSlot] en
            // CareSensAirDriver.kt's identieke toepassing: cachet deze toch
            // al verse lezing zodat CareSensAirDriver.kt's (niet-suspend)
            // computeReconnectCooldownMs() weet of CareSens Air zelf de
            // AAPS-slot is (en dus zijn proactieve verschuiving moet
            // overslaan) zonder daar zelf een Flow te moeten lezen.
            AapsSlotSchedule.publishAapsActiveSlot(currentAapsSlot)
            val isPriority = currentAapsSlot == slot
            // 12/08/2026 (editor, RONDE 100 — mirror van
            // CareSensAirDriver.kt's identieke toepassing, zie dat bestand's
            // kdoc bij deze zelfde plek en AapsSlotSchedule.kt's klasse-kdoc
            // voor de volledige aanleiding) — alleen relevant als DEZE slot
            // ooit niet de AAPS-slot is (vandaag is dat Dexcom altijd wél,
            // maar de check is bewust symmetrisch, net als Ronde 83's
            // ScanRateLimiter-voorrang, voor het geval de AAPS-bron ooit
            // naar CareSens Air wordt omgezet).
            if (!isPriority) {
                val guardDelay = AapsSlotSchedule.guardDelayMs(slot, System.currentTimeMillis())
                if (guardDelay > 0) {
                    DiagnosticFileLogger.log(
                        "DexcomG6: scheduleScanAttempt: AAPS-slot verwacht binnenkort een meting -> wijk ${guardDelay}ms uit"
                    )
                    delay(guardDelay)
                    // RONDE 235 — nooit beginnen te zoeken terwijl de andere
                    // sensor (die naar AAPS zendt) nog een verbinding open
                    // heeft; maximaal 25 seconden wachten.
                    var extraWaitedMs = 0L
                    while (extraWaitedMs < OTHER_CONNECTION_MAX_WAIT_MS && otherGattConnectionActive(appCtx, deviceAddress)) {
                        delay(OTHER_CONNECTION_POLL_MS)
                        extraWaitedMs += OTHER_CONNECTION_POLL_MS
                    }
                    if (extraWaitedMs > 0) {
                        DiagnosticFileLogger.log(
                            "DexcomG6: scheduleScanAttempt: andere sensor had nog een verbinding open, ${extraWaitedMs}ms extra gewacht"
                        )
                    }
                }
            }
            val throttleDelay = ScanRateLimiter.delayBeforeNextScanMs(isPriority)
            if (throttleDelay > 0) delay(throttleDelay)
            if (userStopped) return@launch
            val scanner = bluetoothAdapter(appCtx)?.bluetoothLeScanner
            if (scanner == null) {
                _connectionState.value = ConnectionState.Error("Bluetooth isn't available on this device.")
                return@launch
            }
            // 11/08/2026 (editor, RONDE 89) — zie ActiveWorkWakeLock.kt's
            // kdoc: CPU pas kort wakker houden vlak vóór het daadwerkelijke
            // scanwerk, niet meer de hele wachtperiode ervoor.
            ActiveWorkWakeLock.keepAwake()
            ScanRateLimiter.recordScanStart(isPriority)
            startConnectScan(scope, appCtx, scanner, deviceAddress, settings)
        }
    }

    /** RONDE 235 — is er nu een andere GATT-verbinding open dan die van deze
     *  transmitter (bijvoorbeeld de CareSens Air)? Alleen lezen, verandert niets. */
    @Suppress("MissingPermission")
    private fun otherGattConnectionActive(context: Context, ownAddress: String): Boolean = runCatching {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        manager?.getConnectedDevices(BluetoothProfile.GATT)
            ?.any { !it.address.equals(ownAddress, ignoreCase = true) } == true
    }.getOrDefault(false)

    private suspend fun awaitCooldown(appCtx: Context, cooldownMs: Long) {
        if (cooldownMs <= 0) return
        // 26/09/2026 (editor, RONDE 192) — [slot] meegeven zodat deze wekker
        // niet meer de gedeelde, ongekeyde wekker van het andere slot kan
        // overschrijven/annuleren — zie PredictiveReconnectAlarm.kt's
        // klasse-kdoc voor de volledige analyse (logbestand
        // 607307_fclglucolink_2026-09-26.txt).
        val deferred = PredictiveReconnectAlarm.schedule(appCtx, slot, cooldownMs)
        try {
            withTimeoutOrNull(cooldownMs + 30_000L) { deferred.await() }
        } finally {
            PredictiveReconnectAlarm.cancel(appCtx, slot)
        }
    }

    private fun startConnectScan(
        scope: CoroutineScope, appCtx: Context, scanner: BluetoothLeScanner,
        deviceAddress: String, settings: AppSettings
    ) {
        val settingsObj = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        // 10/08/2026 (editor, RONDE 78) — hardware-offload ScanFilter op het
        // bekende, gebonden transmitter-MAC-adres, mirror van CareSens Air's
        // Ronde 30-fix (daar op service-UUID i.p.v. adres, want dat kende
        // het adres op het scanmoment nog niet — hier is het adres, anders
        // dan bij een eerste koppeling, altijd al bekend). Aanleiding: een
        // live diagnostic-log (10/08/2026) toonde dat zelfs met
        // ACCESS_BACKGROUND_LOCATION op "Altijd toestaan" de daadwerkelijke
        // chip-scan-dispatch ("MESSAGE_SCAN_START" in logcat) 117s werd
        // uitgesteld tot het scherm weer aanging, ondanks een ongewijzigd
        // `scanner.startScan(emptyList(), ...)` hierboven — d.w.z. een
        // ONGEFILTERDE scan, die de chip verplicht om ELKE naburige
        // advertentie naar de hoofdprocessor door te sturen om te filteren.
        // Een ScanFilter laat de BLE-chip zelf matchen (hardware-offload) en
        // hoeft de hoofdprocessor dus alleen bij een daadwerkelijke treffer
        // wakker te maken — precies het mechanisme dat CareSens Air's
        // screen-off-probleem destijds oploste. Bewust NIET `autoConnect=
        // true` (die weg is al eerder geprobeerd en teruggedraaid, zie
        // README Ronde 23/24 — exact hetzelfde symptoom: geen data tijdens
        // scherm-uit, direct inhalen bij scherm-aan).
        val scanFilters = listOf(ScanFilter.Builder().setDeviceAddress(deviceAddress).build())
        // 09/08/2026 (editor, RONDE 60 — na live-test, derde koppelpoging,
        // logcat toonde DRIE bijna-gelijktijdige registerClient()/
        // clientConnect()-aanroepen naar hetzelfde adres binnen ~85ms) —
        // root cause: een BLE-transmitter zendt zijn advertisement-pakket
        // elke paar tientallen milliseconden opnieuw uit, en
        // `scanner.stopScan()` is NIET synchroon — er kunnen dus, tussen het
        // moment dat de eerste match binnenkomt en het moment dat stopScan()
        // daadwerkelijk effect heeft, nog één of meer VOLGENDE
        // onScanResult()-aanroepen voor DEZELFDE advertentie binnenkomen. Elke
        // aanroep riep tot nu toe zonder enige guard opnieuw connectToDevice()
        // aan → meerdere concurrente connectGatt()-pogingen naar dezelfde
        // fysieke transmitter, die (net als bij de ronde-59-race) elkaar in
        // de weg zitten en de verbinding vermoedelijk laten mislukken. Dit is
        // een ANDER lek dan de ronde-59-fix (die beschermde tegen twee
        // driver-INSTANTIES; dit is dezelfde instantie, dezelfde callback,
        // gewoon opnieuw aangeroepen vóórdat stopScan() had kunnen ingrijpen).
        // CareSensAirDriver.kt had deze exacte "resolved"-guard al sinds
        // ronde 29/30 (zie verderop in dat bestand) — hier stond 'm nooit,
        // vermoedelijk een omissie toen deze functie geschreven werd. Fix:
        // dezelfde guard hier ook, gezet VÓÓR stopScan() zodat een racende
        // tweede aanroep meteen niets doet.
        var resolved = false
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (result.device.address == deviceAddress && !resolved) {
                    resolved = true
                    runCatching { scanner.stopScan(this) }
                    connectScanCallback = null
                    connectToDevice(scope, appCtx, result.device, settings)
                }
            }
            override fun onScanFailed(errorCode: Int) {
                DiagnosticFileLogger.log("DexcomG6: scan failed code=$errorCode")
                connectScanCallback = null
                backoffAndRetry(scope, appCtx, deviceAddress, settings)
            }
        }
        connectScanCallback = callback
        DiagnosticFileLogger.log("DexcomG6: scan gestart, filter op adres $deviceAddress")
        runCatching { scanner.startScan(scanFilters, settingsObj, callback) }
            .onFailure {
                connectScanCallback = null
                backoffAndRetry(scope, appCtx, deviceAddress, settings)
            }
        // 09/08/2026 (editor, RONDE 76, CRITICAL) — zie scheduleRearm()'s
        // kdoc hieronder: zonder dit kon deze scan voor onbepaalde tijd
        // stilzwijgend niets meer doen (geen onScanResult, geen
        // onScanFailed), en dus permanent "actief" blijven volgens
        // BleConnectionService's stillWorking-check.
        scheduleRearm(scope, appCtx, scanner, callback, deviceAddress, settings) { resolved }
    }

    /**
     * 09/08/2026 (editor, RONDE 76, CRITICAL — na live-melding dat de Samsung-
     * telefoon blijft hangen zodra het scherm zwart wordt en de app niet meer
     * verder loopt, met een meegestuurde diagnostic-log
     * (fclglucolink_2026-08-09.txt) die een volkomen gezonde cyclus om
     * 18:53 toont — nette connect, meting, schone disconnect — gevolgd door
     * TOTALE, urenlange stilte: geen enkele volgende regel, ook geen
     * mislukte poging) — dit bestand miste tot deze ronde het
     * self-healing-vangnet dat `CareSensAirDriver.kt` al sinds ronde 26/30
     * wél heeft (`scheduleRearm()` daar, letterlijk dezelfde naam/opzet,
     * hier ONVERANDERD overgenomen — zie dat bestand voor de volledige
     * herkomst-analyse via Juggluco's `w2.run()` geval 8).
     *
     * Het gat: `startConnectScan()` hierboven start één kale
     * `scanner.startScan(...)` en wacht daarna simpelweg op `onScanResult`/
     * `onScanFailed` — geen van beide hoeft ooit te vuren als Android een
     * langlopende achtergrondscan stilzwijgend onderdrukt (een bekend
     * OS-gedrag bij langdurig scherm-uit, op sommige toestellen/OEM-schillen
     * agressiever dan andere). Zonder deze functie bleef de onderliggende
     * coroutine dan voor altijd `isActive`, en omdat
     * `BleConnectionService.onStartCommand()`'s `stillWorking`-check een
     * actieve job als "gezond, niet opnieuw starten" beschouwt, kon zelfs de
     * AlarmManager-wekker (`ConnectionWatchdog.kt`, elke 6 minuten) hier
     * nooit doorheen breken — een tijdelijke OS-scanonderdrukking werd zo
     * een PERMANENTE stilstand.
     *
     * Fix: exact hetzelfde patroon als CareSens Air. Als de transmitter na
     * `SCAN_REARM_INTERVAL_MS` nog steeds niet gevonden is, wordt de scan
     * expliciet gestopt en via `scheduleScanAttempt()` vers herstart (met
     * `ScanRateLimiter` ertussen) — dat forceert een nieuwe
     * `scanner.startScan()`-aanroep, wat Android's eventuele stille
     * onderdrukking van de VORIGE, langlopende scansessie doorbreekt. Plant
     * zichzelf niet opnieuw in (in tegenstelling tot CareSens Air's versie
     * hoeft dat hier niet: `scheduleScanAttempt()` roept via
     * `startConnectScan()` deze functie toch weer opnieuw aan bij elke
     * nieuwe scanpoging, dus de keten blijft vanzelf doorlopen). Stopt
     * zichzelf zodra `resolved` waar is (apparaat gevonden) of
     * `userStopped`/`disconnect()` de sessie afbrak.
     *
     * Bewust ALLEEN hier toegevoegd, niet in `BleConnectionService.kt`'s
     * gedeelde `stillWorking`-check — zie de kdoc-discussie met de
     * gebruiker: CareSens Air heeft dit vangnet zelf al, dus die blijft
     * ongewijzigd en dus stabiel.
     */
    private fun scheduleRearm(
        scope: CoroutineScope,
        appCtx: Context,
        scanner: BluetoothLeScanner,
        callback: ScanCallback,
        deviceAddress: String,
        settings: AppSettings,
        isResolved: () -> Boolean
    ) {
        scope.launch {
            delay(SCAN_REARM_INTERVAL_MS)
            if (!isResolved() && !userStopped) {
                DiagnosticFileLogger.log("DexcomG6: geen apparaat gevonden na ${SCAN_REARM_INTERVAL_MS / 1000}s scannen (sensor slaapt, buiten bereik of Bluetooth/scan geblokkeerd) — scan wordt herstart")
                runCatching { scanner.stopScan(callback) }
                connectScanCallback = null
                scheduleScanAttempt(scope, appCtx, deviceAddress, settings, cooldownMs = 0L)
            }
        }
    }

    private fun backoffAndRetry(scope: CoroutineScope, appCtx: Context, deviceAddress: String, settings: AppSettings) {
        val delayMs = errorBackoffMs
        if (errorBackoffMs < maxErrorBackoffMs) errorBackoffMs += 100
        scheduleScanAttempt(scope, appCtx, deviceAddress, settings, cooldownMs = delayMs)
    }

    /**
     * 25/09/2026 (editor, RONDE 187-vervolg) — zie
     * `sensor/ble/GattExclusivityGate.kt`'s klasse-kdoc voor het volledige
     * "waarom": deze en Dexcom G7's eigen `connectToDevice()` wachten nu
     * allebei op dezelfde gedeelde poort, zodat de twee sloten nooit
     * tegelijk een ACTIEVE GATT-sessie hebben — mirror van de G7-kant, hier
     * ongewijzigd hergebruikt.
     */
    private fun connectToDevice(scope: CoroutineScope, appCtx: Context, device: BluetoothDevice, settings: AppSettings) {
        _connectionState.value = ConnectionState.Connecting(device.address)
        // 05/09/2026 (editor, RONDE 169) — zie het klasse-veld zijn kdoc:
        // elke NIEUWE GATT-poging begint met een schone lei, ongeacht of
        // een eerdere poging (mogelijk lang) geleden wél een meting gaf.
        gotReadingThisAttempt = false
        scope.launch {
            GattExclusivityGate.acquire(slot)
            if (userStopped) {
                GattExclusivityGate.release(slot)
                return@launch
            }
            val callback = GattCallback(scope, settings)
            val gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                device.connectGatt(appCtx, false, callback, BluetoothDevice.TRANSPORT_LE)
            } else {
                device.connectGatt(appCtx, false, callback)
            }
            bluetoothGatt = gatt
        }
    }

    // ============================================================
    // GATT-levenscyclus + protocol-handshake.
    // ============================================================

    /** RONDE 236 — alleen voor het logbestand. */
    private fun bondStateName(state: Int): String = when (state) {
        BluetoothDevice.BOND_NONE -> "geen"
        BluetoothDevice.BOND_BONDING -> "bezig"
        BluetoothDevice.BOND_BONDED -> "gekoppeld"
        else -> state.toString()
    }

    private fun sinceConnectedMs(): Long =
        if (connectedAtElapsedMs > 0L) SystemClock.elapsedRealtime() - connectedAtElapsedMs else -1L

    private inner class GattCallback(
        private val scope: CoroutineScope,
        private val settings: AppSettings
    ) : BluetoothGattCallback() {

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    connectedAtElapsedMs = SystemClock.elapsedRealtime()
                    authReplyReceived = false
                    authChallengeHandled = false
                    authReady = false
                    DiagnosticFileLogger.log(
                        "DexcomG6: verbonden, bondState=${bondStateName(gatt.device.bondState)}"
                    )
                    if (!gatt.requestMtu(185)) {
                        gatt.discoverServices()
                    }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    DiagnosticFileLogger.log("DexcomG6: STATE_DISCONNECTED status=$status device=${gatt.device.address}")
                    if (connectedAtElapsedMs > 0L) {
                        DiagnosticFileLogger.log(
                            "DexcomG6: verbinding duurde ${SystemClock.elapsedRealtime() - connectedAtElapsedMs}ms, " +
                                "antwoord op inlogverzoek=$authReplyReceived, bondState=${bondStateName(gatt.device.bondState)}"
                        )
                        connectedAtElapsedMs = 0L
                    }
                    keepAliveJob?.cancel()
                    resetAuthState()
                    // RONDE 187-vervolg: zie GattExclusivityGate.kt's kdoc —
                    // geeft de gedeelde GATT-poort weer vrij voor de andere
                    // slot, ongeacht de reden van deze disconnect.
                    GattExclusivityGate.release(slot)
                    if (userStopped) {
                        runCatching { gatt.close() }
                        return
                    }
                    val address = gatt.device.address
                    val ctx = appContext
                    runCatching { gatt.close() }
                    bluetoothGatt = null
                    updateConnectionStatusAfterDisconnect()
                    if (ctx != null) {
                        // 05/09/2026 (editor, RONDE 169, KRITIEKE FIX — na
                        // live-melding dat de status heel even "last
                        // connected" toont maar al snel weer "connecting"
                        // wordt, met het vermoeden dat er continu
                        // reconnect-pogingen via bluetooth gedaan worden
                        // terwijl na de laatste connectie gewoon 4 minuten
                        // gewacht kan worden) — logcat bevestigde dit exact: ná een
                        // geslaagde meting (glucose=94.0 om 09:28:57) volgde
                        // een reeks mislukte reconnects (status=19, telkens
                        // binnen ~1s van elkaar, om 09:29:02/03/03/04/05...)
                        // in plaats van de verwachte ~4-5 minuten stilte.
                        //
                        // WAS: `wasSuccessfulRead` keek alleen of er OOIT
                        // een geslaagde meting was binnen de laatste 60s —
                        // dat was WAAR voor elke mislukte poging in die
                        // reeks (de laatste ECHTE meting was en bleef maar
                        // een paar seconden oud), dus koos de code steeds
                        // opnieuw voor de voorspellende
                        // computeReconnectCooldownMs() — die voor DEZE
                        // cyclus toevallig ~0ms voorspelde (de meting kwam
                        // laat in zijn eigen 5-minuten-vak binnen, waardoor
                        // het eerstvolgende rasterpunt maar ~16s later lag).
                        // Zodra die eerste voorspelling faalde (de
                        // transmitter was, zoals verwacht, nog geen 16s
                        // later alweer bereikbaar — status=19), bleef de
                        // oude check diezelfde (inmiddels aantoonbaar
                        // foute) voorspelling telkens herhalen, in plaats
                        // van terug te vallen op een normale backoff —
                        // vandaar de connect-storm van ~1x/seconde.
                        //
                        // NU: `gotReadingThisAttempt` (zie het klasse-veld
                        // en handleGlucoseResult()) maakt expliciet
                        // onderscheid tussen "DEZE poging leverde een
                        // meting op" (vertrouw de voorspelling) en "een
                        // vorige poging leverde ooit een meting op, maar
                        // DEZE poging niet" (val terug op de gewone
                        // groeiende foutmarge-backoff) — een mislukte
                        // reconnect direct na een geslaagde meting valt nu
                        // dus meteen terug op errorBackoffMs i.p.v. dezelfde
                        // mispredictie te blijven herhalen.
                        val cooldown = if (gotReadingThisAttempt) {
                            // 08/08/2026 (editor) — mirror van xDrip+'s
                            // prepareToWakeup(): ná een geslaagde meting NIET
                            // opnieuw meteen scannen, maar voorspellend
                            // wachten tot vlak vóór de volgende ~5-minuten-
                            // meting.
                            // 10/08/2026 (editor, RONDE 86) — zie
                            // computeReconnectCooldownMs()'s kdoc: nu
                            // zelf-corrigerend i.p.v. een kale, permanent
                            // meeschuivende "laatste meting + leadtime"-som.
                            computeReconnectCooldownMs()
                        } else {
                            errorBackoffMs.also { if (errorBackoffMs < maxErrorBackoffMs) errorBackoffMs += 100 }
                        }
                        scheduleScanAttempt(scope, ctx, address, settings, cooldownMs = cooldown)
                    }
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            DiagnosticFileLogger.log("DexcomG6: MTU=$mtu status=$status (+${sinceConnectedMs()}ms)")
            gatt.discoverServices()
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            DiagnosticFileLogger.log("DexcomG6: services gevonden status=$status (+${sinceConnectedMs()}ms)")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                _connectionState.value = ConnectionState.Error("Couldn't discover services (status $status).")
                runCatching { gatt.disconnect() }
                return
            }
            val service = gatt.getService(DexcomG6Protocol.CGM_SERVICE)
            if (service == null) {
                _connectionState.value = ConnectionState.Error("This device doesn't look like a Dexcom G6 transmitter.")
                runCatching { gatt.disconnect() }
                return
            }
            charControl = service.getCharacteristic(DexcomG6Protocol.CONTROL)
            charAuthentication = service.getCharacteristic(DexcomG6Protocol.AUTHENTICATION)
            charBackfill = service.getCharacteristic(DexcomG6Protocol.BACKFILL)

            val authChar = charAuthentication
            if (authChar == null) {
                _connectionState.value = ConnectionState.Error("Authentication characteristic missing.")
                runCatching { gatt.disconnect() }
                return
            }
            enableNotify(gatt, authChar) { startAuth(gatt, authChar) }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            // 09/08/2026 (editor, RONDE 58) — was: status volledig genegeerd,
            // altijd doorgegaan. Nu zichtbaar gelogd (vooral bij een
            // mislukte schrijfactie) — helpt een volgende live-testronde
            // meteen te laten zien of de CCCD-schrijfactie zelf al faalde,
            // i.p.v. pas te zien dat de transmitter de verbinding daarna
            // verbrak zonder duidelijke reden.
            if (status != BluetoothGatt.GATT_SUCCESS) {
                DiagnosticFileLogger.log(
                    "DexcomG6: CCCD write FAILED for ${descriptor.characteristic.uuid} status=$status"
                )
            } else {
                DiagnosticFileLogger.log("DexcomG6: CCCD write ok for ${descriptor.characteristic.uuid}")
            }
            pendingAfterNotifyEnabled.remove(descriptor.characteristic.uuid)?.invoke()
        }

        // 09/08/2026 (editor, RONDE 58) — mirror van CareSensAirDriver.kt's
        // "Round 15 diagnostic: onCharacteristicWrite logging" (zelfde
        // aanpak bleek daar destijds waardevol om een stille write-failure
        // zichtbaar te maken). Vult het gat dat de live-test net blootlegde:
        // zonder dit was er GEEN enkele logregel tussen "CCCD ok" en een
        // eventuele STATE_DISCONNECTED — dus onmogelijk te zien of de
        // auth-aanvraag (of KeepAlive/Control-schrijfacties) daadwerkelijk
        // aankwam bij de transmitter.
        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                DiagnosticFileLogger.log("DexcomG6: write FAILED for ${characteristic.uuid} status=$status")
            } else {
                DiagnosticFileLogger.log("DexcomG6: write ok for ${characteristic.uuid}")
            }
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            handleNotification(gatt, characteristic.uuid, value)
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            // Pre-API33 pad — value zit dan alleen in characteristic.value.
            handleNotification(gatt, characteristic.uuid, characteristic.value ?: return)
        }

        private fun handleNotification(gatt: BluetoothGatt, uuid: java.util.UUID, value: ByteArray) {
            when (uuid) {
                DexcomG6Protocol.AUTHENTICATION -> handleAuthNotification(gatt, value)
                DexcomG6Protocol.CONTROL -> handleControlNotification(value)
                DexcomG6Protocol.BACKFILL -> {
                    DiagnosticFileLogger.log("DexcomG6: backfill bytes=${value.joinToString(",")}")
                    lastBackfillPacketAtMs = System.currentTimeMillis()
                    backfillStream?.push(value)
                }
            }
        }

        private fun handleAuthNotification(gatt: BluetoothGatt, value: ByteArray) {
            val opcode = value.getOrNull(0)?.toInt()?.and(0xff)
            authReplyReceived = true
            DiagnosticFileLogger.log(
                "DexcomG6: auth-melding opcode=$opcode len=${value.size} (+${sinceConnectedMs()}ms)" +
                    if (opcode != 0x03 && opcode != 0x05) " bytes=${value.joinToString(",") { (it.toInt() and 0xff).toString() }}" else ""
            )
            when (opcode) {
                0x03 -> {
                    if (authChallengeHandled) {
                        DiagnosticFileLogger.log("DexcomG6: tweede login-uitdaging genegeerd (al beantwoord)")
                        return
                    }
                    authChallengeHandled = true
                    val challenge = DexcomG6Protocol.parseAuthChallenge(value) ?: return
                    val key = DexcomG6Crypto.deriveKey(transmitterId)
                    val hash = DexcomG6Crypto.calculateChallengeHash(challenge.challenge, key)
                    val response = DexcomG6Protocol.buildAuthChallengeResponse(hash)
                    writeCharacteristic(gatt, charAuthentication!!, response)
                }
                0x05 -> {
                    val status = DexcomG6Protocol.parseAuthStatus(value) ?: return
                    if (authReady) {
                        DiagnosticFileLogger.log("DexcomG6: tweede login-status genegeerd (al ingelogd, authenticated=${status.authenticated})")
                        return
                    }
                    authenticated = status.authenticated
                    bonded = status.bonded
                    DiagnosticFileLogger.log("DexcomG6: auth status authenticated=$authenticated bonded=$bonded")
                    if (!authenticated) {
                        _connectionState.value = ConnectionState.Error("Dexcom G6 authentication failed — check the transmitter ID.")
                        runCatching { gatt.disconnect() }
                        return
                    }
                    if (!bonded) {
                        // Vraag de transmitter een OS-bond te initiëren — mirror
                        // van xDrip+'s PREBOND/BOND-staten.
                        writeCharacteristic(gatt, charAuthentication!!, DexcomG6Protocol.buildBondRequest())
                        pendingAfterBond = { onAuthAndBondReady(gatt) }
                        runCatching { gatt.device.createBond() }
                    } else {
                        authReady = true
                        onAuthAndBondReady(gatt)
                    }
                }
            }
        }

        /** 08/08/2026 (editor, RONDE 56) — start de KeepAlive-taak en de
         *  Control-uitwisseling zodra auth (en bonding, indien nodig) klaar
         *  is — dit vervangt ronde 55's directe `startSession()`-aanroep. */
        private fun onAuthAndBondReady(gatt: BluetoothGatt) {
            startKeepAliveLoop(gatt)
            val controlChar = charControl
            if (controlChar == null) {
                _connectionState.value = ConnectionState.Error("Control characteristic missing.")
                runCatching { gatt.disconnect() }
                return
            }
            enableNotify(gatt, controlChar) {
                scope.launch { runControlSequence(gatt, controlChar) }
            }
        }

        /** RONDE 245 — vraagt de huidige transmittertijd op (opcode 0x24/0x25).
         *  Nodig als stoptijd voor de sessie-stop. `null` bij geen antwoord. */
        private suspend fun requestTransmitterTime(
            gatt: BluetoothGatt,
            controlChar: BluetoothGattCharacteristic
        ): DexcomG6Protocol.TransmitterTimeRx? {
            val timeDeferred = CompletableDeferred<DexcomG6Protocol.TransmitterTimeRx?>()
            pendingTransmitterTimeDeferred = timeDeferred
            writeCharacteristic(gatt, controlChar, DexcomG6Protocol.buildTransmitterTimeRequest())
            val rx = withTimeoutOrNull(TRANSMITTER_TIME_TIMEOUT_MS) { timeDeferred.await() }
            pendingTransmitterTimeDeferred = null
            return rx
        }

        /** 08/08/2026 (editor, RONDE 56) — de kern van de correctie: eerst
         *  (optioneel) een nieuwe sessie starten met een klaarstaande
         *  sensor-code, dan (optioneel, ~elke 8u) de batterij opvragen, dan
         *  ALTIJD een glucosewaarde opvragen — elke stap wacht via een
         *  CompletableDeferred op het bijbehorende antwoord (voltooid door
         *  handleControlNotification), met een timeout die simpelweg naar
         *  disconnect() doorstroomt (de bestaande backoff/reconnect-logica
         *  in onConnectionStateChange handelt de rest af, geen aparte
         *  foutafhandeling hier nodig). */
        private suspend fun runControlSequence(gatt: BluetoothGatt, controlChar: BluetoothGattCharacteristic) {
            // 09/08/2026 (editor, RONDE 70, op verzoek voor een stop-sensor-
            // knop die een stopsignaal zendt, zodat de sensor gestopt kan
            // worden, de transmitter verwijderd, 5 minuten gewacht en weer
            // opgestart) — LOSSTAANDE actie, bewust vóór de pendingCode-
            // combo-flow hieronder: alleen stoppen, GEEN nieuwe sessie
            // starten in dezelfde cyclus (de transmitter wordt fysiek
            // verwijderd en er wordt zelf 5 minuten gewacht, dan pas een nieuwe
            // "Start new sensor" vanuit het bestaande scherm). Zelfde
            // buildSessionStop()/SessionStopRx-machinerie als de bestaande
            // "stop-before-start"-combo hierboven, alleen niet gevolgd door
            // een SessionStart.
            if (settings.consumeDexcomG6PendingStopSensorOnly(slot)) {
                val stopDeferred = CompletableDeferred<DexcomG6Protocol.SessionStopRx?>()
                pendingSessionStopDeferred = stopDeferred
                // RONDE 245 — stoptijd 0 liet de transmitter de sessie NIET stoppen
                // (antwoord was wel "ok"). xDrip+ stuurt de huidige transmittertijd.
                val stopTimeRx = requestTransmitterTime(gatt, controlChar)
                val stopTime = stopTimeRx?.currentTime ?: 0
                DiagnosticFileLogger.log("DexcomG6: standalone stop-sensor stoptijd=$stopTime")
                writeCharacteristic(gatt, controlChar, DexcomG6Protocol.buildSessionStop(stopTime))
                val stopResult = withTimeoutOrNull(SESSION_STOP_TIMEOUT_MS) { stopDeferred.await() }
                pendingSessionStopDeferred = null
                DiagnosticFileLogger.log("DexcomG6: standalone stop-sensor result=$stopResult")
                if (stopResult?.ok == true) {
                    // Sessie-status leegmaken zodat de UI niet langer een
                    // (nu niet meer kloppende) "sensor loopt"-status/warmup-
                    // aftelling toont voor de zojuist gestopte sensor.
                    settings.clearDexcomG6SessionStartConfirmedAtMs(slot)
                    // RONDE 296 — zie AppSettings.setDexcomG6StopConfirmedAtMs()'s kdoc: dit is het
                    // signaal waar DexcomG6RestartWizardScreen.kt op wacht vóórdat het "je mag de
                    // transmitter nu loskoppelen" toont — pas NA deze echte transmitter-bevestiging,
                    // niet meteen bij het indrukken van de stopknop.
                    settings.setDexcomG6StopConfirmedAtMs(slot, System.currentTimeMillis())
                }
                runCatching { gatt.disconnect() }
                return
            }

            val pendingCode = settings.getDexcomG6PendingNewSensorCodeOnce(slot)

            // 22/08/2026 (editor, RONDE 121, herontwerp op verzoek) — de
            // start-sensor-knop moet eerst checken of er een actieve sensor
            // is, dan zelf automatisch het stop-commando zenden en bij de
            // volgende cyclus 5 minuten later het start-commando, en er is
            // gevraagd of het starttijdstip ook uit de transmitter zelf valt
            // af te leiden — VERVANGT de oude "stop-before-start"-combo (Ronde
            // 66/71, t/m Ronde 120 in gebruik): die stuurde Stop ÉN Start
            // binnen DEZELFDE BLE-verbindcyclus, met maar een willekeurige
            // 1500ms-pauze ertussen als marge voor de transmitter om de
            // stop intern te verwerken — de meest waarschijnlijke verklaring
            // voor de herhaalde infoCode=3 "Invalid"-afwijzingen die daarbij
            // bleven optreden (zie
            // DexcomG6Protocol.sessionStartInfoMessage()'s Ronde-120-kdoc).
            //
            // Nu: ÉÉN TransmitterTime-aanvraag (opcode 0x24/0x25, zie
            // DexcomG6Protocol.TransmitterTimeRx's kdoc) per cyclus, ONAF-
            // HANKELIJK van of WIJ zelf ooit een SessionStart bevestigd
            // kregen — precies de bron die xDrip+ zelf gebruikt om een
            // sessie-starttijd te herstellen (Ob1G5StateMachine.java). Twee
            // doelen tegelijk:
            //  (A) staat er een nieuwe-sensor-code klaar (`pendingCode`) én
            //      meldt de transmitter een lopende sessie: stuur ALLEEN de
            //      Stop, verstuur BEWUST geen Start meer in deze cyclus, en
            //      verbreek de verbinding — pas bij de eerstvolgende,
            //      natuurlijke ~5-minuten-herverbinding (SENSOR_PERIOD_MS)
            //      komt de code hier opnieuw langs, vraagt dan opnieuw
            //      TransmitterTime op, en stuurt pas de Start zodra de
            //      transmitter zelf bevestigt dat er geen sessie meer loopt.
            //      Zelf-corrigerend elke cyclus, geen apart "moet ik nog
            //      stoppen?"-vlaggetje meer nodig (de oude
            //      PendingStopBeforeStart-vlag/-methodes in AppSettings.kt
            //      blijven bewust ongewijzigd staan — nog in gebruik door de
            //      losstaande "Stop sensor"-bevestiging in
            //      DexcomG6StatusScreen.kt om klaarstaande status op te
            //      ruimen — alleen niet meer HIER gelezen/gezet).
            //  (B) ongeacht een pendingCode: is er GEEN lokaal bevestigde
            //      sessiestart bekend (sessionStartConfirmedAtMs == null —
            //      "Started"/"End (est.)" staan dan op "—", zie
            //      DexcomG6StatusScreen.kt), vraag dan éénmalig dezelfde
            //      TransmitterTime op om die alsnog te kunnen tonen, ook als
            //      onze eigen SessionStart-poging nooit bevestigd werd. De
            //      sensor-CODE zelf kan hier niet uit afgeleid worden — de
            //      transmitter echoot die nooit terug — dat blijft dus "—"
            //      totdat een geslaagde SessionStart 'm bevestigt.
            //
            // Antwoordt de transmitter niet op de aanvraag (txTime == null,
            // bijv. een firmware die 'm niet kent) dan valt (A) terug op
            // gewoon meteen een Start proberen zonder stop — het gedrag van
            // vóór Ronde 66's stop-voor-start-combo — en blijft (B) simpelweg
            // "—" tonen, precies zoals nu.
            val sessionStartConfirmedAtMsOnceEarly = settings.getDexcomG6SessionStartConfirmedAtMsOnce(slot)
            val needsTransmitterTimeQuery = pendingCode != null || sessionStartConfirmedAtMsOnceEarly == null
            var txTime: DexcomG6Protocol.TransmitterTimeRx? = null
            if (needsTransmitterTimeQuery) {
                val timeDeferred = CompletableDeferred<DexcomG6Protocol.TransmitterTimeRx?>()
                pendingTransmitterTimeDeferred = timeDeferred
                writeCharacteristic(gatt, controlChar, DexcomG6Protocol.buildTransmitterTimeRequest())
                txTime = withTimeoutOrNull(TRANSMITTER_TIME_TIMEOUT_MS) { timeDeferred.await() }
                pendingTransmitterTimeDeferred = null
                DiagnosticFileLogger.log("DexcomG6: transmitterTime query result=$txTime")
                if (txTime != null) {
                    if (txTime.currentTime > 0) settings.setDexcomG6TransmitterAge(slot, txTime.currentTime.toLong() and 0xFFFFFFFFL, System.currentTimeMillis())
                    val realStart = txTime.realSessionStartAtMs(System.currentTimeMillis())
                    if (realStart != null) {
                        settings.setDexcomG6SessionStartConfirmedAtMs(slot, realStart)
                    } else if (sessionStartConfirmedAtMsOnceEarly != null) {
                        // Transmitter meldt GEEN lopende sessie (meer),
                        // terwijl wij nog een bevestigde start hadden staan
                        // — die is dus stale (bijv. extern gestopt); wissen
                        // voorkomt een verouderde "Started"/"End" voor een
                        // sessie die niet meer bestaat.
                        settings.clearDexcomG6SessionStartConfirmedAtMs(slot)
                    }
                }
            }

            if (pendingCode == null || txTime == null || !txTime.sessionInProgress) consecutiveAutoStops = 0
            if (pendingCode != null && txTime != null && txTime.sessionInProgress && consecutiveAutoStops >= MAX_AUTO_STOP_ATTEMPTS) {
                DiagnosticFileLogger.log("DexcomG6: stop heeft ${consecutiveAutoStops}x niet gewerkt (transmitter meldt nog steeds een sessie) — geen nieuwe stop, start wordt direct geprobeerd")
            }
            if (pendingCode != null && txTime != null && txTime.sessionInProgress && consecutiveAutoStops < MAX_AUTO_STOP_ATTEMPTS) {
                consecutiveAutoStops++
                val stopDeferred = CompletableDeferred<DexcomG6Protocol.SessionStopRx?>()
                pendingSessionStopDeferred = stopDeferred
                // dexTime=0: zelfde bewuste vereenvoudiging als de
                // sessie-start hieronder (die ook al langer met dexTime=0
                // werkt) — een striktere, transmitter-relatieve dex-tijd
                // wordt hier evenmin apart bijgehouden.
                // RONDE 245 — stoptijd = huidige transmittertijd (0 werkte niet).
                writeCharacteristic(gatt, controlChar, DexcomG6Protocol.buildSessionStop(txTime.currentTime))
                val stopResult = withTimeoutOrNull(SESSION_STOP_TIMEOUT_MS) { stopDeferred.await() }
                pendingSessionStopDeferred = null
                DiagnosticFileLogger.log("DexcomG6: new-sensor auto-stop-active-session result=$stopResult")
                if (stopResult?.ok == true) {
                    settings.clearDexcomG6SessionStartConfirmedAtMs(slot)
                }
                // 22/08/2026 (editor, RONDE 121) — zie
                // AppSettings.setDexcomG6LastAutoStopAtMs()'s kdoc: voor de
                // "bezig met automatisch stoppen"-status in
                // dexcomG6StatusText(), i.p.v. het generieke "Sending
                // sensor start…" te tonen tijdens dit tussenmoment.
                settings.setDexcomG6LastAutoStopAtMs(slot, System.currentTimeMillis())
                // 22/08/2026 (editor, RONDE 123, CRITICAL FIX — zie
                // TransmitterTimeRx.sessionInProgress's kdoc voor de eerste
                // helft van dezelfde live-melding) — deze cyclus keert hier
                // terug ZONDER ooit de verplichte glucose-aanvraag verderop
                // in deze functie te bereiken, dus zonder deze regel bleef
                // `lastSuccessfulConnectionAtMs` op zijn oude (of `null`)
                // waarde staan. `onConnectionStateChange`'s STATE_DISCONNECTED-
                // tak leest die waarde om te bepalen of dit een "geslaagde
                // cyclus" was (voorspellende ~5-minuten-cooldown,
                // computeReconnectCooldownMs()) of een "mislukking"
                // (oplopende foutenbackoff, 1-10s) — zonder deze regel werd
                // een BEWUSTE, geslaagde auto-stop dus steeds als mislukking
                // behandeld, wat een reconnect-storm gaf van elke ~6-10s
                // i.p.v. de bedoelde ~5 minuten. Deze regel markeert de
                // cyclus als geslaagd, exact zoals handleGlucoseResult() dat
                // ook doet (inclusief dezelfde cadenceAnchorAtMs-init, voor
                // het geval dit toevallig de allereerste geslaagde cyclus
                // ooit is).
                val nowMsAutoStop = System.currentTimeMillis()
                lastSuccessfulConnectionAtMs = nowMsAutoStop
                if (cadenceAnchorAtMs == null) cadenceAnchorAtMs = nowMsAutoStop
                // 05/09/2026 (editor, RONDE 169) — zie STATE_DISCONNECTED's
                // nieuwe kdoc: sinds deze ronde bepaalt `gotReadingThisAttempt`
                // (niet meer de kale recentheid van `lastSuccessfulConnectionAtMs`)
                // of de voorspellende cooldown vertrouwd wordt. Zonder deze
                // regel zou een BEWUSTE, geslaagde auto-stop-cyclus (exact
                // dezelfde situatie als Ronde 123 hierboven al bedoelde te
                // dekken) na deze ronde per ongeluk weer als "mislukking"
                // behandeld worden — dezelfde reconnect-storm terug, maar nu
                // via een ander pad.
                gotReadingThisAttempt = true
                // pendingCode blijft bewust STAAN (niet gewist) — de
                // volgende, APARTE verbindcyclus pakt 'm hierboven gewoon
                // weer op en stuurt dan (na een verse TransmitterTime-check)
                // pas de daadwerkelijke Start.
                runCatching { gatt.disconnect() }
                return
            }

            if (pendingCode != null) {
                val deferred = CompletableDeferred<DexcomG6Protocol.SessionStartRx?>()
                pendingSessionStartDeferred = deferred
                val nowSec = (System.currentTimeMillis() / 1000L).toInt()
                // 22/08/2026 (editor, RONDE 124, poging — op verzoek na
                // live-melding dat de starttijd niet klopte en de
                // teruggekomen info niet correct was; logcat toonde
                // infoCode=3 "Invalid"
                // OOK op een compleet verse poging, zónder dat er in
                // diezelfde cyclus net gestopt was — dat ondermijnt de
                // eerdere "te snel na een stop"-hypothese, zie de kdoc bij
                // sessionStartInfoMessage() in DexcomG6Protocol.kt) — was
                // hardcoded `0` voor dexTime (transmitter-relatieve tijd,
                // NIET Unix-tijd, zie buildSessionStart()'s eigen kdoc:
                // "seconden sinds transmitter-activatie"). Deze transmitter
                // loopt inmiddels >1,1 miljoen seconden (~13 dagen); een
                // dexTime van 0 zou dan een sessie "vanaf transmitter-
                // activatie" claimen, ver in het (transmitter-interne)
                // verleden — een plausibele reden voor "Invalid". Nu we
                // sowieso al een TransmitterTime opvragen vóór elke
                // SessionStart-poging (zie hierboven), is de ECHTE
                // transmitter-relatieve tijd (`txTime.currentTime`)
                // beschikbaar zonder extra BLE-round-trip — dat gebruiken
                // i.p.v. de vaste 0. Nog NIET bevestigd dat dit de
                // daadwerkelijke oorzaak is (kan ook iets anders zijn) —
                // eerstvolgende live-poging moet dit uitwijzen; bij een
                // ontbrekende TransmitterTime-respons blijft `0` de
                // terugval (identiek oud gedrag, geen regressie).
                val dexTime = txTime?.currentTime ?: 0
                val message = runCatching { DexcomG6Protocol.buildSessionStart(dexTime, nowSec, pendingCode) }
                    .onFailure { DiagnosticFileLogger.log("DexcomG6: invalid pending sensor code, dropping it: $it") }
                    .getOrNull()
                if (message == null) {
                    settings.clearDexcomG6PendingNewSensorCode(slot)
                } else {
                    writeCharacteristic(gatt, controlChar, message)
                    val result = withTimeoutOrNull(SESSION_START_TIMEOUT_MS) { deferred.await() }
                    pendingSessionStartDeferred = null
                    DiagnosticFileLogger.log("DexcomG6: new-sensor session start result=$result")
                    // 22/08/2026 (editor, RONDE 120) — zie AppSettings.kt's
                    // dexcomG6LastSessionStartInfoCode/AttemptAtMs kdoc: laat
                    // dexcomG6StatusText() de ECHTE afwijzingsreden tonen
                    // i.p.v. een vaste aanname, en "voor het laatst geprobeerd
                    // om HH:mm" — vóór de ok/mislukking-tak hieronder, zodat
                    // het tijdstip er ook staat als result null is (timeout,
                    // geen respons).
                    settings.setDexcomG6LastSessionStartAttemptAtMs(slot, System.currentTimeMillis())
                    if (result?.ok == true) {
                        settings.clearDexcomG6PendingNewSensorCode(slot)
                        // 09/08/2026 (editor, RONDE 65, op verzoek — xDrip-
                        // stijl "sensor started" + resterende warmup-tijd) —
                        // dit is het bevestigde moment, zie
                        // Keys.DEXCOM_G6_SESSION_START_CONFIRMED_AT_MS's kdoc
                        // en dexcomG6StatusText() in DexcomG6StatusScreen.kt.
                        settings.setDexcomG6SessionStartConfirmedAtMs(slot, System.currentTimeMillis())
                        // RONDE 271 (op verzoek: "de echte einde melding die mag bij elke nieuwe
                        // sensor activatie in de agenda komen") — draagtijd: het door de
                        // transmitter zelf gerapporteerde getal als dat bekend is (stock G6, zie
                        // dexcomG6TypicalSensorDays's kdoc), anders de Anubis-terugval
                        // (dexcomG6ExpectedLifespanDays, default 14d) — zelfde bron die
                        // computeBreakOutDecayFactor() elders al voor dit doel gebruikt.
                        // RONDE 274 (toen toegevoegd, RONDE 301 weer teruggedraaid op verzoek:
                        // "dat is verkeerd uitgelegd... bij de anubis hebben we daar nog speciaal
                        // een instelling voor gemaakt die de gemiddelde eind duur aangeeft") — de
                        // uitsluiting hieronder gebruikte de Anubis-terugval (dexcomG6ExpectedLifespanDays)
                        // al om `days` te berekenen, maar sloeg de aanroep daarna toch over voor
                        // Anubis — precies de instelling die voor dit doel bestaat werd zo nooit
                        // gebruikt. Nu: altijd aanroepen zodra er een `days`-waarde bekend is
                        // (gerapporteerd óf de gebruiker's eigen schatting), voor elk
                        // transmittertype.
                        appContext?.let { ctx ->
                            val days = settings.getDexcomG6TypicalSensorDaysOnce(slot)
                                ?: settings.getDexcomG6ExpectedLifespanDaysOnce(slot)
                            SensorEndOfWearScheduler.scheduleIfNeeded(
                                ctx, settings, slot, "Dexcom G6",
                                System.currentTimeMillis() + days * 24L * 60 * 60 * 1000
                            )
                        }
                        // 09/08/2026 (editor, RONDE 69) — zie
                        // Keys.DEXCOM_G6_LAST_CONFIRMED_SENSOR_CODE's kdoc:
                        // bewaart de code van de HUIDIGE sensor voor de
                        // sensor-infotabel, ook nadat de pending-code
                        // hierboven al gewist is.
                        settings.setDexcomG6LastConfirmedSensorCode(slot, pendingCode)
                        settings.resetDexcomG6SessionStartFailCount(slot)
                    } else {
                        // 09/08/2026 (editor, RONDE 66, CORRECTIE — zie
                        // DexcomG6Protocol.parseSessionStart()'s kdoc) — bij
                        // een mislukking (inclusief `alreadyStarted`,
                        // infoCode 0x02) laten we de code bewust STAAN (niet
                        // wissen): bij een getypfout kan de gebruiker 'm zo
                        // gewoon herzien via hetzelfde scherm.
                        //
                        // 22/08/2026 (editor, RONDE 121, VERVALT — zie de
                        // grote kdoc bovenaan dit blok) — t/m Ronde 120 werd
                        // hier het "stop-before-start"-vlaggetje opnieuw
                        // gezet zodat de VOLGENDE poging automatisch weer
                        // eerst stopte; dat is nu overbodig, want elke
                        // cyclus vraagt TransmitterTime zelf al opnieuw op
                        // (zie boven) i.p.v. op een lokaal vlaggetje te
                        // vertrouwen dat maar één keer geraadpleegd wordt.
                        settings.incrementDexcomG6SessionStartFailCount(slot)
                        // 22/08/2026 (editor, RONDE 120) — de RAUWE infoCode
                        // (null bij een timeout/geen respons) voor
                        // dexcomG6StatusText()'s nieuwe, code-gebaseerde
                        // reden — zie DexcomG6Protocol.sessionStartInfoMessage()'s
                        // kdoc voor de aanleiding (deze transmitter gaf keer
                        // op keer info=3 "Invalid" terug, niet info=2
                        // "already active" zoals de oude, vaste tekst
                        // aannam).
                        settings.setDexcomG6LastSessionStartInfoCode(slot, result?.infoCode)
                    }
                }
            }

            // 09/08/2026 (editor, RONDE 66) — zie Keys.DEXCOM_G6_WARMUP_SECONDS's
            // kdoc: eenmalig (met een terughoudende hertry-interval bij geen
            // antwoord) de ECHTE opwarmtijd + sensor-levensduur bij de
            // transmitter zelf opvragen, i.p.v. een vaste aanname — werkt zo
            // voor elke transmitter-variant (standaard G6, G6+, een
            // getweakte Anubis).
            //
            // 09/08/2026 (editor, RONDE 70, CORRECTIE — na live-test: warmup
            // bleef "0m" tonen, ook na het installeren van ronde 69's fix) —
            // `== null` alleen was niet genoeg: vóór ronde 69 kon een NIET-
            // exact-9-byte 0x53-antwoord al een (onbetrouwbare) warmupSeconds
            // van 0 hebben weggeschreven — dat 0-getal overleeft een app-
            // update gewoon (DataStore, zie eerdere kdoc's over dit gedrag)
            // en werd door ronde 69's eigen fix niet met terugwerkende kracht
            // ongeldig gemaakt. Een ECHTE warmup-duur is nooit 0 seconden
            // (zelfs Anubis' ~50 minuten is nog altijd honderden seconden),
            // dus `<= 0` is een veilig, betrouwbaar signaal voor "dit is een
            // stale/onbetrouwbare waarde uit een vorige, gebugde ronde,
            // opnieuw opvragen" — zonder enige losse migratie-/versievlag
            // nodig te hebben.
            if ((settings.getDexcomG6WarmupSecondsOnce(slot) ?: 0) <= 0) {
                val lastQuery = settings.getDexcomG6LastVersion2QueryAtMsOnce(slot)
                val queryStale = lastQuery == null ||
                    System.currentTimeMillis() - lastQuery > VERSION_REQUEST2_RETRY_INTERVAL_MS
                if (queryStale) {
                    settings.setDexcomG6LastVersion2QueryAtMs(slot, System.currentTimeMillis())
                    val deferred = CompletableDeferred<DexcomG6Protocol.VersionRequest2Rx?>()
                    pendingVersionRequest2Deferred = deferred
                    writeCharacteristic(gatt, controlChar, DexcomG6Protocol.buildVersionRequest2())
                    val version2 = withTimeoutOrNull(VERSION_REQUEST2_TIMEOUT_MS) { deferred.await() }
                    pendingVersionRequest2Deferred = null
                    if (version2 != null) {
                        DiagnosticFileLogger.log(
                            "DexcomG6: version2 warmupSeconds=${version2.warmupSeconds} typicalSensorDays=${version2.typicalSensorDays}"
                        )
                        settings.setDexcomG6WarmupCapability(slot, version2.warmupSeconds, version2.typicalSensorDays)
                    } else {
                        DiagnosticFileLogger.log("DexcomG6: version2 request timed out or unsupported")
                    }
                }
            }

            val lastBatteryQuery = settings.getDexcomG6LastBatteryQueryAtMsOnce(slot)
            val batteryStale = lastBatteryQuery == null ||
                System.currentTimeMillis() - lastBatteryQuery > BATTERY_QUERY_INTERVAL_MS
            if (batteryStale) {
                // RONDE 217 — transmitter-leeftijd (levensduur ~90 dagen) mee
                // verversen op hetzelfde 8-uurs ritme als de batterij-query,
                // tenzij de TransmitterTime hierboven al is uitgelezen.
                if (txTime == null) {
                    val ageDeferred = CompletableDeferred<DexcomG6Protocol.TransmitterTimeRx?>()
                    pendingTransmitterTimeDeferred = ageDeferred
                    writeCharacteristic(gatt, controlChar, DexcomG6Protocol.buildTransmitterTimeRequest())
                    val ageRx = withTimeoutOrNull(TRANSMITTER_TIME_TIMEOUT_MS) { ageDeferred.await() }
                    pendingTransmitterTimeDeferred = null
                    if (ageRx != null && ageRx.currentTime > 0) {
                        DiagnosticFileLogger.log("DexcomG6: transmitter-leeftijd=${(ageRx.currentTime.toLong() and 0xFFFFFFFFL) / 86400} dagen")
                        settings.setDexcomG6TransmitterAge(slot, ageRx.currentTime.toLong() and 0xFFFFFFFFL, System.currentTimeMillis())
                    } else {
                        DiagnosticFileLogger.log("DexcomG6: transmitter-leeftijd query zonder antwoord")
                    }
                }
                val deferred = CompletableDeferred<DexcomG6Protocol.BatteryInfoRx?>()
                pendingBatteryDeferred = deferred
                writeCharacteristic(gatt, controlChar, DexcomG6Protocol.buildBatteryInfoRequest())
                val battery = withTimeoutOrNull(BATTERY_TIMEOUT_MS) { deferred.await() }
                pendingBatteryDeferred = null
                if (battery != null) {
                    DiagnosticFileLogger.log("DexcomG6: battery voltageA=${battery.voltageA} voltageB=${battery.voltageB} temp=${battery.temperatureC}")
                    settings.setDexcomG6BatteryInfo(slot, 
                        battery.voltageA, battery.voltageB, battery.temperatureC, System.currentTimeMillis()
                    )
                } else {
                    DiagnosticFileLogger.log("DexcomG6: battery query timed out")
                }
            }

            val glucoseDeferred = CompletableDeferred<DexcomG6Protocol.GlucoseRx?>()
            pendingGlucoseDeferred = glucoseDeferred
            writeCharacteristic(gatt, controlChar, DexcomG6Protocol.buildGlucoseRequest())
            val glucose = withTimeoutOrNull(GLUCOSE_TIMEOUT_MS) { glucoseDeferred.await() }
            pendingGlucoseDeferred = null
            if (glucose != null) {
                // 09/08/2026 (editor, RONDE 74, op verzoek — zie
                // DexcomG6CalibrationState.kt's dexcomG6FallbackWarmupSeconds()-
                // kdoc) — deze drie waarden hier ophalen (runControlSequence is
                // al een suspend fun, handleGlucoseResult zelf niet) en
                // doorgeven, i.p.v. handleGlucoseResult zelf suspend te maken.
                val warmupSecondsOnce = settings.getDexcomG6WarmupSecondsOnce(slot)
                val typicalSensorDaysOnce = settings.getDexcomG6TypicalSensorDaysOnce(slot)
                val sessionStartConfirmedAtMsOnce = settings.getDexcomG6SessionStartConfirmedAtMsOnce(slot)

                // RONDE 236 — gemiste metingen achteraf ophalen. Alleen als de live
                // meting bruikbaar is en er sinds de vorige verwerkte meting meer dan
                // ~7 minuten zit. De backfill komt vóór de live meting, zodat de
                // metingen in de juiste volgorde binnenkomen.
                val receivedAtMs = System.currentTimeMillis()
                val readingAtMs = stableReadingTimeMs(glucose.dexTimestamp, receivedAtMs)
                val liveState = DexcomG6CalibrationState.fromRaw(glucose.stateRaw)
                val liveUsable = liveState.usableGlucose() || liveState.insufficientCalibration()
                val newDex = glucose.dexTimestamp
                val lastDex = settings.getDexcomG6LastGlucoseDexTimeOnce(slot)?.toInt()
                val gapSec = if (lastDex != null && newDex > lastDex) newDex - lastDex else 0
                var storeNewDexTime = liveUsable
                if (liveUsable && lastDex != null && gapSec > BACKFILL_GAP_TRIGGER_SEC) {
                    DiagnosticFileLogger.log("DexcomG6: gat van ${gapSec}s sinds de vorige meting, backfill wordt opgevraagd")
                    val ok = runCatching { runBackfill(gatt, lastDex, newDex, readingAtMs) }
                        .onFailure { DiagnosticFileLogger.log("DexcomG6: backfill gaf een fout: $it") }
                        .getOrDefault(false)
                    if (ok) {
                        backfillFailCount = 0
                    } else {
                        backfillFailCount++
                        if (backfillFailCount >= BACKFILL_MAX_FAILS) {
                            DiagnosticFileLogger.log("DexcomG6: backfill mislukte ${backfillFailCount}x, dit gat wordt overgeslagen")
                            backfillFailCount = 0
                        } else {
                            storeNewDexTime = false // volgende cyclus opnieuw proberen
                        }
                    }
                }
                handleGlucoseResult(
                    gatt, glucose,
                    warmupSecondsOnce, typicalSensorDaysOnce, sessionStartConfirmedAtMsOnce,
                    receivedAtMs, readingAtMs
                )
                if (storeNewDexTime && (lastDex == null || newDex != lastDex)) {
                    settings.setDexcomG6LastGlucoseDexTime(slot, newDex.toLong() and 0xFFFFFFFFL)
                }
            } else {
                DiagnosticFileLogger.log("DexcomG6: glucose request timed out")
                runCatching { gatt.disconnect() }
            }
        }

        /**
         * RONDE 237 — geeft een stabiele meettijd voor de live meting.
         * Meettijd = dexTime + het kleinste recente verschil (ontvangsttijd - dexTime).
         * Zo komen de metingen precies 5 minuten uit elkaar, ook als de verbinding
         * de ene keer snel en de andere keer traag is. De tijd is nooit later dan
         * de ontvangsttijd. Bij een andere transmitter of een terugspringende
         * dexTime, of als het verschil te groot wordt, begint de lijst opnieuw.
         */
        private fun stableReadingTimeMs(dexTime: Int, receivedAtMs: Long): Long {
            val offset = receivedAtMs - dexTime.toLong() * 1000L
            val lastDex = lastOffsetDexTime
            if (lastDex != null && dexTime < lastDex) recentDexClockOffsetsMs.clear()
            lastOffsetDexTime = dexTime
            val smallest = recentDexClockOffsetsMs.minOrNull()
            if (smallest != null && (offset - smallest > DEX_OFFSET_MAX_SPREAD_MS || smallest - offset > DEX_OFFSET_MAX_SPREAD_MS)) {
                recentDexClockOffsetsMs.clear()
            }
            recentDexClockOffsetsMs.addLast(offset)
            while (recentDexClockOffsetsMs.size > DEX_OFFSET_HISTORY) recentDexClockOffsetsMs.removeFirst()
            val best = recentDexClockOffsetsMs.min()
            val result = dexTime.toLong() * 1000L + best
            DiagnosticFileLogger.log(
                "DexcomG6: meettijd vastgezet op dexTime=$dexTime: ${receivedAtMs - result} ms vóór ontvangst " +
                    "(${recentDexClockOffsetsMs.size} metingen in de lijst)"
            )
            return result
        }

        /**
         * RONDE 236 — vraagt de G6 om de metingen tussen [lastDex] en [currentDex]
         * en geeft die als gewone metingen door (oud naar nieuw). Geeft `true` als
         * de transmitter antwoordde en de data (indien er was) is verwerkt.
         * Zie [DexcomG6Backfill] voor het protocol en de controles.
         */
        private suspend fun runBackfill(gatt: BluetoothGatt, lastDex: Int, currentDex: Int, receivedAtMs: Long): Boolean {
            val backfillCharacteristic = charBackfill
            val controlCharacteristic = charControl
            if (backfillCharacteristic == null || controlCharacteristic == null) {
                DiagnosticFileLogger.log("DexcomG6: backfill niet mogelijk, characteristic ontbreekt")
                return false
            }
            val stream = DexcomG6Backfill.Stream()
            backfillStream = stream
            lastBackfillPacketAtMs = 0L
            try {
                val cccdDone = CompletableDeferred<Unit>()
                enableNotify(gatt, backfillCharacteristic, useIndication = false) { cccdDone.complete(Unit) }
                if (withTimeoutOrNull(BACKFILL_CCCD_TIMEOUT_MS) { cccdDone.await() } == null) {
                    DiagnosticFileLogger.log("DexcomG6: backfill, aanmelden op het datakanaal duurde te lang")
                    return false
                }
                val startDex = maxOf(lastDex - 60, currentDex - BACKFILL_MAX_AGE_SEC, 1)
                val statusDeferred = CompletableDeferred<DexcomG6Backfill.StatusRx?>()
                pendingBackfillStatusDeferred = statusDeferred
                DiagnosticFileLogger.log("DexcomG6: backfill verzoek van dexTime $startDex tot $currentDex")
                writeCharacteristic(gatt, controlCharacteristic, DexcomG6Protocol.buildBackfillRequest(startDex, currentDex))
                val status = withTimeoutOrNull(BACKFILL_STATUS_TIMEOUT_MS) { statusDeferred.await() }
                pendingBackfillStatusDeferred = null
                if (status == null) {
                    DiagnosticFileLogger.log("DexcomG6: backfill, geen (geldig) antwoord van de transmitter")
                    return false
                }
                DiagnosticFileLogger.log(
                    "DexcomG6: backfill antwoord status=${status.status} backfillStatus=${status.backfillStatus} " +
                        "van=${status.startTime} tot=${status.endTime} lengte=${status.bufferLength}"
                )
                if (status.bufferLength <= 0) return true

                val waitStartedAt = System.currentTimeMillis()
                while (System.currentTimeMillis() - waitStartedAt < BACKFILL_DATA_TIMEOUT_MS) {
                    delay(200)
                    if (stream.byteCount >= status.bufferLength) break
                    val lastPacketAt = lastBackfillPacketAtMs
                    if (lastPacketAt > 0L && System.currentTimeMillis() - lastPacketAt > BACKFILL_IDLE_MS) break
                }
                DiagnosticFileLogger.log(
                    "DexcomG6: backfill data ontvangen: ${stream.byteCount} bytes in ${stream.packetCount} pakketten " +
                        "(verwacht ${status.bufferLength}), buiten volgorde=${stream.outOfSequence}, geen backfill=${stream.ignoredNonBackfill}"
                )
                if (stream.packetCount == 0) return false

                val records = DexcomG6Backfill.decode(stream.bytes())
                DiagnosticFileLogger.log("DexcomG6: backfill bevat ${records.size} records")
                val chosen = DexcomG6Backfill.selectNew(records, lastDex, currentDex, BACKFILL_MAX_AGE_SEC)
                for (r in chosen) {
                    val timestampMs = receivedAtMs - (currentDex - r.dexTime) * 1000L
                    val trend = DexcomG6Protocol.trendByteToMgdlPerMin(r.trendRaw)
                    DiagnosticFileLogger.log(
                        "DexcomG6: backfill meting dexTime=${r.dexTime} glucose=${r.glucoseMgdl} " +
                            "staat=${r.stateRaw} trend=${r.trendRaw} tijd=$timestampMs"
                    )
                    _readings.emit(
                        GlucoseReading(
                            glucoseMgdl = r.glucoseMgdl.toDouble(),
                            trendMgdlPerMin = trend,
                            timestampMs = timestampMs,
                            sensorStartedAtMs = sensorStartedAtMs,
                            sensorType = SensorType.DEXCOM_G6
                        )
                    )
                }
                DiagnosticFileLogger.log("DexcomG6: backfill klaar, ${chosen.size} van ${records.size} records gebruikt")
                return true
            } finally {
                backfillStream = null
                pendingBackfillStatusDeferred = null
            }
        }

        private fun handleControlNotification(value: ByteArray) {
            val opcode = value.getOrNull(0)?.toInt()?.and(0xff)
            when (opcode) {
                0x27 -> pendingSessionStartDeferred?.complete(DexcomG6Protocol.parseSessionStart(value))
                0x29 -> pendingSessionStopDeferred?.complete(DexcomG6Protocol.parseSessionStop(value))
                0x31, 0x4f -> pendingGlucoseDeferred?.complete(DexcomG6Protocol.parseAnyGlucose(value))
                0x22, 0x23 -> pendingBatteryDeferred?.complete(DexcomG6Protocol.parseBatteryInfo(value))
                // 09/08/2026 (editor, RONDE 68, CORRECTIE — zie
                // DexcomG6Protocol.parseVersionRequest2()'s kdoc) — het
                // antwoord op de 0x52-aanvraag komt NIET betrouwbaar altijd
                // op hetzelfde opcode terug: sommige transmitters echoën
                // 0x52 ("long form", 15 bytes), andere antwoorden met 0x53
                // ("short form", 9 bytes) — allebei geldige antwoorden op
                // dezelfde aanvraag, alleen 0x52 werd tot ronde 67 herkend,
                // waardoor een 0x53-antwoord stilzwijgend genegeerd werd.
                0x52, 0x53 -> {
                    // 09/08/2026 (editor, RONDE 71, diagnostisch — na live-
                    // test: `warmupSeconds` blijft voor deze specifieke
                    // Anubis-transmitter onbekend, ook na meerdere
                    // hertry-pogingen, terwijl `typicalSensorDays` uit
                    // hetzelfde antwoord WEL steeds gevuld raakt) — dat
                    // patroon kan alleen als het 0x53-"short form"-antwoord
                    // structureel NIET de exacte 9-byte lengte heeft die
                    // parseVersionRequest2() als voorwaarde stelt (zie die
                    // functie's kdoc, xDrip+'s eigen "type2"-definitie). Ruwe
                    // lengte+bytes loggen (nog vóór het parsen) geeft de
                    // eerstvolgende diagnostic-log het concrete bewijs om dit
                    // definitief vast te stellen i.p.v. te blijven gokken.
                    DiagnosticFileLogger.log(
                        "DexcomG6: version2 raw opcode=0x${opcode?.toString(16)} len=${value.size} bytes=${value.joinToString(",") { (it.toInt() and 0xff).toString() }}"
                    )
                    pendingVersionRequest2Deferred?.complete(DexcomG6Protocol.parseVersionRequest2(value))
                }
                // 22/08/2026 (editor, RONDE 121) — antwoord op
                // buildTransmitterTimeRequest(), zie
                // DexcomG6Protocol.TransmitterTimeRx's kdoc.
                0x25 -> pendingTransmitterTimeDeferred?.complete(DexcomG6Protocol.parseTransmitterTime(value))
                // RONDE 236 — antwoord op het backfill-verzoek (zie DexcomG6Backfill).
                0x51 -> {
                    DiagnosticFileLogger.log("DexcomG6: backfill-antwoord bytes=${value.joinToString(",") { (it.toInt() and 0xff).toString() }}")
                    pendingBackfillStatusDeferred?.complete(DexcomG6Backfill.parseStatus(value))
                }
                else -> DiagnosticFileLogger.log("DexcomG6: unhandled Control opcode=$opcode bytes=${value.joinToString(",")}")
            }
        }

        /**
         * 09/08/2026 (editor, RONDE 69, CRITICAL FIX — na live-test: BG bleef
         * op 0,3 mmol/L hangen, erratisch verloop, geen echte hypo) — tot
         * deze ronde werd `rx.glucoseMgdl` ONVOORWAARDELIJK opgeslagen/
         * gebroadcast, ongeacht `rx.stateRaw` (het kalibratiebyte). Terug
         * nagekeken in xDrip+'s eigen `BaseGlucoseRxMessage.usable()` en
         * `Ob1G5StateMachine.processGlucoseRxMessage()`: xDrip+ maakt ALLEEN
         * een BgReading aan wanneer `DexcomG6CalibrationState.usableGlucose()`
         * (staat == Ok of NeedsCalibration) of `insufficientCalibration()`
         * waar is — in ELKE andere staat (WarmingUp, NeedsFirstCalibration,
         * een van de Failed/Stopped-varianten, ...) is het meegestuurde getal
         * GEEN echte meting, vaak letterlijk een intern statuscode-getal (zie
         * DexcomG6CalibrationState.usableGlucose()'s kdoc). Nu: dezelfde
         * gate — buiten een bruikbare staat wordt er simpelweg GEEN reading
         * aangemaakt (net als xDrip+, dat hier bewust een gat in de
         * grafiek laat i.p.v. een verzonnen/foutief getal te tonen).
         *
         * 09/08/2026 (editor, RONDE 74, op verzoek dat waarden pas getoond
         * mogen worden resp. 30 en 60 minuten nadat de sensor volgens de info
         * in het overzicht gestart is, n.a.v. een live-screenshot met een
         * fysiek onwaarschijnlijke sprong van ~2 naar 16 mmol/L amper 8
         * minuten na een bevestigde sensorstart) — BOVENOP de kalibratie-
         * byte-gate hierboven (ronde 69) kwam een TWEEDE, onafhankelijke
         * gate: een fallback-opwarmtijd die alleen actief was zonder een
         * bruikbare, door de transmitter zelf opgegeven `warmupSeconds`.
         *
         * 04/09/2026 (editor, RONDE 166, op verzoek) — de app moet bij de G6
         * altijd minimaal 30 minuten aanhouden, maar als er wel waarden
         * binnenkomen moeten die gewoon getoond worden, ondanks dat er ook
         * een warming-up-signaal wordt meegegeven — deze gate vervangen door twee simpelere, los van
         * Anubis/Original-classificatie werkende regels (zie
         * DexcomG6CalibrationState.kt's uitgebreide kdoc bij
         * [MINIMUM_WARMUP_SECONDS_ALWAYS] voor de volledige achtergrond +
         * de eerlijke kanttekening over de resterende onzekerheid):
         * 1) ONVOORWAARDELIJK minimaal [MINIMUM_WARMUP_SECONDS_ALWAYS] (30
         *    min) sinds de bevestigde sessionStart, ongeacht transmitter-
         *    type en ongeacht wat de transmitter zelf als `warmupSeconds`
         *    opgeeft — de oude gate liet dat laatste namelijk VOLLEDIG
         *    ongemoeid als de transmitter een eigen waarde teruggaf, wat
         *    dus feitelijk 0 minuten kon betekenen.
         * 2) Ná die 30 minuten wordt een meting ook geaccepteerd als de
         *    staat nog "WarmingUp" is, MITS het getal niet één van Dexcom's
         *    gereserveerde lage statuscodes is ([DEXCOM_RESERVED_
         *    STATUS_CODES_MGDL]) — vóór deze ronde werd een WarmingUp-
         *    gemarkeerde meting altijd volledig genegeerd.
         * `warmupSeconds`/`typicalSensorDays` worden hier niet meer voor de
         * gate zelf gebruikt (wel nog meegelogd, zie onderaan deze functie,
         * voor diagnose) — puur voor het "Warmup"-infoveld en het "Type"-
         * label op DexcomG6StatusScreen.kt blijven ze relevant.
         */
        private fun handleGlucoseResult(
            gatt: BluetoothGatt,
            rx: DexcomG6Protocol.GlucoseRx,
            warmupSeconds: Int?,
            typicalSensorDays: Int?,
            sessionStartConfirmedAtMs: Long?,
            // RONDE 236 — moment waarop de meting binnenkwam (kan eerder zijn dan
            // nu als er eerst backfill is opgehaald).
            receivedAtMs: Long = System.currentTimeMillis(),
            // RONDE 237 — meettijd die naar AAPS gaat (zie stableReadingTimeMs).
            readingAtMs: Long = receivedAtMs
        ) {
            val nowMs = receivedAtMs
            lastSuccessfulConnectionAtMs = nowMs
            // 05/09/2026 (editor, RONDE 169) — zie het klasse-veld zijn
            // kdoc en de STATE_DISCONNECTED-tak hieronder: DEZE poging
            // leverde een echte meting op, dus de voorspellende cooldown
            // mag hierna vertrouwd worden.
            gotReadingThisAttempt = true
            // 10/08/2026 (editor, RONDE 86) — zie het klasse-veld en
            // CareSensAirDriver.kt's zelfde-ronde-kdoc.
            if (cadenceAnchorAtMs == null) cadenceAnchorAtMs = nowMs
            if (sensorStartedAtMs == 0L) sensorStartedAtMs = nowMs
            scope.launch { settings.setDexcomG6LastConnectedAtMs(slot, nowMs) }
            // 09/08/2026 (editor, RONDE 66) — zie DexcomG6CalibrationState.kt's
            // kdoc: dit is het ENIGE betrouwbare, door de transmitter zelf
            // gerapporteerde signaal voor "warmt deze sensor nog op / is
            // 'ie mislukt/verlopen/gestopt" — bewaard bij elke geslaagde
            // meting, gebruikt door dexcomG6StatusText() (DexcomG6StatusScreen.kt).
            scope.launch { settings.setDexcomG6LastCalibrationState(slot, rx.stateRaw) }

            val calibrationState = DexcomG6CalibrationState.fromRaw(rx.stateRaw)
            val calibrationUsable = calibrationState.usableGlucose() || calibrationState.insufficientCalibration()

            // RONDE 166: zie de klasse-kdoc hierboven bij handleGlucoseResult()
            // en DexcomG6CalibrationState.kt's kdoc bij MINIMUM_WARMUP_SECONDS_ALWAYS
            // voor de volledige achtergrond.
            //
            // 1) Onvoorwaardelijke 30-minuten-vloer, ongeacht transmitter-type
            //    en ongeacht wat de transmitter zelf als warmupSeconds opgeeft.
            val minimumElapsedMs = sessionStartConfirmedAtMs?.let { nowMs - it }
            val withinMinimumWarmup = minimumElapsedMs != null &&
                minimumElapsedMs < MINIMUM_WARMUP_SECONDS_ALWAYS * 1000L

            // 2) Ná die vloer: een "WarmingUp"-gemarkeerde meting toch
            //    accepteren zolang het getal niet één van Dexcom's
            //    gereserveerde statuscodes is (dus vermoedelijk een echte
            //    meting, geen interne foutcode).
            val looksLikePlausibleGlucose = rx.glucoseMgdl.toInt() !in DEXCOM_RESERVED_STATUS_CODES_MGDL
            val warmingUpButPlausible = calibrationState.warmingUp() && looksLikePlausibleGlucose
            val stateAllowsReading = calibrationUsable || warmingUpButPlausible

            val glucoseUsable = stateAllowsReading && !withinMinimumWarmup
            _connectionState.value = ConnectionState.Connected(gatt.device.address, gatt.device.name)
            if (glucoseUsable) {
                val glucoseMgdl = rx.glucoseMgdl.toDouble()
                val trendMgdlPerMin = DexcomG6Protocol.trendByteToMgdlPerMin(rx.trendRaw)
                val reading = GlucoseReading(
                    glucoseMgdl = glucoseMgdl,
                    trendMgdlPerMin = trendMgdlPerMin,
                    timestampMs = readingAtMs,
                    sensorStartedAtMs = sensorStartedAtMs,
                    sensorType = SensorType.DEXCOM_G6
                )
                val plausibleSuffix = if (warmingUpButPlausible && !calibrationUsable) {
                    " (state still WarmingUp, accepted as plausible — see Ronde 166 kdoc)"
                } else {
                    ""
                }
                // 08/09/2026 (editor, RONDE 171) — trendRaw/trendMgdlPerMin
                // toegevoegd na een live-melding van onverklaarbare
                // predictieve-alarm-fouten die uiteindelijk terug te voeren
                // waren op deze ONgevalideerde ruwe trendbyte (zie
                // AlarmEvaluator.kt's Ronde 171-kdoc voor de volledige
                // analyse/fix) — zonder dit stond de ruwe waarde nergens
                // gelogd, dus was er geen manier om een volgende
                // vergelijkbare uitschieter direct te bevestigen.
                DiagnosticFileLogger.log(
                    "DexcomG6: glucose=$glucoseMgdl seq=${rx.sequence} display_only=${rx.glucoseIsDisplayOnly} " +
                        "state=$calibrationState trendRaw=${rx.trendRaw} trendMgdlPerMin=$trendMgdlPerMin$plausibleSuffix" +
                        (if (rx.trendRaw == DexcomG6Protocol.TREND_NOT_COMPUTABLE_HIGH ||
                            rx.trendRaw == DexcomG6Protocol.TREND_NOT_COMPUTABLE_LOW) " (trend nog niet te berekenen, als 0 gebruikt)" else "")
                )
                scope.launch { _readings.emit(reading) }
            } else if (stateAllowsReading && withinMinimumWarmup) {
                DiagnosticFileLogger.log(
                    "DexcomG6: glucose value ${rx.glucoseMgdl} SUPPRESSED — within unconditional " +
                        "${MINIMUM_WARMUP_SECONDS_ALWAYS}s minimum-warmup window " +
                        "(${(minimumElapsedMs ?: 0L) / 1000L}s elapsed since confirmed start; " +
                        "transmitter warmupSeconds=$warmupSeconds typicalSensorDays=$typicalSensorDays state=$calibrationState)"
                )
            } else {
                DiagnosticFileLogger.log(
                    "DexcomG6: glucose value ${rx.glucoseMgdl} IGNORED (looks like a reserved status code, " +
                        "not a real measurement) — state=$calibrationState"
                )
            }

            // 08/08/2026 (editor) — mirror van xDrip+'s "verbinding sluiten na
            // een geslaagde meting, voorspellend terugkomen" — zie klasse-kdoc
            // punt 1.
            runCatching { gatt.disconnect() }
        }

        private fun startAuth(gatt: BluetoothGatt, authChar: BluetoothGattCharacteristic) {
            val token = DexcomG6Crypto.randomToken()
            myAuthToken = token
            val request = DexcomG6Protocol.buildAuthRequest(token)
            DiagnosticFileLogger.log("DexcomG6: inlogverzoek wordt verstuurd (+${sinceConnectedMs()}ms)")
            writeCharacteristic(gatt, authChar, request)
        }

        /** 08/08/2026 (editor, RONDE 56) — mirror van xDrip+'s doKeepAlive():
         *  stuurt om de ~45s een KeepAliveTxMessage (opcode 0x06) via
         *  Authentication zolang deze GATT-verbinding actief is, zodat een
         *  wat langere Control-uitwisseling (sessie-start + batterij +
         *  glucose, elk met een eigen antwoord-timeout) niet halverwege door
         *  de transmitter zelf wordt afgebroken. Gestopt in
         *  onConnectionStateChange's STATE_DISCONNECTED-tak. */
        private fun startKeepAliveLoop(gatt: BluetoothGatt) {
            keepAliveJob?.cancel()
            keepAliveJob = scope.launch {
                while (true) {
                    delay(KEEP_ALIVE_INTERVAL_MS)
                    val authChar = charAuthentication ?: break
                    runCatching { writeCharacteristic(gatt, authChar, DexcomG6Protocol.buildKeepAlive(60)) }
                        .onFailure { DiagnosticFileLogger.log("DexcomG6: keep-alive write failed: $it") }
                }
            }
        }

        private val pendingAfterNotifyEnabled = mutableMapOf<java.util.UUID, () -> Unit>()

        /**
         * 09/08/2026 (editor, RONDE 58 — live-test op echte hardware:
         * verbinding kwam elke keer tot en met het inschakelen van
         * Authentication-notificaties, waarna de TRANSMITTER de verbinding
         * zelf verbrak (status 19), keer op keer, nooit verder) — root
         * cause gevonden door de door de gebruiker aangeleverde xDrip+-
         * broncode (`g5model/Ob1G5StateMachine.java`) opnieuw te raadplegen:
         * `doCheckAuth()` gebruikt voor G6 `connection.setupIndication
         * (Authentication)` (regel 166-167), NIET `setupNotification` zoals
         * bij G5 (regel 182) — en `doGetData()` gebruikt voor Control
         * ONVOORWAARDELIJK `connection.setupIndication(Control)` (regel
         * 696). BLE-indicaties gebruiken een ANDERE CCCD-waarde dan
         * notificaties (0x0002 i.p.v. 0x0001) — deze functie schreef tot nu
         * toe altijd `ENABLE_NOTIFICATION_VALUE`, ongeacht welke
         * characteristic. Voor een G5/G6-transmitter, die op Authentication/
         * Control specifiek indicaties verwacht, is dat een ongeldige CCCD-
         * schrijfactie — precies verklarend waarom de transmitter de
         * verbinding stelselmatig verbrak vlak na deze stap, nog vóór de
         * auth-aanvraag ooit verstuurd kon worden. Android's eigen BLE-stack
         * handelt de indicatie-bevestiging (ATT_HANDLE_VALUE_CFM) intern af
         * — verder in de code (onCharacteristicChanged) verandert er niets,
         * notificaties én indicaties komen via hetzelfde callback-pad
         * binnen.
         *
         * @param useIndication true voor Authentication/Control (mirror van
         *   xDrip+'s `setupIndication`); zou false moeten zijn voor een
         *   toekomstige notificatie-only characteristic (bv. Backfill, zie
         *   xDrip+'s `setupNotification(ProbablyBackfill)`, regel 1974) —
         *   nog niet actief geabonneerd in deze driver (FASE 1, alleen
         *   loggen, zie klasse-kdoc).
         */
        private fun enableNotify(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            useIndication: Boolean = true,
            onDone: () -> Unit
        ) {
            if (!gatt.setCharacteristicNotification(characteristic, true)) {
                DiagnosticFileLogger.log("DexcomG6: setCharacteristicNotification failed for ${characteristic.uuid}")
            }
            val descriptor = characteristic.getDescriptor(DexcomG6Protocol.CLIENT_CHARACTERISTIC_CONFIG)
            if (descriptor == null) {
                // Geen CCCD gevonden — ga toch door, sommige stacks vereisen
                // 'm niet strikt na setCharacteristicNotification().
                onDone()
                return
            }
            pendingAfterNotifyEnabled[characteristic.uuid] = onDone
            val enableValue = if (useIndication) {
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            } else {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            }
            // RONDE 233 — de schrijfactie kan worden geweigerd als de vorige
            // schrijfactie nog niet is bevestigd (de bevestiging komt soms een
            // paar ms na de auth-status). Vroeger werd dat niet gemerkt: de
            // CCCD werd nooit geschreven en de transmitter verbrak na ~10 s.
            // Nu: bij weigering een paar keer opnieuw proberen.
            if (!writeDescriptorOnce(gatt, descriptor, enableValue)) {
                DiagnosticFileLogger.log("DexcomG6: CCCD write geweigerd voor ${characteristic.uuid}, ik probeer opnieuw")
                scope.launch {
                    var attempt = 1
                    var ok = false
                    while (attempt <= CCCD_WRITE_RETRIES && !ok) {
                        delay(CCCD_WRITE_RETRY_DELAY_MS)
                        ok = writeDescriptorOnce(gatt, descriptor, enableValue)
                        attempt++
                    }
                    if (ok) {
                        DiagnosticFileLogger.log("DexcomG6: CCCD write alsnog gestart na ${attempt - 1} nieuwe poging(en)")
                    } else {
                        DiagnosticFileLogger.log("DexcomG6: CCCD write bleef geweigerd na $CCCD_WRITE_RETRIES pogingen")
                        pendingAfterNotifyEnabled.remove(characteristic.uuid)
                    }
                }
            }
        }

        /** RONDE 233 — één poging om de CCCD te schrijven; true als Android de
         *  schrijfactie heeft aangenomen (de uitkomst volgt in onDescriptorWrite). */
        @Suppress("MissingPermission")
        private fun writeDescriptorOnce(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            value: ByteArray
        ): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = value
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(descriptor)
            }
        }

        /**
         * RONDE 237 — schrijft naar een characteristic. Android laat maar een GATT-actie
         * tegelijk toe. De G6 stuurt de login-uitdaging (opcode 3) soms een paar
         * milliseconden voordat Android de schrijfbevestiging van het inlogverzoek
         * heeft doorgegeven. De schrijfactie met het antwoord werd dan geweigerd (BUSY),
         * en omdat de uitkomst niet werd gelezen ging dat ongemerkt mis: de transmitter
         * kreeg geen antwoord en brak de verbinding na 15 s af (status 19).
         * Bij weigering proberen we het daarom kort daarna opnieuw (zoals bij de
         * CCCD-schrijfactie, RONDE 233).
         */
        private fun writeCharacteristic(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (writeCharacteristicOnce(gatt, characteristic, value)) return
            DiagnosticFileLogger.log("DexcomG6: schrijfactie geweigerd (bezig), nieuwe poging volgt (+${sinceConnectedMs()}ms)")
            scope.launch {
                var attempt = 0
                while (attempt < CHAR_WRITE_RETRIES) {
                    attempt++
                    delay(CHAR_WRITE_RETRY_DELAY_MS)
                    if (writeCharacteristicOnce(gatt, characteristic, value)) {
                        DiagnosticFileLogger.log("DexcomG6: schrijfactie alsnog gestart na $attempt nieuwe poging(en)")
                        return@launch
                    }
                }
                DiagnosticFileLogger.log("DexcomG6: schrijfactie bleef geweigerd na $CHAR_WRITE_RETRIES pogingen")
            }
        }

        @Suppress("MissingPermission")
        private fun writeCharacteristicOnce(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(characteristic, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                    BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                characteristic.value = value
                @Suppress("DEPRECATION")
                characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(characteristic)
            }
        }
    }

    // 08/08/2026 (editor) — wat te doen zodra de bond rond is (zie
    // registerBondReceiver()) — mirror van CareSensAirDriver.kt's
    // pendingAfterBond-veld.
    private var pendingAfterBond: (() -> Unit)? = null

    private fun registerBondReceiver(context: Context, deviceAddress: String) {
        unregisterBondReceiver()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                if (device.address != deviceAddress) return
                val bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
                if (bondState == BluetoothDevice.BOND_BONDED) {
                    DiagnosticFileLogger.log("DexcomG6: bonded, resuming after-bond action")
                    pendingAfterBond?.invoke()
                    pendingAfterBond = null
                }
            }
        }
        bondReceiver = receiver
        context.registerReceiver(receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
    }

    private fun unregisterBondReceiver() {
        val receiver = bondReceiver ?: return
        runCatching { appContext?.unregisterReceiver(receiver) }
        bondReceiver = null
    }

    /**
     * 11/08/2026 (editor, RONDE 90 — na live-melding dat bij de Dexcom een
     * error stond terwijl er geen error was, met het verzoek dat ook hier te
     * vervangen door de laatste Bg-waarde) — vóór deze ronde zette deze functie bij ELKE
     * STATE_DISCONNECTED (dus ook de heel normale, verwachte disconnect
     * na elke geslaagde ~5-minuten-meting) meteen `ConnectionState.Error`,
     * ongeacht hoe kort geleden de laatste meting was. `BleConnectionService
     * .refreshNotification()` toont de laatste BG-waarde alleen zolang de
     * status `Connected` is (zie die kdoc) — dus deze driver liet de
     * systeemmelding structureel "Error: No connection for 0m."/"...4m."
     * zien terwijl er niets mis was, puur omdat de transmitter tussen
     * metingen door telkens netjes de verbinding sluit. CareSens Air had
     * dit probleem niet: die kreeg destijds (ronde 33) al dezelfde
     * "routinematige herverbinding = blijf Connected staan"-logica hieronder
     * — nu overgenomen voor Dexcom G6.
     *
     * Nieuw gedrag: alleen een échte foutmelding (met minuten sinds de
     * laatste geslaagde meting) zodra dat langer dan
     * RECONNECT_STATUS_WARNING_MINUTES geleden is. Zolang dat niet zo is,
     * blijft een reeds-Connected status gewoon Connected staan (routine-
     * herverbinding op de achtergrond — de eerstvolgende geslaagde meting
     * zet 'm sowieso weer expliciet op Connected, zie regel ~1183). Alleen
     * als er nog nooit een geslaagde verbinding is geweest, blijft
     * "Connecting…" getoond worden zoals voorheen.
     */
    private fun updateConnectionStatusAfterDisconnect() {
        val staleSince = lastSuccessfulConnectionAtMs
        if (staleSince != null) {
            val minutesSince = (System.currentTimeMillis() - staleSince) / 60_000L
            if (minutesSince >= RECONNECT_STATUS_WARNING_MINUTES) {
                _connectionState.value = ConnectionState.Error(
                    "No connection for $minutesSince minute${if (minutesSince == 1L) "" else "s"} " +
                        "(still trying). Make sure the transmitter is nearby, awake, and not already " +
                        "connected to another phone or app (most CGM sensors only allow one " +
                        "active connection at a time)."
                )
                return
            }
        }
        if (_connectionState.value !is ConnectionState.Connected) {
            _connectionState.value = ConnectionState.Connecting("")
        }
    }
}
