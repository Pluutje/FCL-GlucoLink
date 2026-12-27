package com.fclglucolink.app.sensor.dexcomg7

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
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
import android.util.Base64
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
import com.fclglucolink.app.sensor.ble.BrokenPairingNotifier
import com.fclglucolink.app.sensor.ble.ScanRateLimiter
import com.fclglucolink.app.sensor.dexcomg6.DexcomG6CalibrationState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

/**
 * ============================================================================
 * FCLGlucoLink — Dexcom G7/ONE+-driver (RONDE 112)
 * ============================================================================
 *
 * 17/08/2026 (editor, RONDE 112, op verzoek om verder te gaan met de
 * implementatie van de Dexcom G7, zodat de code zo ver in orde is dat er
 * gelijk getest kan worden zodra er een G7-sensor beschikbaar is) — mirror
 * van DexcomG6Driver.kt's scan/verbind/backoff/BondLossRecovery-skelet (zie
 * dat bestand voor de herkomst van dat deel), maar met een volledig ANDER
 * koppel-/authenticatieprotocol erbovenop: G6 gebruikt een vaste, uit de
 * transmitter-ID afgeleide AES-sleutel (DexcomG6Crypto.kt); de G7 gebruikt
 * een EC-J-PAKE-handshake (DexcomG7Crypto.kt) — zie dat bestand se kdoc voor
 * de wiskundige achtergrond en DexcomG7Protocol.kt voor de exacte bytes/
 * opcodes/UUID's, allebei geport van xDrip+'s `libkeks`/`g5model`/`cgm/dex/
 * g7`-packages (broncode door de gebruiker aangeleverd, `uploads/
 * xDrip-2026.08.08.zip`) en kruisgecheckt tegen Juggluco's eigen
 * `DexGattCallback.java` (`uploads/Juggluco.zip`).
 *
 * BEWUSTE VEREENVOUDIGING t.o.v. xDrip+'s `jamorham.keks.Plugin` (een
 * generieke, herbruikbare event-gedreven state machine): hier een simpele,
 * LINEAIRE `suspend`-functie ([runPairingHandshake]) die de rondes/stappen
 * strikt na elkaar doorloopt (ronde 1 versturen -> wachten op de sensor se
 * ronde-1-antwoord -> ronde 2 versturen -> ... -> auth-aanvraag -> uitdaging-
 * antwoord -> bond-indien-nodig -> glucose opvragen). De bytes/volgorde OP DE
 * LUCHT zijn identiek aan xDrip+'s eigen protocol — alleen de interne Kotlin-
 * besturingsstructuur is simpeler dan xDrip+'s generieke FSM, wat voor een
 * eerste implementatie tegen een sensor die de gebruiker nog niet heeft de
 * veiligste keuze is (makkelijker te doorgronden/debuggen dan een generieke
 * event-machine over te zetten). Zie klasse-kdoc-vervolg hieronder voor wat
 * hierdoor NIET geport is.
 *
 * NIET GEPORT (bewust, zie DexcomG7Crypto.kt/DexcomG7Protocol.kt se kdoc's
 * voor de volledige onderbouwing per stuk):
 * - De QR-code-certificaat-koppelroute (xDrip+'s `SendCertificate*`-staten)
 *   — alleen relevant als de PIN-route ondanks succesvolle authenticatie
 *   geen OS-bond oplevert; xDrip+'s eigen bron behandelt dit al als
 *   duidelijk secundair pad.
 * - Sessie-hervatting via een eerder opgeslagen gedeelde sleutel
 *   (`context.savedKey`, xDrip+'s "RoundStart -> meteen RequestAuth"-
 *   snelpad) — elke verbinding doet hier de volledige 3-ronde-handshake
 *   opnieuw. Puur een performance-optimalisatie in xDrip+, geen
 *   correctheids-vereiste; kan later toegevoegd worden zodra de kern
 *   bewezen werkt tegen echte hardware.
 * - Backfill-data (opcode 0x59) — wordt herkend maar de INHOUD nog niet
 *   geparsed, zie DexcomG7Protocol.kt's kdoc: zelfs xDrip+'s eigen bron
 *   heeft dit nog niet volledig uitgeplozen ("// TODO more to parse here").
 * - Batterij-/versie-polling — geen bevestigde G7-opcode hiervoor gevonden
 *   in het onderzochte materiaal; simpelweg weggelaten i.p.v. te gokken.
 * - Sessie starten/stoppen — bewust NIET nodig: xDrip+'s eigen G7-
 *   documentatie is expliciet dat een G7/ONE+-sessie automatisch start
 *   zodra de sensor fysiek ingebracht wordt, zonder appcommando (in
 *   tegenstelling tot G6, waar FCLGlucoLink wél een expliciet sessie-start-
 *   bericht met fabriekscode moet sturen, zie DexcomG6CalibrationCode.kt).
 *
 * KOPPELCODE: de 4-cijferige code op de sensor-applicator (zie
 * ui/DexcomG7SetupScreen.kt) is TWEE dingen tegelijk: het J-PAKE-wachtwoord
 * (DexcomG7JpakeContext) ÉN (net als bij xDrip+'s eigen instructies) géén
 * onderdeel van de BLE-advertentienaam-filter — G7/ONE+-sensoren adverteren
 * onder een naam die met "DXCM"/"DX01"/"DX02" begint (bevestigd via xDrip+'s
 * eigen koppelhandleiding: "Forget all devices named DXCM**, DX01**,
 * DX02**"), zonder dat de laatste tekens daarvan überhaupt de koppelcode
 * zijn (anders dan G6's "Dexcom"+laatste-2-tekens-patroon) — zie
 * [buildPairingListFilter].
 *
 * KALIBRATIESTAAT-HERGEBRUIK: G7's glucose-antwoord bevat hetzelfde
 * "CalibrationState"-statusbyte als G5/G6 (`EGlucoseRxMessage.calibrationState()`
 * roept in xDrip+ letterlijk dezelfde `g5model.CalibrationState.parse()` aan
 * die ook `BaseGlucoseRxMessage` voor G5/G6 gebruikt) — vandaar het
 * hergebruik van [DexcomG6CalibrationState] hieronder i.p.v. een eigen,
 * losse G7-tabel: dat zou gewoon een kopie van dezelfde 34 regels zijn.
 *
 * Nog NIET tegen een echte G7/ONE+-sensor geverifieerd (de gebruiker heeft
 * er nog geen) — verwacht bijstellen na de eerste live-test, precies zoals
 * DexcomG6Driver.kt's eigen kdoc destijds al aangaf voor de G6 (en die
 * driver kreeg ook daadwerkelijk twee correctierondes ná de eerste live-test
 * — realistisch om hier hetzelfde te verwachten).
 */
// 27/08/2026 (editor, RONDE 138b, na live-build — "Call requires permission
// which may be rejected by user" x32 in dit bestand) — BLUETOOTH_SCAN/
// BLUETOOTH_CONNECT staan al in AndroidManifest.xml en worden vóór het
// starten van elke koppelpoging als runtime-permissie aangevraagd/
// gecontroleerd (buiten dit bestand, in het scherm dat de koppeling start —
// dat is precies waarom deze driver in de praktijk allang succesvol
// verbindt, zoals alle live-testlogs tot nu toe laten zien). Lint kan die
// controle in een ander bestand niet dataflow-volgen en markeert daarom
// elke los BluetoothDevice/BluetoothGatt-aanroep hier als "mogelijk
// ongeautoriseerd" — een bekende, onschuldige lint-beperking bij BLE-code
// die de permissiecontrole op een hoger niveau (UI-scherm) afhandelt i.p.v.
// vlak vóór elke los BLE-aanroep. @SuppressLint hier onderdrukt puur die
// statische waarschuwing; verandert niets aan runtime-gedrag.
@SuppressLint("MissingPermission")
class DexcomG7Driver(private val slot: SensorSlot) : SensorDriver {

    override val sensorType: SensorType = SensorType.DEXCOM_G7

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _readings = MutableSharedFlow<GlucoseReading>(replay = 0, extraBufferCapacity = 8)
    override val readings: SharedFlow<GlucoseReading> = _readings.asSharedFlow()

    private var driverScope: CoroutineScope? = null
    private var bluetoothGatt: BluetoothGatt? = null
    private var leScanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null
    private var userStopped = false
    // RONDE 249 — autoConnect (instelling "G7 autoConnect bij scherm uit"): token ongeldig maken
    // bij elke nieuwe cyclus, zodat een oude veiligheidstimer geen lopende cyclus meer verstoort.
    private var autoConnectToken = 0
    private var autoConnectGuardFailed = false
    private var appContext: Context? = null

    private var pairingCode: String = ""

    private var charControl: BluetoothGattCharacteristic? = null
    private var charAuthentication: BluetoothGattCharacteristic? = null
    private var charExtraData: BluetoothGattCharacteristic? = null

    private var bondReceiver: BroadcastReceiver? = null
    private var connectScanCallback: ScanCallback? = null
    private var reconnectJob: Job? = null
    private var statusTickerJob: Job? = null

    private var lastSuccessfulConnectionAtMs: Long? = null
    private var cadenceAnchorAtMs: Long? = null
    private var sensorStartedAtMs: Long = 0L

    private var errorBackoffMs = 1_000L
    private val maxErrorBackoffMs = 10_000L

    // RONDE 218 — opeenvolgende verbindingen zonder meting (sensor verbreekt
    // direct na/tijdens authenticatie). Basis voor (a) tragere herpogingen en
    // (b) automatisch herstel van een verouderde bond (zie
    // [recoverStaleBond]) — het geautomatiseerde equivalent van wat xDrip+-
    // gebruikers handmatig doen (bond verwijderen + opnieuw koppelen).
    private var consecutiveFailedConnects = 0
    // RONDE 237 — extra logging per poging en pauze na mislukte eerste koppelpogingen.
    @Volatile private var attemptStartedAtMs = 0L
    @Volatile private var previousAttemptStartedAtMs = 0L
    @Volatile private var attemptNumber = 0
    @Volatile private var lastFailureReason: String? = null
    @Volatile private var lastFailureCounted = false
    // RONDE 238 — tijdens de G7-opwarmtijd (eerste 30 minuten) geeft de sensor geen bruikbare waarde.
    // Dit is het aantal 5-minutenslots dat we na de huidige meting overslaan. Wordt eenmalig gebruikt.
    @Volatile private var warmupSkipSlots = 0
    // RONDE 224 — snelle herkansing: de sensor was er net (verbinding viel binnen seconden weg),
    // dus meteen opnieuw proberen i.p.v. een volle slot (5 min) te wachten. Elk gat van 10-15 min
    // is voor het AAPS-algoritme schadelijk (het rekent elke 5 minuten).
    @Volatile private var connectCalledAtMs = 0L
    @Volatile private var quickRetryCount = 0
    @Volatile private var lastQuickRetryAtMs = 0L
    // RONDE 262 — was de GATT-verbinding in deze poging echt open (STATE_CONNECTED)? Zo niet
    // (status 62/133, bv. na autoConnect), dan is de sensor net niet bereikbaar geweest en
    // is een tweede poging na 2 s goedkoop. Plus de laatst bekende signaalsterkte (dBm) voor de log.
    @Volatile private var connectedThisAttempt = false
    @Volatile private var lastSeenRssi: Int? = null
    @Volatile private var lastConnectedRssi: Int? = null
    // RONDE 228 — koppelverzoek werd getoond en niet op tijd bevestigd: geen bewijs van een
    // verouderde bond, dus tellen deze mislukkingen niet mee voor removeBond().
    @Volatile private var pairingTimedOut = false
    // RONDE 228 — sessiesleutel is pas "bevestigd" na een echte meting; tot dan alleen in het geheugen.
    private var sessionKeyConfirmed = true
    private var pendingKeyToPersist: Pair<String, String>? = null
    // RONDE 228 — hergebruikte sleutel krijgt geen antwoord: pas na meerdere keren wissen.
    private var keyNoAnswerCount = 0
    private var driverStartedAtMs = System.currentTimeMillis()
    private var lastSlotCleanupCheckAtMs = 0L
    private var lastStaleBondRecoveryAtMs = 0L
    // RONDE 218b — na een bond-reset heeft de G7 ~15 min rust nodig voordat hij
    // weer een koppeling accepteert: tot de eerstvolgende geslaagde meting
    // wordt er daarom hooguit 1 poging per 20 min gedaan (en opnieuw hersteld).
    private var staleBondRecoveryActive = false

    // ---- Auth/pairing-sessiestatus (per verbindpoging). ----
    private var jpakeContext: DexcomG7JpakeContext? = null
    private var pendingAfterBond: (() -> Unit)? = null

    // 28/08/2026 (editor, RONDE 148) — in-memory cache van de afgeleide
    // 16-byte J-PAKE-gedeelde-sleutel, ZODAT een volgende reconnect naar
    // DEZELFDE (nog BLE-gebonden) sensor de volledige 3-ronde-handshake kan
    // overslaan — zie [DexcomG7Driver.GattCallback.runPairingHandshake]'s
    // kdoc voor het bewijs (rechtstreekse vergelijking met xDrip+'s EIGEN
    // HCI-capture van een succesvolle reconnect). `null` zodra de sleutel
    // ooit een mislukte auth-aanvraag oplevert (zie runPairingHandshake) —
    // dan doet de VOLGENDE poging weer de volle handshake i.p.v. eindeloos
    // met een mogelijk verouderde sleutel te blijven proberen.
    //
    // 25/09/2026 (editor, RONDE 184, KRITIEKE FIX na een gebruiker-gemelde
    // regressie) — de aanname hierboven dat "bij een app-herstart valt de
    // code gewoon terug op een volledige handshake, wat altijd veilig is"
    // bleek ONJUIST: logboekanalyse van een echte regressie (direct na een
    // app-update, dus na een proces-herstart) toonde aan dat precies de
    // eerste reconnect na zo'n herstart de volledige handshake moest doen —
    // en dat die trager is dan het tijdvenster dat de sensor toestaat
    // tussen verbinden en het vrijgeven van een meting. Dat ene gemiste
    // venster liet de sensor tellen als een gemiste bevestiging, en de
    // sensor bleef daarna (per xDrip+'s documentatie: tot 15 minuten,
    // ongeacht hoe vaak opnieuw geprobeerd werd) onbetrouwbaar totdat hij
    // zichzelf via zijn eigen "rapid reconnect mode" kon herstellen. Om dit
    // bij een VOLGENDE app-update te voorkomen, wordt de sleutel nu ook
    // opgeslagen (AppSettings.setDexcomG7SavedSessionKey/
    // getDexcomG7SavedSessionKeyOnce) en bij het opstarten van de driver
    // (in [connect]) weer ingeladen — zodat de eerste reconnect na een
    // herstart alweer de snelle route kan nemen i.p.v. de trage.
    private var savedSessionKey: ByteArray? = null
    private var savedSessionKeyDeviceAddress: String? = null

    // 27/09/2026 (editor, RONDE 194, bugfix na logboekanalyse — geclusterde
    // herhaalde volledige handshakes, tot 4 stuks binnen 75 minuten) — de
    // bond-state-listener hieronder wist [savedSessionKey] zodra hij een
    // overgang "niet gekoppeld -> gekoppeld" ziet, met als redenering dat
    // zo'n sleutel altijd van VÓÓR een verse bond-onderhandeling stamt en
    // dus verouderd is (RONDE 184). Maar [runPairingHandshake] bewaart de
    // zojuist afgeleide sleutel AL vóór het eigen `createBond()`-aanroep
    // hieronder — juist zodat die sleutel een afhaak-tijdens-bonden
    // overleeft. Die twee stukken code (allebei RONDE 184) hielden geen
    // rekening met elkaar: `createBond()` veroorzaakt zelf exact zo'n
    // "niet gekoppeld -> gekoppeld"-overgang, dus de listener wiste de
    // sleutel die net voor DEZE koppeling bewaard was, waardoor de
    // volgende cyclus opnieuw een volledige (createBond()-gevoelige)
    // handshake moest doen — en zo verder, in een cascade. Dit tijdstip
    // wordt gezet vlak vóór de eigen `createBond()`-aanroep; de listener
    // slaat de wis-actie over zolang dit recent is (zie
    // [OWN_BOND_NEGOTIATION_GUARD_MS]), omdat de bond-overgang dan
    // vrijwel zeker het gevolg is van onze eigen aanroep, niet van een
    // externe herkoppeling.
    private var ownBondNegotiationStartedAtMs: Long? = null

    // 25/09/2026 (editor, RONDE 185) — bruggetje tussen een verse bond-
    // onderhandeling (registerBondReceiver(), die de looptijd-teller
    // synchroon en "veilig" alvast reset, zie AppSettings.
    // setDexcomG7SessionStartedAtMs's RONDE 185-kdoc) en de eerstvolgende
    // geslaagde firmware-uitvraag (queryFirmwareIfStale(), die als enige het
    // ECHTE serienummer van de nu verbonden sensor kent). Bewaart het OUDE
    // serienummer + de OUDE looptijd-starttijd (beide van VÓÓR de reset),
    // zodat de firmware-uitvraag de reset kan terugdraaien zodra blijkt dat
    // het serienummer ongewijzigd is (dus dezelfde fysieke sensor, gewoon
    // opnieuw gebonden — bv. na een handmatige "vergeten + herkoppelen"-
    // hersteltruc). `null` betekent "geen openstaande correctie" — wordt
    // altijd geconsumeerd (gelezen + teruggezet op `null`) bij de eerste
    // firmware-uitvraag na het zetten, ongeacht of die uitvraag daadwerkelijk
    // een serienummer opleverde.
    private var pendingRunningTimeCorrectionOldSerial: Long? = null
    private var pendingRunningTimeCorrectionOldStartedAtMs: Long? = null

    // 17/08/2026 (editor, RONDE 112) — ExtraData-notificaties komen in
    // stukjes van hoogstens 20 bytes (BLE-MTU) binnen; deze accumulator plakt
    // ze aan elkaar tot een volledig J-PAKE-rondepakket (160 bytes) — mirror
    // van xDrip+'s Plugin.java se `accumulator`/`fill()`.
    private var extraDataAccumulator = ByteArray(0)
    private var pendingExtraDataPacketDeferred: CompletableDeferred<DexcomG7Packet?>? = null
    private var pendingAuthIndicationDeferred: CompletableDeferred<ByteArray?>? = null
    private var pendingGlucoseDeferred: CompletableDeferred<DexcomG7Protocol.GlucoseRx?>? = null

    // RONDE 227 — backfill (historie na een gat), zie runBackfillIfNeeded().
    private var charBackfill: BluetoothGattCharacteristic? = null
    private var pendingBackfillControl: CompletableDeferred<Boolean>? = null
    private val backfillBuffer = java.io.ByteArrayOutputStream()
    @Volatile private var backfillCollecting = false
    @Volatile private var backfillLastByteAtMs = 0L
    private var lastBackfillAttemptAtMs = 0L
    // 28/08/2026 (editor, RONDE 150) — mirror van DexcomG6Driver.kt's
    // pendingBatteryDeferred/pendingVersionRequest2Deferred: dezelfde
    // Control-characteristic-deferred-aanpak, nu ook voor G7's batterij-/
    // firmwareversie-verzoek (zie DexcomG7Protocol.kt's kdoc bij
    // buildBatteryInfoRequest/buildFirmwareVersionRequest voor de
    // protocol-herkomst).
    private var pendingBatteryDeferred: CompletableDeferred<DexcomG7Protocol.BatteryInfoRx?>? = null
    private var pendingFirmwareDeferred: CompletableDeferred<DexcomG7Protocol.FirmwareVersionRx?>? = null

    /** 25/09/2026 (editor, RONDE 187-vervolg, KRITIEKE FIX — gevonden bij het
     *  onderzoeken van een G6+G7-samenloop-logbestand) — de taak die
     *  [onAuthAndBondReady] start (`requestGlucose()`: batterij → firmware
     *  (3 varianten) → glucose, elk met een eigen `withTimeoutOrNull`-wacht)
     *  liep tot deze fix gewoon door nadat de verbinding al was weggevallen:
     *  [resetAuthState] rondt alleen de deferred af die op DAT moment
     *  toevallig openstond, niet de stappen die daarna pas beginnen — elke
     *  volgende stap creëert zijn EIGEN deferred, schrijft naar een dode
     *  `gatt`, en wacht vervolgens zijn VOLLE eigen timeout af (tot 10+10+
     *  10+20 = 50s extra, exact bevestigd in het logbestand: 20:56:31
     *  disconnect -> pas 20:57:21.352 "geen glucose-antwoord binnen
     *  timeout"). Geen invloed op de eerstvolgende reconnect-poging zelf
     *  (die wordt al apart, onmiddellijk vanuit `onConnectionStateChange`
     *  ingepland) — wel pure verspilling (CPU/coroutine-scheduler, wake-
     *  lock-tijd) en misleidende logregels ("firmware-versie X afgewezen"
     *  terwijl er in werkelijkheid nooit een antwoord kón komen). Nu:
     *  [onConnectionStateChange]'s STATE_DISCONNECTED-tak annuleert deze
     *  taak expliciet, VOORDAT [resetAuthState] de op dat moment openstaande
     *  deferred afrondt. */
    private var activeGlucoseRequestJob: Job? = null
    // 28/08/2026 (editor, RONDE 141) — Ronde 139 voegde hier ooit een apart
    // `pendingWriteAckDeferred`/`awaitWriteAck()` toe (wachten op de eigen
    // Write Response van de TIME_EXTENDED-write). Een echte, geslaagde
    // xDrip+-koppeling met dezelfde sensor (HCI-snooplog uit de bugreport
    // van de gebruiker) bewees dat dát niet de juiste voorwaarde was: xDrip
    // wacht niet op zijn EIGEN write-ack, maar op een BINNENKOMENDE
    // indicatie van de SENSOR zelf ([isBondTrigger]). Die indicatie loopt
    // toch al via [pendingAuthIndicationDeferred] (dezelfde weg als alle
    // andere stappen in de handshake), dus de aparte deferred/helper is
    // weer verwijderd — zie [runPairingHandshake]'s `!status.isBonded`-tak.

    companion object {
        // 17/08/2026 (editor, RONDE 112) — zelfde cadans-aannames als
        // DexcomG6Driver.kt (G7 is, net als G6, een 5-minuten-sensor) — zie
        // dat bestand's kdoc bij computeReconnectCooldownMs() voor de
        // volledige analyse achter deze twee getallen.
        private const val SENSOR_PERIOD_MS = 300_000L
        private const val SCAN_START_MARGIN_MS = 60_000L

        /** 25/09/2026 (editor, RONDE 187, KRITIEKE FIX — na een door de
         *  gebruiker gemeld "AAPS krijgt dubbele waarden, loop wordt
         *  uitgeschakeld", bevestigd via een meegestuurd logbestand) — zie
         *  [computeReconnectCooldownMs]'s kdoc voor de volledige analyse.
         *  Ronde 155's `Math.floor()` beschermt alleen tegen een meting die
         *  LATER binnenkomt dan haar eigen 5-minuten-vak (rondt dan naar
         *  beneden af naar het vak waar de meting daadwerkelijk bij hoort).
         *  Een meting die een fractie VROEGER binnenkomt dan het vak (bv.
         *  188ms, bevestigd in het meegestuurde logbestand) wordt door
         *  diezelfde `floor()` juist naar het VORIGE — al verbruikte — vak
         *  afgerond, waardoor de voorspelde volgende meting al in het
         *  verleden lijkt te liggen en cooldownMs op 0 uitkomt: dat
         *  triggert een onmiddellijke tweede, volledige reconnect die
         *  dezelfde sequence nog eens uitleest, wat AAPS als twee
         *  conflicterende metingen op (vrijwel) hetzelfde tijdstip ziet en
         *  de loop laat uitschakelen. Gebruiker's eigen waarneming: dit
         *  gebeurt specifiek als het scherm in de spaarstand gaat — logisch,
         *  want [PredictiveReconnectAlarm] gebruikt bewust
         *  `setExactAndAllowWhileIdle()` (Doze-bestendig, dus stipt), en
         *  zonder de gebruikelijke overhead van een actief scherm (UI-
         *  ticker, recompositie) komt de reconnect dan systematisch een
         *  fractie STIPTER (en dus vaker net iets te vroeg) binnen dan met
         *  scherm aan, waar die overhead per ongeluk altijd wat marge aan
         *  de late kant gaf.
         *
         *  Fix: dezelfde `floor()`-aanpak, maar met een kleine marge VOORUIT
         *  vóór het afronden — een meting die tot deze marge te vroeg
         *  binnenkomt, valt dan nog in haar eigen vak i.p.v. het vorige.
         *  10 seconden is ruim voldoende voor normale klok-/BLE-jitter
         *  (het gemeten geval was maar 188ms), maar veel te klein om Ronde
         *  155's oorspronkelijke probleem (een structurele ~2,57 MINUTEN
         *  vertraging per cyclus) weer terug te laten sluipen. */
        private const val EARLY_ARRIVAL_TOLERANCE_MS = 10_000L

        // Zelfde waarde als DexcomG6Driver.kt/CareSensAirDriver.kt — zie die
        // bestanden's kdoc bij scheduleRearm() voor de herkomst-analyse
        // (geen G7-specifieke afweging, generiek BLE-scan-zelfherstel).
        private const val SCAN_REARM_INTERVAL_MS = 390_000L
        private const val SCAN_REARM_SCREEN_OFF_MS = 60_000L

        // 28/08/2026 (editor, RONDE 149) — zie kdoc bij `onScanFailed()`
        // hieronder voor het volledige bewijs: herhaalde "scan failed
        // code=2"-uitbarstingen (Android's `SCAN_FAILED_APPLICATION_
        // REGISTRATION_FAILED`, het systeembrede plafond op hoe vaak een app
        // mag scannen) die met de gewone, korte foutmarge (max 10s) alleen
        // maar in stand werden gehouden. 90 seconden ruim voorbij
        // `ScanRateLimiter`'s eigen 31-seconden-venster, om Android's
        // interne teller daadwerkelijk leeg te laten lopen.
        private const val SCAN_THROTTLE_BACKOFF_MS = 90_000L
        private const val RECONNECT_STATUS_WARNING_MINUTES = 7L

        // 17/08/2026 (editor, RONDE 112) — elke stap van de J-PAKE-handshake
        // (rondepakket versturen+antwoord afwachten, auth-aanvraag+antwoord,
        // uitdaging+status) krijgt dezelfde royale timeout; een falende stap
        // stroomt gewoon door naar de bestaande disconnect/backoff-logica in
        // onConnectionStateChange, geen aparte foutafhandeling nodig.
        private const val PAIRING_STEP_TIMEOUT_MS = 15_000L
        private const val GLUCOSE_TIMEOUT_MS = 20_000L
        private const val BACKFILL_MIN_GAP_MS = 8L * 60_000L
        private const val BACKFILL_FRESH_WINDOW_MS = 6L * 3_600_000L
        private const val BACKFILL_MAX_WINDOW_MS = 24L * 3_600_000L
        private const val BACKFILL_TIMEOUT_MS = 15_000L
        private const val BACKFILL_RETRY_INTERVAL_MS = 15L * 60_000L

        // 27/09/2026 (editor, RONDE 194) — zie [ownBondNegotiationStartedAtMs]'s
        // kdoc. Ruim boven Ronde 138's geobserveerde ~250-300ms tussen
        // createBond() en de sensor's afhaak-reactie, zodat ook een tragere
        // BLE-stack/toestel de eigen bond-overgang nog als "van onszelf"
        // herkent — maar kort genoeg dat een échte, losstaande externe
        // herkoppeling (gebruiker "vergeet"+herkoppelt handmatig in Android's
        // Bluetooth-instellingen) niet per ongeluk als "van onszelf" wordt
        // aangezien.
        private const val OWN_BOND_NEGOTIATION_GUARD_MS = 20_000L
        private const val G7_PRE_HANDSHAKE_BOND_RECOVERY = false
        // RONDE 228 — na een mislukte verbinding minstens zo lang wachten (de sensor is na een
        // afgebroken sessie toch pas bij het volgende venster weer te bereiken).
        private const val FAILED_CONNECT_MIN_RETRY_MS = 60_000L
        // RONDE 224 — snelle herkansing na een korte, mislukte verbinding (zie [quickRetryCount]).
        // RONDE 262 — 2 s (was 1,5 s): ook na autoConnect-mislukkingen (status 62/133) opnieuw proberen.
        private const val QUICK_RETRY_DELAY_MS = 2_000L
        private const val QUICK_RETRY_MAX = 3
        private const val QUICK_RETRY_MAX_SESSION_MS = 20_000L
        private const val QUICK_RETRY_CHAIN_GAP_MS = 120_000L
        // RONDE 237 — de sensor blokkeert na te veel koppelpogingen ongeveer 15 minuten.
        // Voor een sensor die nog nooit een meting gaf: na elke 3 mislukte pogingen 15 minuten pauze.
        private const val FIRST_PAIRING_ATTEMPTS_BEFORE_PAUSE = 3
        private const val FIRST_PAIRING_PAUSE_MS = 15L * 60_000L
        // RONDE 238 — G7 opwarmtijd en hoeveel slots we hooguit overslaan.
        private const val G7_WARMUP_SECONDS = 30L * 60L
        private const val G7_WARMUP_MAX_SKIP_SLOTS = 4
        private const val FAILED_CONNECTS_HINT_AFTER = 3
        // RONDE 228 — van 6 naar 24: een paar mislukte verbindingen zijn meestal radiostoring, geen verouderde bond.
        private const val STALE_BOND_RECOVERY_AFTER = 24
        private const val STALE_BOND_RECOVERY_MIN_INTERVAL_MS = 20L * 60 * 1000

        // 28/08/2026 (editor, RONDE 150) — zelfde interval als
        // DexcomG6Driver.kt's BATTERY_QUERY_INTERVAL_MS (8 uur — batterij-
        // spanning verandert traag genoeg dat elke 5-minuten-cyclus
        // opnieuw vragen zinloze extra Control-verkeer zou zijn, zeker
        // vlak na Ronde 149's scan-throttle-fix). Firmwareversie verandert
        // nooit tussen verbindingen (vaste hardware-eigenschap) — vandaar
        // een veel ruimer interval, puur als "opnieuw proberen als het de
        // vorige keer nog niet lukte", niet als periodieke verversing.
        private const val BATTERY_QUERY_INTERVAL_MS = 8L * 60 * 60 * 1000
        private const val BATTERY_TIMEOUT_MS = 10_000L
        private const val FIRMWARE_QUERY_INTERVAL_MS = 30L * 24 * 60 * 60 * 1000
        private const val FIRMWARE_TIMEOUT_MS = 10_000L

        /** 25/09/2026 (editor, RONDE 186) — grens waarboven de eigen
         *  klok-schatting van de sensor ([DexcomG7Protocol.GlucoseRx.
         *  estimatedSensorStartAtMs]) en de lokaal bijgehouden looptijd
         *  (AppSettings.dexcomG7SessionStartedAtMs) als "significant
         *  afwijkend" gelden — zie handleGlucoseResult()'s kdoc. Zelf
         *  genoemde richtlijn van de gebruiker. */
        private const val RUNTIME_CLOCK_DISCREPANCY_MS = 30L * 60 * 1000

        /** 28/08/2026 (editor, RONDE 152) — xDrip+'s eigen
         *  `requiredNextFirmwareDetailsType()`-prioriteitsvolgorde voor een
         *  transmitter met een 6-karakter-txid (G7's vorm): versie 1 eerst,
         *  dan 0, dan 2 — zie DexcomG7Protocol.buildFirmwareVersionRequest's
         *  kdoc en [queryFirmwareIfStale] voor de volledige onderbouwing. */
        private val FIRMWARE_REQUEST_VERSION_ORDER = listOf(1, 0, 2)

        // xDrip+'s eigen chunking voor de ExtraData-characteristic: stukjes
        // van hoogstens 20 bytes (BLE-MTU zonder onderhandeling), 40ms pauze
        // ertussen om de transmitter niet te overspoelen — zie Ob1G5StateMachine
        // .doNext()'s kdoc-citaat in DexcomG7Protocol.kt.
        private const val CHUNK_SIZE = 20
        private const val CHUNK_DELAY_MS = 40L

        // 27/08/2026 (editor, RONDE 128, na een live-test met een geleende
        // G7 die bij ELKE koppelpoging al bij ronde 1 vastliep — "write ok"
        // in onze eigen log, maar NOOIT een antwoord, en na ~10s
        // beëindigde de sensor ZELF de verbinding (status=19)) — vergeleken
        // met xDrip+'s echte GitHub-broncode (Ob1G5StateMachine.doNext(),
        // regels 220-248 van NightscoutFoundation/xdrip's
        // app/.../g5model/Ob1G5StateMachine.java) bleken twee concrete
        // verschillen met onze `writeChunked()`/`writeCharacteristic()`
        // hieronder:
        // 1. xDrip+ zet VLAK VOOR elke ExtraData-chunk-write expliciet
        //    `WRITE_TYPE_NO_RESPONSE` op die characteristic (regel 224) —
        //    onze `writeChunked()` gebruikte tot deze ronde altijd
        //    `WRITE_TYPE_DEFAULT` (een "Write Request", verwacht een ATT-
        //    antwoord). Dat verklaart het waargenomen symptoom precies:
        //    Android's EIGEN write-callback (`onCharacteristicWrite`) kan
        //    lokaal gewoon "success" melden zonder dat de transmitter-
        //    firmware de payload ooit aan zijn J-PAKE-handler doorgeeft als
        //    die alleen op de "geen-antwoord"-schrijfroute voor deze
        //    characteristic is aangesloten.
        // 2. xDrip+ wacht na de VOLLEDIGE chunk-reeks nog een extra 500ms
        //    (regel 238, letterlijk met het commentaar "TODO wait for
        //    completion?" in de originele broncode) vóórdat het de
        //    bijbehorende ronde-commando-byte naar Authentication schrijft
        //    — onze code deed dat tot deze ronde meteen aansluitend, zonder
        //    extra marge.
        // Beide nu overgenomen (zie writeChunked() hieronder) om exact
        // xDrip+'s timing/write-type te spiegelen — Authentication-writes
        // (het commando zelf, via writeCharacteristic() rechtstreeks
        // aangeroepen) blijven bewust WRITE_TYPE_DEFAULT, ongewijzigd, zie
        // xDrip+'s regel 243 die dat ook expliciet zo zet.
        // 28/08/2026 (editor, RONDE 146, na HCI-analyse van een verse
        // bugreport ná Ronde 145) — deze 500ms bleek gebaseerd op xDrip+'s
        // EIGEN "TODO wait for completion?"-onzekerheid (zie kdoc
        // hierboven), niet op een harde vereiste. Deze bugreport bevatte
        // VIER opeenvolgende verbindingspogingen in dezelfde sessie: de
        // TWEEDE (verse koppeling + certificaatuitwisseling, isBonded was
        // nog false) leverde voor het EERST een ECHTE glucosewaarde op —
        // de volledige pijplijn werkt dus end-to-end. Maar de DERDE en
        // VIERDE poging (reconnect naar een AL gebonden sensor, isBonded
        // meteen true, dus rechtstreeks naar [onAuthAndBondReady]) faalden
        // allebei — de sensor verbrak de verbinding (reden 0x13) op
        // opvallend CONSISTENTE tijdstippen: 4.307s en 4.301s na ons eigen
        // `LE_Start_Encryption`-commando (slechts 5ms uiteen!). Dat wijst
        // sterk op een vaste tijdslimiet aan sensorzijde voor deze
        // "reconnect naar bekende sensor"-route. In de GESLAAGDE tweede
        // poging duurde het maar 3.65s vanaf hetzelfde startpunt tot de
        // glucosewaarde binnen was — dus met ~650ms marge over. Alleen al
        // de drie [POST_CHUNK_SETTLE_MS]-pauzes ná ronde 1/2/3 (500ms ×
        // 3 = 1,5s) plus de acht CHUNK_DELAY_MS-pauzes per ronde (320ms ×
        // 3 = 0,96s) verbruiken ruim de helft van dat ~4,3s-budget, nog
        // vóór ronde 0, de auth-aanvraag/uitdaging, het inschakelen van
        // Control's CCCD en de glucose-aanvraag zelf aan bod komen. Dit is
        // een sterk vermoeden op basis van precieze, herhaalde timing —
        // GEEN zekerheid (geen directe xDrip-referentiecapture van precies
        // dit "snelle reconnect"-pad om 1-op-1 tegen te vergelijken) — maar
        // wel de meest concrete aanwijzing tot nu toe. Verlaagd naar 120ms
        // (nog altijd 3× de CHUNK_DELAY_MS-pauze, dus geen agressieve
        // nul-marge) om ~1,1s ruimte terug te winnen; de eerdere,
        // GESLAAGDE verse-koppelroute (16s totale sessieduur, geen
        // tijdsdruk) hoort hier niet negatief door te worden geraakt.
        private const val POST_CHUNK_SETTLE_MS = 120L

        // 27/08/2026 (editor, RONDE 132) — EARLY_BOND_TIMEOUT_MS (15s marge
        // voor een vroegtijdige createBond()-uitkomst) is in RONDE 133 weer
        // verwijderd samen met de vroegtijdige-createBond()-aanpak zelf, zie
        // onServicesDiscovered()'s kdoc: proactief createBond() aanroepen
        // bleek deze sensor juist de verbinding te doen afbreken.
    }

    private fun bluetoothAdapter(context: Context): BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    /**
     * 17/08/2026 (editor, RONDE 112) — zie klasse-kdoc: G7/ONE+ adverteert
     * onder een naam die met "DXCM", "DX01" of "DX02" begint, ONAFHANKELIJK
     * van de koppelcode (anders dan G6's "Dexcom"+laatste-2-tekens-patroon,
     * zie DexcomG6Driver.kt). Breed filter, met PairingScreen.kt's eigen
     * "toon alle apparaten"-schakelaar als terugvalpad mocht dit patroon
     * niet exact overeenkomen met wat een specifiek toestel adverteert.
     */
    override suspend fun buildPairingListFilter(context: Context): ((String?, String) -> Boolean)? {
        return { deviceName, _ ->
            deviceName != null && (
                    deviceName.startsWith("DXCM", ignoreCase = true) ||
                            deviceName.startsWith("DX01", ignoreCase = true) ||
                            deviceName.startsWith("DX02", ignoreCase = true)
                    )
        }
    }

    override fun startPairing(context: Context, onDeviceFound: (BluetoothDevice) -> Unit) {
        val adapter = bluetoothAdapter(context)
        val scanner = adapter?.bluetoothLeScanner
        if (adapter == null || scanner == null) {
            _connectionState.value = ConnectionState.Error("Bluetooth isn't available or is turned off.")
            return
        }
        leScanner = scanner
        val scanSettings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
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
        runCatching { scanner.startScan(emptyList(), scanSettings, callback) }
            .onFailure { _connectionState.value = ConnectionState.Error("Couldn't start scanning: ${it.message}") }
    }

    override fun stopPairing() {
        val callback = scanCallback ?: return
        runCatching { leScanner?.stopScan(callback) }
        scanCallback = null
    }

    override fun connect(context: Context, deviceAddress: String) {
        userStopped = false
        driverStartedAtMs = System.currentTimeMillis()
        DiagnosticFileLogger.log("DexcomG7: connect() gestart — poging om sensor te verbinden (adres=$deviceAddress, naam=\"${runCatching { bluetoothAdapter(context)?.getRemoteDevice(deviceAddress)?.name }.getOrNull() ?: "?"}\")")
        resetAuthState()
        lastSuccessfulConnectionAtMs = null
        cadenceAnchorAtMs = null
        errorBackoffMs = 1_000L
        val settings = AppSettings(context)
        val scope = CoroutineScope(SupervisorJob())
        driverScope = scope
        val appCtx = context.applicationContext
        appContext = appCtx

        scope.launch {
            pairingCode = settings.getDexcomG7PairingCodeOnce(slot).orEmpty()
            if (pairingCode.length != 4 || pairingCode.any { !it.isDigit() }) {
                _connectionState.value = ConnectionState.Error(
                    "No (valid) Dexcom G7 pairing code saved — pair the sensor again."
                )
                return@launch
            }
            sensorStartedAtMs = settings.getOrInitSensorStartedAtMs(slot)

            // 25/09/2026 (editor, RONDE 184) — laad een eventueel opgeslagen
            // sessiesleutel meteen bij het opstarten van deze driver-
            // instantie (dus ook na een app-update/proces-herstart), zie de
            // klasse-kdoc bij [savedSessionKey] hierboven. `runPairingHandshake`
            // controleert zelf nog steeds of Android het toestel ook echt als
            // gebonden beschouwt voordat hij deze sleutel daadwerkelijk
            // gebruikt — een verouderde/onjuiste sleutel leidt dus hoogstens
            // tot één mislukte poging (die de sleutel dan weer wist), nooit
            // tot een verkeerde koppeling.
            val (loadedKey, loadedDeviceAddress) = settings.getDexcomG7SavedSessionKeyOnce(slot)
            if (loadedKey != null && loadedDeviceAddress != null) {
                savedSessionKey = loadedKey
                savedSessionKeyDeviceAddress = loadedDeviceAddress
                DiagnosticFileLogger.log("DexcomG7: opgeslagen sessiesleutel geladen bij driver-start (RONDE 184)")
            }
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
        registerBondReceiver(appCtx, deviceAddress, scope, settings)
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
        jpakeContext = null
        extraDataAccumulator = ByteArray(0)
        pendingExtraDataPacketDeferred?.complete(null)
        pendingAuthIndicationDeferred?.complete(null)
        pendingGlucoseDeferred?.complete(null)
        pendingBatteryDeferred?.complete(null)
        pendingFirmwareDeferred?.complete(null)
        pendingExtraDataPacketDeferred = null
        pendingAuthIndicationDeferred = null
        pendingGlucoseDeferred = null
        pendingBatteryDeferred = null
        pendingFirmwareDeferred = null
    }

    override fun disconnect() {
        userStopped = true
        AapsSlotSchedule.clear(slot)
        reconnectJob?.cancel()
        statusTickerJob?.cancel()
        activeGlucoseRequestJob?.cancel()
        activeGlucoseRequestJob = null
        appContext?.let { PredictiveReconnectAlarm.cancel(it, slot) }
        // RONDE 303 — zie DexcomG6Driver.kt's identieke toevoeging in
        // disconnect() voor de volledige kdoc (live-melding: herhaaldelijk
        // herstarten/van sensor of slot wisselen liet uiteindelijk ELKE
        // scanpoging mislukken met "scan failed code=2", omdat een scan die
        // toevallig liep op het moment van disconnect() nooit gestopt werd
        // en voor altijd bij Android geregistreerd bleef staan).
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
        // RONDE 187-vervolg: veiligheidsnet — normaal ruimt
        // onConnectionStateChange's STATE_DISCONNECTED-tak dit al op, maar
        // gatt.close() vlak na gatt.disconnect() (zonder op de callback te
        // wachten) onderdrukt die callback op sommige Android-versies/
        // toestellen; [GattExclusivityGate.release] is sowieso veilig om
        // hier nogmaals (of voor het eerst) aan te roepen.
        GattExclusivityGate.release(slot)
        _connectionState.value = ConnectionState.Disconnected
    }

    // ============================================================
    // Scan-dan-verbind — identiek patroon aan DexcomG6Driver.kt/
    // CareSensAirDriver.kt, gedeelde ScanRateLimiter.
    // ============================================================

    /**
     * 28/08/2026 (editor, RONDE 155, KRITIEKE FIX — bevestigd via een door de
     * gebruiker specifiek voor dit doel verzamelde meerdere-uren-log, exact
     * de reden dat om die log gevraagd was) — deze functie rekende hier
     * voorheen met `Math.round((lastReadingAtMs - anchor) / SENSOR_PERIOD_MS)`
     * om te bepalen in welk vast 5-minuten-vak (sinds [cadenceAnchorAtMs]) de
     * laatste meting viel. De meegestuurde log (16:25–22:07, urenlang
     * stabiel) toonde `periodsElapsed` STEEDS in sprongen van 2 lopen
     * (0, 2, 4, 6, 8, ...), nooit 1 — de app verbond dus feitelijk elke 10
     * minuten, niet elke 5, exact de "10-minuten-cyclus" die de gebruiker
     * al sinds Ronde 151/152 vermoedde maar met te weinig data kon
     * bevestigen.
     *
     * Root cause: elke connectiecyclus kwam consistent ~2,57 minuten LATER
     * binnen dan zijn eigen beoogde tijdstip (BLE-scan-/verbindings-
     * overhead die kennelijk meer tijd kost dan [SCAN_START_MARGIN_MS]
     * ervoor inruimt). Zodra die vertraging over de helft van een vak
     * (2,5 min) heen ging, rondde `Math.round` naar het VOLGENDE vak i.p.v.
     * het vak waar de meting daadwerkelijk bij hoorde — de meting werd dan
     * toegeschreven aan vak N+1 i.p.v. vak N, waarna het volgende doel N+2
     * werd (10 min verder), wat op zijn beurt weer ~2,57 min te laat
     * binnenkwam en dus OPNIEUW naar het volgende vak afrondde. Eenmaal
     * over die afrondingsgrens heen, herhaalt de fout zichzelf daardoor
     * oneindig door (tot de eerstvolgende ankerreset via `connect()`) —
     * geen sensor-eigenaardigheid, een reproduceerbare rekenfout.
     *
     * Fix: `Math.floor` i.p.v. `Math.round`. Dat kent de meting toe aan het
     * LAATSTE vak dat al écht verstreken was op het moment van binnenkomst
     * (ook als de meting zelf laat was), en mikt het VOLGENDE doel exact 5
     * minuten daarna — een eenmalige vertraging van een paar minuten
     * schuift dan niet meer permanent een heel extra vak door, omdat elk
     * doel weer opnieuw wordt afgeleid van waar de vorige meting
     * daadwerkelijk (al is het laat) binnenkwam, in plaats van te
     * cumuleren. Met dezelfde ~2,57 min consistente vertraging per cyclus
     * geeft dit weer een echte 5-minuten-cadans tussen opeenvolgende
     * metingen, in plaats van steeds 10.
     *
     * 25/09/2026 (editor, RONDE 187, KRITIEKE FIX) — zie
     * [EARLY_ARRIVAL_TOLERANCE_MS]'s kdoc voor het volledige, met een
     * gebruikers-logbestand bevestigde bewijs: deze `floor()` beschermde
     * hierboven alleen tegen een te LATE meting, niet tegen een meting die
     * een fractie te VROEG binnenkomt (dan rondt hij per ongeluk af naar
     * het al verbruikte vorige vak, wat een valse cooldownMs=0 en een
     * onmiddellijke dubbele reconnect+uitlezing veroorzaakte — precies het
     * "AAPS krijgt dubbele waarden"-symptoom, vooral zichtbaar zodra het
     * scherm in de spaarstand gaat). Fix: eerst [EARLY_ARRIVAL_TOLERANCE_MS]
     * bij het verstreken-tijd-verschil optellen, VOORDAT er afgerond wordt
     * — een meting die tot die marge te vroeg binnenkomt, blijft dan in
     * haar eigen vak i.p.v. af te ronden naar het vorige.
     *
     * 25/09/2026 (editor, RONDE 187, AANVULLING — een tweede, meegestuurd
     * logbestand van een verse koppeling op een ANDER toestel
     * liet zien dat de "te vroeg"-afwijking niet altijd binnen een paar
     * honderd ms klein-blijft: de EERSTE meting na een volledige J-PAKE-
     * handshake zet het anker op het toevallige moment waarop die handshake
     * afrondde — een moment dat niets te maken heeft met de sensor se eigen
     * interne 5-minuten-cyclus. De TWEEDE meting kwam daar in dit geval
     * 11,67 SECONDEN te vroeg t.o.v. binnen — ruim boven een vaste marge
     * die nog steeds veilig genoeg zou zijn om Ronde 155's "te laat"-
     * probleem niet terug te laten sluipen. Zonder verdere fix veroorzaakte
     * dat exact dezelfde valse cooldownMs=0/dubbele-reconnect, die deze
     * keer bovendien liet zien hoe schadelijk het kan zijn: de sensor
     * begon daarna herhaaldelijk de verbinding direct te weigeren
     * (status=19) en gaf nooit meer een meting.
     *
     * Een vaste tolerantie kan dit soort fase-verschil na een VERSE
     * ankering niet betrouwbaar opvangen (de werkelijke afwijking kan in
     * het slechtste geval oplopen tot bijna een volle periode). In plaats
     * van te gokken met een grotere marge: als `periodsElapsed` op 0 of
     * lager uitkomt terwijl dit overduidelijk NIET de meting is die het
     * anker zelf zojuist gezet heeft (dus een latere, écht nieuwe meting),
     * dan loopt het anker kennelijk een fractie vóór op de sensor se eigen
     * fase — het anker wordt dan éénmalig verzet naar déze meting, wat de
     * fase blijvend corrigeert voor alle volgende cycli, zonder ooit een
     * valse cooldownMs=0 op te leveren (het eerstvolgende doel wordt
     * gewoon een volle periode vanaf déze meting, nooit eerder dan "nu").
     *
     * 25/09/2026 (editor, RONDE 188, op verzoek: "kun je de vertraging fix
     * voor de g7 ook doorvoeren als hij naast de g6 draait") — na de
     * GATT-exclusiviteitsfix (zie [GattExclusivityGate]) bleef G7 in het
     * meegestuurde logbestand nog steeds ~1-op-2 cycli missen,
     * ook al liep G6 daarbij zelf iedere 5 minuten stabiel door. Verklaring:
     * G6 en G7 se onafhankelijke 5-minuten-rasters (elk vanaf hun eigen,
     * toevallige eerste-verbinding-moment geankerd) waren in dat logbestand
     * op een structurele ~40-45s faseverschil komen te liggen — ruim binnen
     * [AapsSlotSchedule.MIN_SEPARATION_MS] (60s), dus bijna elke cyclus
     * opnieuw botsend, niet incidenteel. [GattExclusivityGate] en
     * [AapsSlotSchedule.guardDelayMs] beschermen allebei alleen REACTIEF,
     * op het moment van de scanpoging zelf — geen van beide verandert G7's
     * eigenlijke geplande scan-doel, dus de botsing herhaalt zich iedere
     * cyclus opnieuw.
     *
     * Fix: dezelfde PROACTIEVE scan-doel-verschuiving die CareSens Air al
     * sinds Ronde 101 gebruikt naast Dexcom G6 (zie
     * `CareSensAirDriver.computeReconnectCooldownMs()`), hier 1-op-1
     * overgenomen voor G7 naast G6. Destijds gold de verschuiving alleen
     * andersom (CareSens schuift, Dexcom nooit) omdat de Dexcom-transmitter
     * zelf bepaalt wanneer hij zendt en dus niet vroeger/later opgehaald
     * kan worden — dat geldt nog steeds. Maar dit logbestand liet zien dat
     * G7 wél tolerant is voor een LAAT ophalen (de sensor bewaart de meting
     * gewoon tot de volgende, ~5 min later) — dus exact de eigenschap die
     * Ronde 101's verschuiving vereist. Het scan-DOEL verschuiven (nooit
     * vroeger, nooit voorbij de eigen volgende meting) is dus voor G7 naast
     * G6 evengoed veilig, ook al blijft G7's eigen [predictedNextReadingAtMs]
     * (de "waarheid" voor het zelf-corrigerende anker) ongewijzigd. Alleen
     * actief als G7 niet de AAPS-prioriteitsslot is (`!isPrioritySlot`) —
     * is G7 zelf de AAPS-sensor, dan mag hij nooit voor een andere sensor
     * uitwijken (zelfde regel als Ronde 103 bij CareSens Air).
     */
    private fun computeReconnectCooldownMs(): Long {
        val lastReadingAtMs = lastSuccessfulConnectionAtMs ?: return SENSOR_PERIOD_MS - SCAN_START_MARGIN_MS
        var anchor = cadenceAnchorAtMs ?: lastReadingAtMs
        var periodsElapsed = Math.floor(
            (lastReadingAtMs - anchor + EARLY_ARRIVAL_TOLERANCE_MS) / SENSOR_PERIOD_MS.toDouble()
        ).toLong()
        if (periodsElapsed <= 0 && lastReadingAtMs > anchor) {
            // Zie kdoc hierboven ("AANVULLING") — deze meting is duidelijk
            // NIET degene die het anker zojuist gezet heeft (anders zou
            // lastReadingAtMs == anchor zijn), maar de grid-berekening komt
            // toch op vak 0 uit: het anker loopt een fractie vóór op de
            // sensor se eigen fase. Her-ankeren op déze meting i.p.v. op
            // een geraden marge te vertrouwen.
            anchor = lastReadingAtMs
            cadenceAnchorAtMs = anchor
            periodsElapsed = 0
            DiagnosticFileLogger.log(
                "DexcomG7: computeReconnectCooldownMs: anker liep vóór op sensor se fase — her-ankerd op lastReadingAt=$lastReadingAtMs (RONDE 187)"
            )
        }
        val gridReadingAtMs = anchor + periodsElapsed * SENSOR_PERIOD_MS
        val predictedNextReadingAtMs = gridReadingAtMs + SENSOR_PERIOD_MS
        AapsSlotSchedule.publish(slot, predictedNextReadingAtMs)

        // RONDE 188 — proactieve scan-doel-verschuiving, zie kdoc hierboven.
        // Schuift alleen [scanTargetAtMs], nooit [predictedNextReadingAtMs]
        // zelf.
        var scanTargetAtMs = predictedNextReadingAtMs - SCAN_START_MARGIN_MS
        val otherPredicted = if (AapsSlotSchedule.isPrioritySlot(slot)) {
            null
        } else {
            AapsSlotSchedule.otherSlotPredictedReadingAtMs(slot)
        }
        if (otherPredicted != null) {
            val periodsFromOther = Math.round((scanTargetAtMs - otherPredicted) / SENSOR_PERIOD_MS.toDouble())
            val nearestOtherGridMs = otherPredicted + periodsFromOther * SENSOR_PERIOD_MS
            val distanceMs = scanTargetAtMs - nearestOtherGridMs
            if (Math.abs(distanceMs) < AapsSlotSchedule.MIN_SEPARATION_MS) {
                val shiftedTargetAtMs = nearestOtherGridMs + AapsSlotSchedule.MIN_SEPARATION_MS
                // Veiligheidsmarge: nooit voorbij de eigen volgende meting
                // schuiven (anders overschrijft de sensor de meting die we
                // nog niet hebben opgehaald).
                val latestSafeTargetAtMs = predictedNextReadingAtMs + SENSOR_PERIOD_MS - SCAN_START_MARGIN_MS
                if (shiftedTargetAtMs in scanTargetAtMs..latestSafeTargetAtMs) {
                    DiagnosticFileLogger.log(
                        "DexcomG7: computeReconnectCooldownMs: scanTarget=$scanTargetAtMs ligt binnen ${AapsSlotSchedule.MIN_SEPARATION_MS}ms van G6's raster ($nearestOtherGridMs) -> verschoven naar $shiftedTargetAtMs (RONDE 188)"
                    )
                    scanTargetAtMs = shiftedTargetAtMs
                }
            }
        }

        val remainingMs = scanTargetAtMs - System.currentTimeMillis()
        val result = remainingMs.coerceAtLeast(0L)
        DiagnosticFileLogger.log(
            "DexcomG7: computeReconnectCooldownMs: lastReadingAt=$lastReadingAtMs anchor=$anchor gridReadingAt=$gridReadingAtMs scanTargetAtMs=$scanTargetAtMs -> cooldownMs=$result"
        )
        return result
    }

    /**
     * RONDE 248/249 — optioneel (instelling "G7 autoConnect bij scherm uit"): de Bluetooth-
     * controller wacht zelf op de sensor, zonder app-scan die Xiaomi bij scherm uit dempt.
     * Veiligheidsnet: geen verbinding binnen [SCAN_REARM_INTERVAL_MS] -> wachtende verbinding
     * sluiten en één keer gewoon scannen. De timer geldt alleen voor DEZE cyclus (token).
     */
    private fun startAutoConnect(
        scope: CoroutineScope, appCtx: Context, deviceAddress: String,
        settings: AppSettings, reason: String
    ): Boolean {
        val device = runCatching { bluetoothAdapter(appCtx)?.getRemoteDevice(deviceAddress) }.getOrNull() ?: return false
        DiagnosticFileLogger.log("DexcomG7: $reason — autoConnect i.p.v. scan (RONDE 249)")
        val token = ++autoConnectToken
        connectToDevice(scope, appCtx, device, settings, autoConnect = true)
        scope.launch {
            delay(SCAN_REARM_INTERVAL_MS)
            if (!userStopped && token == autoConnectToken && _connectionState.value is ConnectionState.Connecting) {
                DiagnosticFileLogger.log("DexcomG7: autoConnect gaf na ${SCAN_REARM_INTERVAL_MS / 1000}s geen verbinding — terug naar scannen")
                autoConnectGuardFailed = true
                runCatching { bluetoothGatt?.close() }
                bluetoothGatt = null
                GattExclusivityGate.release(slot)
                scheduleScanAttempt(scope, appCtx, deviceAddress, settings, cooldownMs = 0L)
            }
        }
        return true
    }

    private fun scheduleScanAttempt(
        scope: CoroutineScope, appCtx: Context, deviceAddress: String,
        settings: AppSettings, cooldownMs: Long
    ) {
        autoConnectToken++
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            awaitCooldown(appCtx, cooldownMs)
            // RONDE 220 — na een bond-reset (automatisch of via de knop) minstens
            // 20 min rust voordat we weer proberen te koppelen.
            val bondResetAt = settings.getDexcomG7BondResetAtMsOnce(slot)
            if (bondResetAt != null) {
                val remaining = bondResetAt + STALE_BOND_RECOVERY_MIN_INTERVAL_MS - System.currentTimeMillis()
                if (remaining > 0) {
                    DiagnosticFileLogger.log("DexcomG7: wacht ${remaining / 1000}s rust na bond-reset voor de volgende koppelpoging (RONDE 220)")
                    delay(remaining)
                }
            }
            if (cleanupStaleSlotIfNeeded(settings, deviceAddress)) return@launch
            val currentAapsSlot = settings.aapsActiveSlot.first()
            AapsSlotSchedule.publishAapsActiveSlot(currentAapsSlot)
            val isPriority = currentAapsSlot == slot
            if (!isPriority) {
                val guardDelay = AapsSlotSchedule.guardDelayMs(slot, System.currentTimeMillis())
                if (guardDelay > 0) {
                    DiagnosticFileLogger.log("DexcomG7: scheduleScanAttempt: wijk ${guardDelay}ms uit voor AAPS-slot")
                    delay(guardDelay)
                }
            }
            val throttleDelay = ScanRateLimiter.delayBeforeNextScanMs(isPriority)
            if (throttleDelay > 0) delay(throttleDelay)
            if (userStopped) return@launch
            // RONDE 249 — scherm uit + autoConnect aan: meteen autoConnect (vóór het volgende
            // 5-minutenslot) i.p.v. eerst 60 s scannen en het slot missen.
            val skipAutoConnect = autoConnectGuardFailed
            autoConnectGuardFailed = false
            val screenOffNow = (appCtx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.isInteractive == false
            if (screenOffNow && !skipAutoConnect && runCatching { settings.getG7AutoConnectOnce() }.getOrDefault(false)) {
                if (startAutoConnect(scope, appCtx, deviceAddress, settings, "scherm uit")) return@launch
            }
            val scanner = bluetoothAdapter(appCtx)?.bluetoothLeScanner
            if (scanner == null) {
                _connectionState.value = ConnectionState.Error("Bluetooth isn't available on this device.")
                return@launch
            }
            ActiveWorkWakeLock.keepAwake()
            ScanRateLimiter.recordScanStart(isPriority)
            startConnectScan(scope, appCtx, scanner, deviceAddress, settings)
        }
    }

    private suspend fun awaitCooldown(appCtx: Context, cooldownMs: Long) {
        if (cooldownMs <= 0) return
        // RONDE 224 — korte wachttijd (snelle herkansing): gewoon wachten, geen wekker nodig.
        if (cooldownMs <= 5_000L) {
            delay(cooldownMs)
            return
        }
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
        val scanSettings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        // RONDE 222 — na een bond-reset kan de sensor onder een ander MAC-adres
        // adverteren; naast het adres daarom ook op de laatst geziene apparaatnaam
        // (bv. "DX02LA") filteren (filters zijn OR) en het opgeslagen adres bijwerken.
        val knownName = runBlocking { runCatching { settings.getDexcomG7DeviceNameOnce(slot) }.getOrNull() }
        val scanFilters = buildList {
            add(ScanFilter.Builder().setDeviceAddress(deviceAddress).build())
            if (!knownName.isNullOrBlank()) add(ScanFilter.Builder().setDeviceName(knownName).build())
        }
        var resolved = false
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val seenName = result.scanRecord?.deviceName ?: runCatching { result.device.name }.getOrNull()
                val sameAddress = result.device.address == deviceAddress
                val sameName = !knownName.isNullOrBlank() && seenName == knownName
                if ((sameAddress || sameName) && !resolved) {
                    resolved = true
                    lastSeenRssi = result.rssi
                    runCatching { scanner.stopScan(this) }
                    connectScanCallback = null
                    if (!seenName.isNullOrBlank()) scope.launch { runCatching { settings.setDexcomG7DeviceName(slot, seenName) } }
                    if (!sameAddress) {
                        DiagnosticFileLogger.log("DexcomG7: sensor \"$seenName\" gevonden onder ANDER adres ${result.device.address} (opgeslagen: $deviceAddress) — adres bijgewerkt (RONDE 222)")
                        scope.launch { runCatching { settings.setDeviceAddress(slot, result.device.address) } }
                    }
                    // RONDE 220 — voor de G7/ONE+ staat de generieke pre-handshake
                    // removeBond()+createBond() UIT: de sensor weigert een SMP-bonding
                    // vóór de J-PAKE-authenticatie (log: "Pairing → Unpaired" binnen 1 s,
                    // elke scan opnieuw, wat de rustperiode van de sensor verstoort).
                    // De bonding hoort via de handshake zelf te lopen (Ronde 141).
                    connectToDevice(scope, appCtx, result.device, settings)
                }
            }
            override fun onScanFailed(errorCode: Int) {
                DiagnosticFileLogger.log("DexcomG7: scan failed code=$errorCode")
                connectScanCallback = null
                // 28/08/2026 (editor, RONDE 149, na een meegestuurde
                // diagnostieklog bij een bugreport dat er 10 minuten later
                // wel een nieuwe connectietijd doorgegeven werd, maar zonder
                // data — dat leidde naar deze vondst, niet naar de sensor
                // zelf) — het logbestand toonde herhaalde "scan failed
                // code=2"-regels (Android's `SCAN_FAILED_APPLICATION_
                // REGISTRATION_FAILED`, ~elke 5-10s gedurende een aaneen-
                // gesloten uitbarsting van ruim 2 minuten), gevolgd door
                // stiltes van 5-10 MINUTEN zonder ENIGE logregel. Code 2 is
                // Android's EIGEN, systeembrede plafond op hoe vaak een app
                // scans mag starten/stoppen binnen een venster — met de oude,
                // ongewijzigde `backoffAndRetry()` (marge 1-10s, hetzelfde
                // tempo als een gewone mislukte GATT-verbinding) probeert de
                // code binnen dat venster gewoon opnieuw, wat het plafond
                // ZELF in stand houdt/verlengt — een zelfopgelegde
                // deadlock: falen -> snel opnieuw proberen -> nog steeds
                // geblokkeerd -> falen -> ... De stille gaten van 5-10 minuten
                // zijn vermoedelijk het gevolg (ofwel Android's plafond blijft
                // ondertussen actief, ofwel [scheduleRearm]'s eigen
                // SCAN_REARM_INTERVAL_MS (390s) verloopt zonder dat
                // `onScanResult` ooit vuurt, wat GEEN logregel oplevert — een
                // stille wachttijd is dus, achteraf gezien, geen bewijs dat er
                // niets gebeurde, alleen dat er niets te loggen viel). Nieuwe,
                // veel langere marge specifiek voor deze foutcode(s) — geeft
                // Android's interne teller daadwerkelijk tijd om leeg te
                // lopen, i.p.v. 'm continu opnieuw te triggeren.
                if (errorCode == ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED ||
                    (Build.VERSION.SDK_INT >= 30 && errorCode == 6) // SCAN_FAILED_SCANNING_TOO_FREQUENTLY (API 30+, nog niet als publieke constante beschikbaar op compileSdk 34's stub op het moment van schrijven)
                ) {
                    DiagnosticFileLogger.log("DexcomG7: scan-plafond van Android geraakt (code=$errorCode) — wacht ${SCAN_THROTTLE_BACKOFF_MS}ms i.p.v. de korte foutmarge, om het plafond niet zelf in stand te houden")
                    scheduleScanAttempt(scope, appCtx, deviceAddress, settings, cooldownMs = SCAN_THROTTLE_BACKOFF_MS)
                } else {
                    backoffAndRetry(scope, appCtx, deviceAddress, settings)
                }
            }
        }
        connectScanCallback = callback
        DiagnosticFileLogger.log("DexcomG7: scan gestart, filter op adres $deviceAddress" + (if (!knownName.isNullOrBlank()) " of naam \"$knownName\"" else ""))
        runCatching { scanner.startScan(scanFilters, scanSettings, callback) }
            .onFailure {
                connectScanCallback = null
                backoffAndRetry(scope, appCtx, deviceAddress, settings)
            }
        scheduleRearm(scope, appCtx, scanner, callback, deviceAddress, settings) { resolved }
        // RONDE 225 — diagnose: vindt de gefilterde scan na 60 s niets, doe dan
        // eenmalig (max 1x per 30 min) 20 s een ONGEFILTERDE scan en log alle
        // Dexcom-achtige apparaten (naam, adres, signaal). Zo is te zien of de sensor
        // wel adverteert maar onder een ander adres/naam dan we verwachten.
        scope.launch {
            delay(60_000L)
            val now = System.currentTimeMillis()
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            val screenOn = pm?.isInteractive == true
            if (!resolved && !userStopped && now - lastDiagScanAtMs > 30 * 60_000L) {
                if (screenOn) {
                    lastDiagScanAtMs = now
                    runDiagnosticScan(scanner, deviceAddress)
                } else {
                    DiagnosticFileLogger.log("DexcomG7: diagnostische ongefilterde scan overgeslagen — scherm uit (Android levert dan geen ongefilterde resultaten) (RONDE 226)")
                }
            }
        }
    }

    private var lastDiagScanAtMs = 0L

    private suspend fun runDiagnosticScan(scanner: BluetoothLeScanner, expectedAddress: String) {
        val seen = LinkedHashMap<String, String>()
        var total = 0
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                total++
                val name = result.scanRecord?.deviceName ?: runCatching { result.device.name }.getOrNull()
                if (name != null && (name.startsWith("DX", ignoreCase = true) || name.startsWith("Dexcom", ignoreCase = true))) {
                    seen[result.device.address] =
                        "naam=$name rssi=${result.rssi} verbindbaar=${if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) result.isConnectable else "?"}"
                }
            }
        }
        val st = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        runCatching { scanner.startScan(emptyList(), st, cb) }
            .onFailure { DiagnosticFileLogger.log("DexcomG7: diagnostische scan kon niet starten: ${it.message}"); return }
        delay(20_000L)
        runCatching { scanner.stopScan(cb) }
        DiagnosticFileLogger.log(
            "DexcomG7: diagnostische ongefilterde scan 20s: $total advertenties; Dexcom-achtig: " +
                (if (seen.isEmpty()) "GEEN" else seen.entries.joinToString("; ") { "${it.key} ${it.value}" }) +
                " (verwacht adres $expectedAddress)"
        )
    }

    /** Zie DexcomG6Driver.kt's identiek-genaamde functie voor de volledige
     *  herkomst-analyse (Juggluco's w2.run()-geval / RONDE 76-melding) —
     *  hier ongewijzigd hergebruikt, generiek BLE-scan-zelfherstel. */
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
            // 14/11/2026 — op sommige telefoons (o.a. Xiaomi/HyperOS) levert een lang
            // lopende scan met het scherm uit geen resultaten; een verse scan vindt
            // de sensor dan wel meteen (zie log Maarten: telkens "geen apparaat
            // gevonden" na 390 s, direct daarna een meting). Daarom met het scherm uit
            // elke 60 s opnieuw starten, met het scherm aan blijft het 390 s.
            var waitedMs = 0L
            // RONDE 250 — met autoConnect aan elke 10 s het scherm controleren: gaat het scherm
            // net voor een meetmoment uit, dan moet autoConnect meteen starten (niet pas na 60 s).
            val autoOn = runCatching { settings.getG7AutoConnectOnce() }.getOrDefault(false)
            val stepMs = if (autoOn) 10_000L else SCAN_REARM_SCREEN_OFF_MS
            while (true) {
                delay(stepMs)
                waitedMs += stepMs
                if (isResolved() || userStopped) return@launch
                val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                val screenOff = pm?.isInteractive == false
                if (screenOff && !autoConnectGuardFailed && autoOn) {
                    runCatching { scanner.stopScan(callback) }
                    connectScanCallback = null
                    if (startAutoConnect(scope, appCtx, deviceAddress, settings, "scherm uit, sensor nog niet gezien na ${waitedMs / 1000}s")) {
                        return@launch
                    }
                }
                if (waitedMs % SCAN_REARM_SCREEN_OFF_MS != 0L) continue
                if (screenOff || waitedMs >= SCAN_REARM_INTERVAL_MS) {
                    if (screenOff && waitedMs < SCAN_REARM_INTERVAL_MS) {
                        DiagnosticFileLogger.log("DexcomG7: scherm uit, sensor nog niet gezien na ${waitedMs / 1000}s — verse scan (korte herstartcyclus)")
                    } else {
                        DiagnosticFileLogger.log("DexcomG7: geen apparaat gevonden na ${waitedMs / 1000}s scannen (sensor slaapt, buiten bereik of Bluetooth/scan geblokkeerd) — scan wordt herstart")
                    }
                    runCatching { scanner.stopScan(callback) }
                    connectScanCallback = null
                    scheduleScanAttempt(scope, appCtx, deviceAddress, settings, cooldownMs = 0L)
                    return@launch
                }
            }
        }
    }

    /**
     * RONDE 218 — verouderde bond herstellen na [STALE_BOND_RECOVERY_AFTER]
     * mislukte verbindingen op rij (max 1x per 20 min, de G7 heeft ~15 min rust nodig): opgeslagen sessiesleutel
     * wissen (geheugen + persistent) en de Android-bond verwijderen
     * (`removeBond()` via reflectie, OS-breed). De eerstvolgende poging doet
     * dan een volledige J-PAKE-handshake + verse bonding met de opgeslagen
     * koppelcode. Dit is wat xDrip+-gebruikers nu handmatig doen.
     */
    /**
     * RONDE 223 — opruiming van verouderde slot-gegevens (kan elke koppelpoging
     * draaien, max. 1x per 5 min):
     *  A) dubbel adres: een ANDER slot levert recent (<30 min) metingen voor
     *     hetzelfde adres/dezelfde sensornaam terwijl dit slot dat niet doet ->
     *     dit slot is een verouderd duplicaat: adres wissen en stoppen.
     *  B) >= 1 uur geen meting en geen verbinding: opgeslagen sessiesleutel en
     *     herstel-/wachtstatus wissen (schone start, geen oude sleutel
     *     vasthouden). Het adres en de koppelcode van een slot dat ooit WEL data
     *     leverde blijven staan (de sensor kan simpelweg buiten bereik zijn).
     *  C) een slot dat NOOIT data leverde terwijl een ander slot het afgelopen
     *     uur wel data kreeg: adres wissen en stoppen (verlaten koppelpoging).
     * Geeft true terug als dit slot is gestopt.
     */
    private suspend fun cleanupStaleSlotIfNeeded(settings: AppSettings, deviceAddress: String): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastSlotCleanupCheckAtMs < 5 * 60_000L) return false
        lastSlotCleanupCheckAtMs = now
        return runCatching {
            val myLast = settings.getDexcomG7LastConnectedAtMsOnce(slot)
            val myConfirmed = settings.getDexcomG7ConfirmedAddressOnce(slot)
            val myName = settings.getDexcomG7DeviceNameOnce(slot)
            var otherActiveRecently = false
            var duplicateOfOther = false
            for (o in SensorSlot.values()) {
                if (o == slot) continue
                val oLast = settings.getDexcomG7LastConnectedAtMsOnce(o) ?: continue
                val oConfirmed = settings.getDexcomG7ConfirmedAddressOnce(o)
                val oName = settings.getDexcomG7DeviceNameOnce(o)
                if (now - oLast < 60 * 60_000L && oConfirmed != null) otherActiveRecently = true
                val sameSensor = oConfirmed != null &&
                    (oConfirmed == deviceAddress || (!myName.isNullOrBlank() && myName == oName))
                if (sameSensor && now - oLast < 30 * 60_000L) duplicateOfOther = true
            }
            val mineActive = myLast != null && now - myLast < 30 * 60_000L
            val removeSlot = (duplicateOfOther && !mineActive) || (myConfirmed == null && otherActiveRecently)
            if (removeSlot) {
                DiagnosticFileLogger.log(
                    "DexcomG7: verouderd/dubbel slot opgeruimd — adres $deviceAddress gewist en driver gestopt " +
                        "(duplicaat=$duplicateOfOther, nooit data=${myConfirmed == null}) (RONDE 223)"
                )
                savedSessionKey = null
                savedSessionKeyDeviceAddress = null
                settings.setDexcomG7SavedSessionKey(slot, null, null)
                settings.clearDeviceAddress(slot)
                disconnect()
                _connectionState.value = ConnectionState.Disconnected
                return@runCatching true
            }
            val reference = myLast ?: driverStartedAtMs
            if (now - reference >= 60 * 60_000L) {
                val hadState = savedSessionKey != null || consecutiveFailedConnects > 0 || staleBondRecoveryActive
                savedSessionKey = null
                savedSessionKeyDeviceAddress = null
                consecutiveFailedConnects = 0
                staleBondRecoveryActive = false
                settings.setDexcomG7SavedSessionKey(slot, null, null)
                settings.setDexcomG7BondResetAtMs(slot, 0L)
                if (hadState) DiagnosticFileLogger.log("DexcomG7: >= 1 uur geen meting/verbinding — sessiesleutel en herstelstatus gewist (schone start) (RONDE 223)")
            }
            false
        }.getOrDefault(false)
    }

    private fun recoverStaleBond(device: BluetoothDevice, settings: AppSettings) {
        val now = System.currentTimeMillis()
        if (now - lastStaleBondRecoveryAtMs < STALE_BOND_RECOVERY_MIN_INTERVAL_MS) return
        // RONDE 220 — veiligheidscheck: nooit de bond van een G6-transmitter
        // (naam begint met "Dexcom"; bv. een Anubis die in de Dexcom-app draait)
        // verwijderen.
        val deviceName = runCatching { device.name }.getOrNull()
        if (deviceName != null && deviceName.startsWith("Dexcom", ignoreCase = true)) {
            DiagnosticFileLogger.log("DexcomG7: removeBond() GEWEIGERD voor ${device.address} — naam \"$deviceName\" lijkt een G6-transmitter, geen G7/ONE+ (RONDE 220)")
            lastStaleBondRecoveryAtMs = now
            return
        }
        // RONDE 221 — alleen een adres dat ooit een echt G7-glucosepakket leverde
        // wordt automatisch ontkoppeld; anders kan het een ander Dexcom-apparaat
        // zijn (bv. een G6 in de Dexcom-app) dat per ongeluk als G7 is gekozen.
        val confirmedAddress = runBlocking { runCatching { settings.getDexcomG7ConfirmedAddressOnce(slot) }.getOrNull() }
        if (confirmedAddress != device.address) {
            DiagnosticFileLogger.log("DexcomG7: automatische removeBond() OVERGESLAGEN voor ${device.address} — dit adres heeft nog nooit een G7-meting geleverd (bevestigd adres: ${confirmedAddress ?: "geen"}) (RONDE 221)")
            lastStaleBondRecoveryAtMs = now
            return
        }
        lastStaleBondRecoveryAtMs = now
        driverScope?.launch { runCatching { settings.setDexcomG7BondResetAtMs(slot, now) } }
        DiagnosticFileLogger.log("DexcomG7: bond-reset voor ${device.address} (naam=\"${deviceName ?: "?"}\")")
        DiagnosticFileLogger.log(
            "DexcomG7: ${consecutiveFailedConnects} mislukte verbindingen op rij — verouderde bond vermoed; " +
                "sessiesleutel wissen + removeBond() + verse koppeling bij volgende poging (RONDE 218)"
        )
        savedSessionKey = null
        savedSessionKeyDeviceAddress = null
        driverScope?.launch { runCatching { settings.setDexcomG7SavedSessionKey(slot, null, null) } }
        val ok = runCatching { device.javaClass.getMethod("removeBond").invoke(device) }
            .onFailure { DiagnosticFileLogger.log("DexcomG7: removeBond() mislukt: ${it.message}") }
            .isSuccess
        DiagnosticFileLogger.log("DexcomG7: removeBond() aangeroepen, ok=$ok")
        consecutiveFailedConnects = 0
        staleBondRecoveryActive = true
    }

    private fun backoffAndRetry(scope: CoroutineScope, appCtx: Context, deviceAddress: String, settings: AppSettings) {
        val delayMs = errorBackoffMs
        if (errorBackoffMs < maxErrorBackoffMs) errorBackoffMs += 100
        scheduleScanAttempt(scope, appCtx, deviceAddress, settings, cooldownMs = delayMs)
    }

    /**
     * 25/09/2026 (editor, RONDE 187-vervolg) — de daadwerkelijke
     * `connectGatt()`-aanroep wacht nu eerst op [GattExclusivityGate], zodat
     * deze slot en de andere slot nooit tegelijk een ACTIEVE GATT-sessie
     * hebben (zie die klasse's kdoc voor het volledige "waarom" — een
     * meegestuurd logbestand met G6+G7 gelijktijdig actief). Bewust
     * ASYNCHROON (`scope.launch`): [GattExclusivityGate.acquire] is een
     * suspend-functie, en deze functie zelf wordt vanuit een gewone
     * (niet-suspend) `ScanCallback.onScanResult()` aangeroepen. De
     * `_connectionState`-update blijft synchroon (meteen zichtbaar in de UI,
     * ongeacht hoe lang het wachten op de andere slot duurt).
     */
    private fun connectToDevice(
        scope: CoroutineScope, appCtx: Context, device: BluetoothDevice, settings: AppSettings,
        autoConnect: Boolean = false
    ) {
        _connectionState.value = ConnectionState.Connecting(device.address)
        scope.launch {
            GattExclusivityGate.acquire(slot)
            if (userStopped) {
                // Zie [GattExclusivityGate.release]'s kdoc — veilig ook als
                // acquire() hierboven de lock niet daadwerkelijk kreeg
                // (timeout); voorkomt een lek als de gebruiker de driver
                // precies tijdens het wachten stopzet.
                GattExclusivityGate.release(slot)
                return@launch
            }
            connectCalledAtMs = System.currentTimeMillis()
            connectedThisAttempt = false
            lastConnectedRssi = null
            val callback = GattCallback(scope, settings)
            val gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                device.connectGatt(appCtx, autoConnect, callback, BluetoothDevice.TRANSPORT_LE)
            } else {
                device.connectGatt(appCtx, autoConnect, callback)
            }
            bluetoothGatt = gatt
        }
    }

    // ============================================================
    // GATT-levenscyclus + J-PAKE-koppelhandshake.
    // ============================================================

    private inner class GattCallback(
        private val scope: CoroutineScope,
        private val settings: AppSettings
    ) : BluetoothGattCallback() {

        override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                lastConnectedRssi = rssi
                DiagnosticFileLogger.log("DexcomG7: signaalsterkte tijdens verbinding $rssi dBm (RONDE 262)")
            }
        }

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    // 28/08/2026 (editor, RONDE 142, na een volledige byte-
                    // voor-byte vergelijking van de HCI-snooplog van een
                    // ECHTE geslaagde xDrip+-koppeling tegen onze eigen v156-
                    // capture — zie README) — de `gatt.requestMtu(185)`-
                    // aanroep die hier stond, stuurt een ATT Exchange MTU
                    // Request de lucht in ZODRA de verbinding opgaat. Dat
                    // bleek het ENIGE verschil in de hele sequentie (service-
                    // discovery, CCCD-volgorde/-waarden, ronde-commandobytes,
                    // chunking — alles matchte exact) tussen onze
                    // consequent falende pogingen en xDrip+'s bewezen
                    // werkende sessie: xDrip+ doet HELEMAAL geen MTU-
                    // onderhandeling, gaat rechtstreeks van verbinden naar
                    // `discoverServices()` op de standaard-MTU (23 bytes).
                    // Dat is bovendien consistent met onze EIGEN
                    // `CHUNK_SIZE`-constante hierboven, die letterlijk
                    // "BLE-MTU zonder onderhandeling" in de kdoc heeft staan
                    // — de MTU-aanvraag was dus sowieso al inconsistent met
                    // de rest van dit bestand. Nu: rechtstreeks
                    // discoverServices(), exact xDrip+'s bewezen volgorde.
                    val nowAttempt = System.currentTimeMillis()
                    previousAttemptStartedAtMs = attemptStartedAtMs
                    attemptStartedAtMs = nowAttempt
                    attemptNumber++
                    lastFailureReason = null
                    DiagnosticFileLogger.log(
                        "DexcomG7: verbinding gestart, poging $attemptNumber sinds de laatste meting/start, " +
                            "mislukt op rij=$consecutiveFailedConnects, " +
                            (if (previousAttemptStartedAtMs > 0L) "${(nowAttempt - previousAttemptStartedAtMs) / 1000}s na de vorige poging" else "eerste poging") +
                            ", bondState=${gatt.device.bondState}, scan-rssi=${lastSeenRssi ?: "?"}dBm"
                    )
                    connectedThisAttempt = true
                    // RONDE 262 — signaalsterkte meten voor de log (geen effect op de verbinding).
                    runCatching { gatt.readRemoteRssi() }
                    gatt.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    DiagnosticFileLogger.log("DexcomG7: STATE_DISCONNECTED status=$status device=${gatt.device.address}")
                    // RONDE 187-vervolg: annuleer een eventueel nog lopende
                    // requestGlucose()-taak VOORDAT resetAuthState() de op
                    // dit moment openstaande deferred afrondt — zie
                    // [activeGlucoseRequestJob]'s kdoc voor het volledige
                    // "zombie-coroutine"-bewijs.
                    activeGlucoseRequestJob?.cancel()
                    activeGlucoseRequestJob = null
                    resetAuthState()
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
                        val wasSuccessfulRead = lastSuccessfulConnectionAtMs != null &&
                                System.currentTimeMillis() - lastSuccessfulConnectionAtMs!! < 60_000L
                        if (wasSuccessfulRead) {
                            consecutiveFailedConnects = 0
                            staleBondRecoveryActive = false
                        } else {
                            // RONDE 228 — een niet-bevestigd koppelverzoek (of een onbevestigde sleutel)
                            // is geen bewijs van een verouderde bond: niet meetellen voor removeBond().
                            if (pairingTimedOut) {
                                pairingTimedOut = false
                                DiagnosticFileLogger.log("DexcomG7: koppelverzoek niet op tijd bevestigd — telt niet mee voor bond-herstel (RONDE 228)")
                                lastFailureCounted = false
                            } else {
                                consecutiveFailedConnects++
                                lastFailureCounted = true
                            }
                            if (!sessionKeyConfirmed) {
                                savedSessionKey = null
                                savedSessionKeyDeviceAddress = null
                                pendingKeyToPersist = null
                                sessionKeyConfirmed = true
                                DiagnosticFileLogger.log("DexcomG7: sessiesleutel was nog niet door een meting bevestigd — weggegooid (RONDE 228)")
                            }
                            val attemptSecs = if (attemptStartedAtMs > 0L) (System.currentTimeMillis() - attemptStartedAtMs) / 1000 else -1L
                            DiagnosticFileLogger.log(
                                "DexcomG7: poging $attemptNumber mislukt na ${attemptSecs}s, reden: ${lastFailureReason ?: "verbinding verbroken door sensor of telefoon (status=$status)"}" +
                                    ", verbinding was open=$connectedThisAttempt, rssi=${lastConnectedRssi ?: lastSeenRssi ?: "?"}dBm"
                            )
                            lastFailureReason = null
                            DiagnosticFileLogger.log(
                                "DexcomG7: verbinding verbroken ZONDER meting (status=$status, opeenvolgend=$consecutiveFailedConnects)" +
                                    if (consecutiveFailedConnects == FAILED_CONNECTS_HINT_AFTER)
                                        " — sensor verbreekt steeds na/tijdens authenticatie: mogelijk verouderde bond of beëindigde sensorsessie"
                                    else ""
                            )
                            // 15/11/2026 — al > 1 uur geen meting en de sensor verbreekt na de login:
                            // de koppeling lijkt kapot, laat de gebruiker dat weten.
                            if (lastFailureCounted &&
                                System.currentTimeMillis() - (lastSuccessfulConnectionAtMs ?: driverStartedAtMs) >= 60 * 60_000L
                            ) {
                                appContext?.let { BrokenPairingNotifier.notifyIfDue(it, "Dexcom G7") }
                            }
                            if (consecutiveFailedConnects >= STALE_BOND_RECOVERY_AFTER) {
                                recoverStaleBond(gatt.device, settings)
                            }
                        }
                        val cooldown = if (wasSuccessfulRead) {
                            quickRetryCount = 0
                            val skipSlots = warmupSkipSlots
                            warmupSkipSlots = 0
                            if (skipSlots > 0) {
                                DiagnosticFileLogger.log(
                                    "DexcomG7: sensor warmt nog op — $skipSlots slot(s) van 5 minuten overslaan voor de volgende verbinding (RONDE 238)"
                                )
                            }
                            computeReconnectCooldownMs() + skipSlots * SENSOR_PERIOD_MS
                        } else {
                            val base = errorBackoffMs.also { if (errorBackoffMs < maxErrorBackoffMs) errorBackoffMs += 100 }
                            // RONDE 218 — herpogingen vertragen na 3 mislukkingen
                            // (30 s per extra poging, max 3 min).
                            val slowdown = ((consecutiveFailedConnects - FAILED_CONNECTS_HINT_AFTER).coerceAtLeast(0) * 30_000L)
                                .coerceAtMost(180_000L)
                            val normal = if (staleBondRecoveryActive) STALE_BOND_RECOVERY_MIN_INTERVAL_MS else maxOf(base, slowdown, FAILED_CONNECT_MIN_RETRY_MS)
                            // RONDE 224 — snelle herkansing: de verbinding met een al bekende sensor viel
                            // binnen seconden weg (bv. status 147 = verbinding kwam niet tot stand, of de
                            // sensor hing zelf op na "niet gebonden"). De sensor is dan net nog bereikbaar:
                            // meteen opnieuw scannen i.p.v. 60 s (en dan tot het volgende slot) wachten.
                            val nowQuick = System.currentTimeMillis()
                            if (nowQuick - lastQuickRetryAtMs > QUICK_RETRY_CHAIN_GAP_MS) quickRetryCount = 0
                            val quickKnownSensor = runBlocking {
                                runCatching { settings.getDexcomG7ConfirmedAddressOnce(slot) }.getOrNull()
                            } == address
                            // RONDE 262 — verbinding was open: telt de tijd sinds het openen (niet sinds
                            // connectGatt, want bij autoConnect kan dat minuten eerder zijn). Verbinding is
                            // nooit open gegaan (status 62/133): ook meteen opnieuw proberen.
                            val quickSessionOk = if (connectedThisAttempt) {
                                attemptStartedAtMs > 0L && nowQuick - attemptStartedAtMs < QUICK_RETRY_MAX_SESSION_MS
                            } else {
                                true
                            }
                            val quickRetry = quickKnownSensor && !staleBondRecoveryActive && connectCalledAtMs > 0L &&
                                quickSessionOk && quickRetryCount < QUICK_RETRY_MAX
                            if (quickRetry) {
                                quickRetryCount++
                                lastQuickRetryAtMs = nowQuick
                                DiagnosticFileLogger.log(
                                    "DexcomG7: verbinding mislukt (status=$status, open=$connectedThisAttempt) — snelle herkansing $quickRetryCount/$QUICK_RETRY_MAX over ${QUICK_RETRY_DELAY_MS}ms (RONDE 224/262)"
                                )
                            }
                            // RONDE 237 — een sensor die nog nooit een meting gaf (eerste koppeling):
                            // na elke 3 mislukte pogingen 15 minuten pauze, anders houden we de
                            // blokkade van de sensor zelf in stand.
                            val neverMeasured = runBlocking {
                                runCatching { settings.getDexcomG7ConfirmedAddressOnce(slot) }.getOrNull()
                            } != address
                            if (quickRetry) {
                                QUICK_RETRY_DELAY_MS
                            } else if (neverMeasured && lastFailureCounted && consecutiveFailedConnects > 0 &&
                                consecutiveFailedConnects % FIRST_PAIRING_ATTEMPTS_BEFORE_PAUSE == 0
                            ) {
                                val resumeAt = System.currentTimeMillis() + FIRST_PAIRING_PAUSE_MS
                                val resumeText = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(resumeAt))
                                DiagnosticFileLogger.log(
                                    "DexcomG7: $consecutiveFailedConnects mislukte eerste koppelpogingen op rij — 15 minuten pauze tot $resumeText " +
                                        "(de sensor blokkeert na te veel pogingen) (RONDE 237)"
                                )
                                _connectionState.value = ConnectionState.Error(
                                    "Dexcom G7: pairing failed $consecutiveFailedConnects times. Pausing until $resumeText so the sensor can recover."
                                )
                                maxOf(normal, FIRST_PAIRING_PAUSE_MS)
                            } else {
                                normal
                            }
                        }
                        scheduleScanAttempt(scope, ctx, address, settings, cooldownMs = cooldown)
                    }
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                _connectionState.value = ConnectionState.Error("Couldn't discover services (status $status).")
                runCatching { gatt.disconnect() }
                return
            }
            val service = gatt.getService(DexcomG7Protocol.CGM_SERVICE)
            if (service == null) {
                _connectionState.value = ConnectionState.Error("This device doesn't look like a Dexcom G7/ONE+ transmitter.")
                runCatching { gatt.disconnect() }
                return
            }
            charControl = service.getCharacteristic(DexcomG7Protocol.CONTROL)
            charAuthentication = service.getCharacteristic(DexcomG7Protocol.AUTHENTICATION)
            charExtraData = service.getCharacteristic(DexcomG7Protocol.EXTRA_DATA)
            charBackfill = service.getCharacteristic(DexcomG7Protocol.PROBABLY_BACKFILL)

            val authChar = charAuthentication
            val extraChar = charExtraData
            if (authChar == null || extraChar == null) {
                _connectionState.value = ConnectionState.Error("Authentication/ExtraData characteristic missing.")
                runCatching { gatt.disconnect() }
                return
            }
            // 27/08/2026 (editor, RONDE 131, na een ECHTE xDrip+-log op
            // dezelfde sensor) — VROEGTIJDIG createBond() aanroepen, VOORDAT
            // de J-PAKE-handshake start, i.p.v. pas erna, was het idee.
            //
            // 27/08/2026 (editor, RONDE 132) — v144's variant (createBond()
            // gelijktijdig met CCCD-writes) gaf status=19 binnen ~150ms; de
            // aanname was dat de GELIJKTIJDIGHEID de boosdoener was, dus v145
            // maakte het STRIKT SERIEEL (wachten op bond-uitkomst vóór ook
            // maar één CCCD-write).
            //
            // 27/08/2026 (editor, RONDE 133, na een live-test van v145 met
            // ~19 herhaalde verbindingspogingen over bijna 20 minuten) —
            // v145 loste het NIET op: OOK volledig serieel, zonder enige
            // gelijktijdige GATT-operatie, brak de sensor de verbinding
            // (status=19) binnen ~50-150ms na ELKE createBond()-aanroep, elke
            // keer opnieuw, zonder uitzondering. Dat weerlegt de v132-
            // aanname (gelijktijdige CCCD-writes) volledig — het is de
            // createBond()-aanroep ZELF die de sensor doet afhaken, ongeacht
            // timing. Gevolg was zelfs SLECHTER dan vóór ronde 131: geen
            // enkele verbinding overleefde nog lang genoeg om ronde 1 van de
            // handshake te proberen, en de 15s-timeoutfallback probeerde
            // daarna nog CCCD-writes op een allang gesloten gatt-object
            // ("setCharacteristicNotification failed").
            //
            // Conclusie: bij DEZE sensor lijkt bonden PERIFEER-geïnitieerd te
            // zijn (de sensor/Android start zelf een SMP-koppelverzoek zodra
            // dat nodig is, bv. via een "insufficient encryption"-GATT-
            // fout) — niet iets wat onze app zelf met createBond() moet
            // afdwingen vóór de handshake. xDrip+'s eigen log toonde wél
            // "Bond state Pairing"-overgangen, maar dat bewijst niet dat
            // xDrip zélf createBond() aanroept vóór de handshake; dat kan
            // net zo goed automatisch door Android/de sensor zijn gestart.
            //
            // Terug naar de aanpak van vóór ronde 131: HIER geen createBond()
            // meer aanroepen — gewoon direct doorgaan met CCCD-writes en de
            // handshake. Bonden gebeurt (zoals in de oorspronkelijke, Ronde
            // 112-opzet) pas NA succesvolle authenticatie, zie
            // runPairingHandshake()'s `if (!status.isBonded) { ...
            // gatt.device.createBond() }`-tak verderop in dit bestand. De
            // verbeterde bond-state-logging (bondStateName(), elke overgang
            // loggen) blijft wel staan — puur observationeel, onschadelijk,
            // en nuttig gebleken bij het analyseren van bovenstaande logs.
            enableNotify(gatt, extraChar, useIndication = false) {
                enableNotify(gatt, authChar, useIndication = true) {
                    scope.launch {
                        // RONDE 237 — een fout in de J-PAKE-berekening (te kort pakket,
                        // ongeldig punt op de curve) mag de app niet laten crashen: zonder
                        // deze vangst is er in deze scope geen exception handler. Het wordt
                        // nu een gewone mislukte poging met een regel in het logbestand.
                        try {
                            runPairingHandshake(gatt, authChar, extraChar)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (t: Throwable) {
                            lastFailureReason = "onverwachte fout in de handshake: ${t.javaClass.simpleName}: ${t.message}"
                            failHandshake(gatt, lastFailureReason ?: "onbekende fout")
                        }
                    }
                }
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                DiagnosticFileLogger.log("DexcomG7: CCCD write FAILED for ${descriptor.characteristic.uuid} status=$status")
            } else {
                DiagnosticFileLogger.log("DexcomG7: CCCD write ok for ${descriptor.characteristic.uuid}")
            }
            pendingAfterNotifyEnabled.remove(descriptor.characteristic.uuid)?.invoke()
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                DiagnosticFileLogger.log("DexcomG7: write FAILED for ${characteristic.uuid} status=$status")
            } else {
                DiagnosticFileLogger.log("DexcomG7: write ok for ${characteristic.uuid}")
            }
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            handleNotification(gatt, characteristic.uuid, value)
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            handleNotification(gatt, characteristic.uuid, characteristic.value ?: return)
        }

        private fun handleNotification(gatt: BluetoothGatt, uuid: java.util.UUID, value: ByteArray) {
            when (uuid) {
                DexcomG7Protocol.AUTHENTICATION -> handleAuthNotification(value)
                DexcomG7Protocol.EXTRA_DATA -> handleExtraDataNotification(value)
                DexcomG7Protocol.CONTROL -> handleControlNotification(value)
                DexcomG7Protocol.PROBABLY_BACKFILL -> {
                    if (backfillCollecting) {
                        synchronized(backfillBuffer) { backfillBuffer.write(value) }
                        backfillLastByteAtMs = System.currentTimeMillis()
                    }
                }
            }
        }

        /** Authentication-kanaal tijdens de handshake: het bond-trigger-
         *  signaal ([DexcomG7Protocol.isBondTrigger]) wordt altijd apart
         *  herkend/gelogd; verder wordt élke binnenkomende indicatie simpelweg
         *  doorgegeven aan wie er op dit moment op dit kanaal wacht
         *  ([pendingAuthIndicationDeferred]) — [runPairingHandshake] bepaalt
         *  zelf, op basis van waar het in de sequentie is, hoe die bytes
         *  geïnterpreteerd moeten worden (auth-aanvraag-antwoord vs.
         *  status-antwoord). */
        private fun handleAuthNotification(value: ByteArray) {
            if (DexcomG7Protocol.isBondTrigger(value)) {
                DiagnosticFileLogger.log("DexcomG7: bond-trigger ontvangen op Authentication")
            }
            pendingAuthIndicationDeferred?.complete(value)
        }

        /** ExtraData-kanaal: accumuleert MTU-stukjes tot een volledig J-PAKE-
         *  pakket (160 bytes) — mirror van xDrip+'s Plugin.java se
         *  `fill()`/`accumulator`. */
        private fun handleExtraDataNotification(value: ByteArray) {
            extraDataAccumulator += value
            if (extraDataAccumulator.size >= DexcomG7Curve.packetSize) {
                val packet = DexcomG7Packet.parse(extraDataAccumulator)
                extraDataAccumulator = ByteArray(0)
                pendingExtraDataPacketDeferred?.complete(packet)
            }
        }

        private fun handleControlNotification(value: ByteArray) {
            val opcode = value.getOrNull(0)?.toInt()?.and(0xff)
            when (opcode) {
                0x4e -> pendingGlucoseDeferred?.complete(DexcomG7Protocol.parseGlucose(value))
                0x59 -> {
                    DiagnosticFileLogger.log("DexcomG7: backfill-bevestiging van sensor: " + value.joinToString("") { "%02x".format(it) })
                    pendingBackfillControl?.complete(true)
                }
                // 28/08/2026 (editor, RONDE 150) — zie DexcomG7Protocol.kt's
                // kdoc bij parseBatteryInfo/parseFirmwareVersion voor de
                // herkomst van deze opcodes (0x22/0x23 batterij, 0x21
                // firmware) — zelfde dispatch-patroon als
                // DexcomG6Driver.kt's handleControlNotification().
                0x22, 0x23 -> pendingBatteryDeferred?.complete(DexcomG7Protocol.parseBatteryInfo(value))
                0x21 -> pendingFirmwareDeferred?.complete(DexcomG7Protocol.parseFirmwareVersion(value))
                // 29/08/2026 (editor, RONDE 157, KRITIEKE FIX) — zie
                // DexcomG7Protocol.kt's kdoc bij [parseFirmwareVersion1]:
                // vraag-variant 1 (opcode 0x4A, ALTIJD als eerste geprobeerd,
                // zie FIRMWARE_REQUEST_VERSION_ORDER) krijgt antwoord onder
                // opcode 0x4B of een echo van 0x4A zelf — niet 0x21. Viel tot
                // deze ronde in de "onherkend"-tak hieronder en werd dus ten
                // onrechte als afwijzing behandeld, terwijl de sensor gewoon
                // een geldig antwoord stuurde.
                0x4A, 0x4B -> pendingFirmwareDeferred?.complete(DexcomG7Protocol.parseFirmwareVersion1(value))
                else -> {
                    // 28/08/2026 (editor, RONDE 151) — zie
                    // queryBatteryIfStale/queryFirmwareIfStale's kdoc: een
                    // onherkend antwoord (bv. de 2-byte "opcode 0x20 echo"
                    // die deze sensor als afwijzing terugstuurt op het
                    // firmwareverzoek) betekent bijna zeker "dit verzoek
                    // wordt niet begrepen/geaccepteerd" — fail-fast door de
                    // op dit moment wachtende deferred meteen met `null` af
                    // te ronden, i.p.v. de volle timeout te laten aflopen en
                    // zo onnodig verbindingstijd te verspillen (of de sensor
                    // zelf de kans te geven ongeduldig de verbinding te
                    // verbreken vóórdat het eigenlijke glucoseverzoek aan de
                    // beurt is).
                    when {
                        pendingFirmwareDeferred != null ->
                            DiagnosticFileLogger.log("DexcomG7: firmwareverzoek afgewezen/onherkend (opcode=$opcode bytes=${value.joinToString(",")}) — fail-fast")
                        pendingBatteryDeferred != null ->
                            DiagnosticFileLogger.log("DexcomG7: batterijverzoek afgewezen/onherkend (opcode=$opcode bytes=${value.joinToString(",")}) — fail-fast")
                        else ->
                            DiagnosticFileLogger.log("DexcomG7: unhandled Control opcode=$opcode bytes=${value.joinToString(",")}")
                    }
                    pendingFirmwareDeferred?.complete(null)
                    pendingBatteryDeferred?.complete(null)
                }
            }
        }

        /**
         * 17/08/2026 (editor, RONDE 112) — de volledige J-PAKE-koppel-
         * handshake, zie klasse-kdoc voor waarom dit een lineaire `suspend`-
         * functie is i.p.v. een geport generiek FSM. Elke stap: bouw het
         * pakket (DexcomG7Crypto.kt), schrijf het naar de juiste
         * characteristic(s) (via [writeChunked] voor ExtraData, rechtstreeks
         * voor Authentication — zie xDrip+'s `doNext()`-citaat in
         * DexcomG7Protocol.kt voor welke volgorde/welk kanaal), wacht op het
         * antwoord met een timeout, en stopt (disconnect, geen aparte
         * foutmelding-state) zodra iets misgaat — de bestaande backoff/
         * reconnect-logica in onConnectionStateChange handelt de rest af.
         */
        private suspend fun runPairingHandshake(
            gatt: BluetoothGatt,
            authChar: BluetoothGattCharacteristic,
            extraChar: BluetoothGattCharacteristic
        ) {
            val ctx = DexcomG7JpakeContext(pairingCode)
            jpakeContext = ctx

            // 28/08/2026 (editor, RONDE 148, na een bugreport die de
            // gebruiker van xDrip+ ZELF opnam terwijl v161 nog niet
            // getest was) — HCI-analyse van xDrip+'s eigen reconnects naar
            // een AL gebonden sensor toonde iets beslissends: TWEE
            // geslaagde reconnects, BEIDE met een hergebruikte LTK (`LE_
            // Start_Encryption` met een bestaande sleutel, binnen ~70ms na
            // de verbinding, GEEN verse SMP-onderhandeling zichtbaar) — en
            // in BEIDE gevallen sloeg xDrip+ de VOLLEDIGE ronde 0-3-
            // handshake hieronder over: de HCI-capture toont NUL schrijf-
            // acties naar ExtraData vóór de auth-aanvraag (opcode 0x02)
            // rechtstreeks op Authentication. Dat weerlegt Ronde 147's
            // hypothese volledig (die veronderstelde dat de sensor een
            // hergebruikte LTK juist NIET zou accepteren) — LTK-hergebruik
            // werkt prima, ALS de J-PAKE-rondes zelf ook worden overgeslagen.
            //
            // Dit is precies xDrip+'s eigen `Plugin.java`-gedrag
            // (`context.savedKey`/"RoundStart -> meteen RequestAuth", al in
            // Ronde 112's klasse-kdoc als bewust NIET geport genoteerd, toen
            // ingeschat als "puur een performance-optimalisatie, geen
            // correctheids-vereiste" — die inschatting blijkt nu FOUT: het
            // is kennelijk vereist voor de sensor om data vrij te geven op
            // een reconnect). `DexcomG7Crypto.kt`'s `calculateHash()` had
            // hier overigens AL ondersteuning voor (`context.savedKey ?:
            // getShortSharedKey(context)`), alleen nooit door de driver
            // hier gebruikt.
            //
            // [savedSessionKey]/[savedSessionKeyDeviceAddress] (klasse-kdoc
            // hierboven) worden na een VOLLEDIGE, geslaagde handshake
            // bewaard; hier wordt gecontroleerd of we voor DIT toestel al
            // een bruikbare sleutel hebben EN Android het toestel nog als
            // gebonden beschouwt (zonder geldige BLE-bond is een
            // hergebruikte sleutel zinloos — de sensor zou dan sowieso geen
            // versleutelde sessie herkennen).
            val cachedKey = savedSessionKey
            val canSkipJpake = cachedKey != null &&
                    savedSessionKeyDeviceAddress == gatt.device.address &&
                    gatt.device.bondState == BluetoothDevice.BOND_BONDED
            if (canSkipJpake) {
                ctx.savedKey = cachedKey
                DiagnosticFileLogger.log("DexcomG7: hergebruik opgeslagen sessiesleutel — ronde 0-3 overgeslagen (RONDE 148)")
            } else {
                // 27/08/2026 (editor, RONDE 128b, na live-test — ronde 1 kreeg nu
                // wél antwoord (dankzij de write-type-fix hierboven), maar
                // `validateRound1Packet` faalde alsnog met een 100% bevestigd
                // JUISTE koppelcode) — een subagent verifieerde xDrip+'s echte
                // ronde-sequencing tegen de vendored KEKS-broncode in
                // MTR93600/OpenApsAIMI (dev_OnePlusG7-branch,
                // plugins/libkeks/.../jamorham/keks/Plugin.java, zelf
                // rechtstreeks nagelezen — geciteerd `aNext()`/`sequencePacket()`/
                // `parameterFromState()`): de VOLGORDE hieronder was fundamenteel
                // verkeerd. `parameterFromState()` wordt in de echte state machine
                // pas gelezen NADAT `state` al is doorgeschoven naar de VOLGENDE
                // fase — het protocol is dus een vraag-antwoord-cyclus van VIER
                // stappen, niet drie:
                //   Stap A: een KALE `{0x0A,0x00}` naar Authentication, GEEN
                //           ExtraData-data — dit is puur een aftrap die de sensor
                //           vraagt om ZIJN EIGEN ronde-1-pakket te sturen.
                //   Stap B: pas nu sturen WIJ ons eigen ronde-1-pakket, getagd met
                //           param 1 (niet 0!).
                //   Stap C: ons ronde-2-pakket, getagd met param 2 (niet 1!).
                //   Stap D: ons ronde-3-pakket + de echte auth-aanvraag (ongewijzigd
                //           al correct, gebruikt sowieso geen KEYCMD-tag).
                // De oude code sloeg stap A helemaal over en stuurde in de eerste
                // uitwisseling al ons eigen ronde-1-pakket mee, getagd met param 0
                // — precies het patroon "data kwam wel terug, maar validatie
                // faalde" dat hier live werd waargenomen.
                val round1 = awaitExtraDataPacket {
                    writeCharacteristic(gatt, authChar, DexcomG7Protocol.buildRoundCommand(0))
                } ?: return failHandshake(gatt, "geen antwoord op de koppel-aftrap")
                ctx.receivedRound1 = round1
                if (!DexcomG7Jpake.validateRound1Packet(ctx)) {
                    logRound1ValidationFailure(ctx, round1)
                    return failHandshake(gatt, "ronde 1: ongeldig bewijs (verkeerde koppelcode?)")
                }

                // ---- Stap B: ons ronde-1-pakket, param 1 ----
                val round2 = awaitExtraDataPacket {
                    writeChunked(gatt, extraChar, DexcomG7Jpake.getRound1Packet(ctx).output())
                    writeCharacteristic(gatt, authChar, DexcomG7Protocol.buildRoundCommand(1))
                } ?: return failHandshake(gatt, "geen antwoord op ronde 2")
                ctx.receivedRound2 = round2
                if (!DexcomG7Jpake.validateRound2Packet(ctx)) return failHandshake(gatt, "ronde 2: ongeldig bewijs")

                // ---- Stap C: ons ronde-2-pakket, param 2 ----
                val round3 = awaitExtraDataPacket {
                    writeChunked(gatt, extraChar, DexcomG7Jpake.getRound2Packet(ctx).output())
                    writeCharacteristic(gatt, authChar, DexcomG7Protocol.buildRoundCommand(2))
                } ?: return failHandshake(gatt, "geen antwoord op ronde 3")
                ctx.receivedRound3 = round3
                if (!DexcomG7Jpake.validateRound3Packet(ctx)) return failHandshake(gatt, "ronde 3: ongeldig bewijs (verkeerde koppelcode?)")
            }

            // ---- Stap D: (indien niet overgeslagen) ons ronde-3-pakket +
            // de echte auth-aanvraag (ongewijzigd al correct, gebruikt
            // sowieso geen KEYCMD-tag). RONDE 148: het ronde-3-pakket wordt
            // ALLEEN meegestuurd als we het deze sessie ook echt hebben
            // afgeleid — bij een hergebruikte sleutel bestaat er domweg
            // geen vers ronde-3-pakket (xDrip+'s eigen capture toont hier
            // dan ook GEEN ExtraData-schrijfactie, rechtstreeks de
            // auth-aanvraag). ----
            val token = DexcomG7Protocol.randomToken()
            val authResponseBytes = awaitAuthIndication {
                if (!canSkipJpake) {
                    writeChunked(gatt, extraChar, DexcomG7Jpake.getRound3Packet(ctx).output())
                }
                writeCharacteristic(gatt, authChar, DexcomG7Protocol.buildAuthRequest(token))
            } ?: run {
                if (canSkipJpake) {
                    // RONDE 228 — "geen antwoord" is meestal een verbindingsstoring (bv. status 133),
                    // geen afwijzing van de sleutel. Pas na 3 keer op rij wissen.
                    keyNoAnswerCount++
                    if (keyNoAnswerCount >= 3) {
                        keyNoAnswerCount = 0
                        savedSessionKey = null
                        savedSessionKeyDeviceAddress = null
                        settings.setDexcomG7SavedSessionKey(slot, null, null)
                        DiagnosticFileLogger.log("DexcomG7: 3x geen antwoord op auth-aanvraag met hergebruikte sleutel — sleutel gewist (RONDE 228)")
                    } else {
                        DiagnosticFileLogger.log("DexcomG7: geen antwoord op auth-aanvraag met hergebruikte sleutel ($keyNoAnswerCount/3) — sleutel blijft bewaard (RONDE 228)")
                    }
                }
                return failHandshake(gatt, "geen antwoord op auth-aanvraag")
            }
            val authResponse = DexcomG7Protocol.parseAuthRequestResponse(authResponseBytes)
                ?: return failHandshake(gatt, "auth-aanvraag-antwoord te kort")

            // Verifieer dat de sensor ONZE eigen challenge (het token dat we
            // net verstuurden) correct met de gedeelde sleutel kon hashen —
            // zie DexcomG7Crypto.DexcomG7Jpake.calculateHash's kdoc.
            ctx.challenge = token
            val expectedHash = DexcomG7Jpake.calculateHash(ctx)
            if (expectedHash == null || !expectedHash.contentEquals(authResponse.theirProofHash)) {
                if (canSkipJpake) {
                    savedSessionKey = null
                    savedSessionKeyDeviceAddress = null
                    // 25/09/2026 (editor, RONDE 184) — zie kdoc bij het
                    // vorige wis-punt hierboven.
                    settings.setDexcomG7SavedSessionKey(slot, null, null)
                    DiagnosticFileLogger.log("DexcomG7: uitdaging-bewijs klopt niet met hergebruikte sleutel — sleutel gewist, volgende poging doet de volledige handshake")
                }
                return failHandshake(gatt, "uitdaging-bewijs klopt niet (verkeerde koppelcode?)")
            }

            // Beantwoord op onze beurt de NIEUWE uitdaging die de sensor
            // meestuurde.
            ctx.challenge = authResponse.theirChallenge
            val ourReplyHash = DexcomG7Jpake.calculateHash(ctx)
                ?: return failHandshake(gatt, "kon geen antwoord-hash berekenen")
            val statusBytes = awaitAuthIndication {
                writeCharacteristic(gatt, authChar, DexcomG7Protocol.buildAuthChallenge(ourReplyHash))
            } ?: return failHandshake(gatt, "geen statusantwoord ontvangen")
            val status = DexcomG7Protocol.parseAuthStatus(statusBytes)
                ?: return failHandshake(gatt, "statusantwoord onherkenbaar")

            // 27/09/2026 (editor, RONDE 195, op verzoek — na een logboek dat
            // liet zien dat volledige herkoppelingen sinds een bepaald moment
            // veel frequenter nodig waren dan de gebruikelijke ~5-6 uur,
            // zowel vóór als na een app-herstart, dus onafhankelijk van
            // Ronde 194's fix) — de bestaande logregels laten alleen ZIEN
            // DAT een volledige handshake nodig was, niet WAT de sensor
            // precies terugmeldde in `AuthStatusRx.bonded` (0 = niet
            // gekoppeld, 1 = gekoppeld, 3 = [needsRefresh], momenteel nergens
            // apart afgehandeld). Dit is de sensor's EIGEN opgave, los van
            // Android's koppelstatus (zie [ownBondNegotiationStartedAtMs]'s
            // kdoc voor dat onderscheid) — dus de enige manier om te zien
            // welke van de drie waarden hier steeds optreedt, en of dat
            // patroon verandert, is 'm rechtstreeks loggen.
            DiagnosticFileLogger.log("DexcomG7: AuthStatus authenticated=${status.authenticated} bonded=${status.bonded} raw=" + statusBytes.joinToString("") { "%02x".format(it) })

            if (!status.isAuthenticated) {
                lastFailureReason = "sensor wees de koppelcode af (authenticated=${status.authenticated})"
                _connectionState.value = ConnectionState.Error("Dexcom G7 authentication failed — check the pairing code.")
                runCatching { gatt.disconnect() }
                return
            }

            // 28/08/2026 (editor, RONDE 148) — authenticatie bevestigd geslaagd:
            // als dit een VOLLEDIGE handshake was (niet de hergebruikte-sleutel-
            // kortsluiting hierboven), bewaar de zojuist afgeleide sleutel nu
            // voor een volgende reconnect naar dit toestel.
            if (!canSkipJpake) {
                val derivedKey = DexcomG7Jpake.getShortSharedKey(ctx)
                if (derivedKey != null) {
                    savedSessionKey = derivedKey
                    savedSessionKeyDeviceAddress = gatt.device.address
                    // 25/09/2026 (editor, RONDE 184) — ook persistent
                    // opslaan (zie AppSettings.setDexcomG7SavedSessionKey's
                    // kdoc), zodat een volgende driver-start (bv. na een
                    // app-update) deze sleutel meteen weer kan inladen i.p.v.
                    // gedwongen een volledige handshake te moeten doen.
                    // RONDE 228 — pas definitief (persistent) opslaan na de eerste echte meting; de
                    // sensor brak soms direct na de handshake af, en een sleutel die de sensor zelf niet
                    // bewaarde gaf daarna "uitdaging-bewijs klopt niet".
                    sessionKeyConfirmed = false
                    pendingKeyToPersist = Pair(Base64.encodeToString(derivedKey, Base64.NO_WRAP), gatt.device.address)
                    DiagnosticFileLogger.log("DexcomG7: sessiesleutel voorlopig bewaard in geheugen; definitief na de eerste meting (RONDE 148, 184, 228)")
                }
            }

            // 28/08/2026 (editor, RONDE 148) — TERUGGEDRAAID naar de Ronde
            // 145-structuur (`if (!status.isBonded) { certExchange;
            // TIME_EXTENDED-wacht; createBond() } else { onAuthAndBondReady
            // (gatt) }`), NA Ronde 147's poging om dit altijd te laten lopen
            // plus een geforceerde `removeBond()`. xDrip+'s eigen HCI-
            // capture van een geslaagde reconnect (zie hierboven bij
            // [canSkipJpake]) toont GEEN TIME_EXTENDED-schrijfactie (opcode
            // 0x06) en GEEN `removeBond()`/hernieuwde SMP-onderhandeling
            // wanneer de sensor zichzelf al bonded meldt — rechtstreeks van
            // de AuthStatus-indicatie naar Control's CCCD. Ronde 147's
            // hypothese (sensor weigert hergebruikte LTK) is dus verworpen;
            // het WERKELIJKE probleem was het overbodig herhalen van de
            // volledige ronde 0-3-handshake (nu opgelost via
            // [savedSessionKey] hierboven), niet de bond-status-afhandeling
            // hieronder, die al klopte.
            if (!status.isBonded) {
                // 28/08/2026 (editor, RONDE 144) — op basis van xDrip+'s
                // eigen `Plugin.java`: `receivedResponse()`'s `ChallengeReply`-tak
                // schakelt PRECIES in dit geval — authenticatie gelukt, maar
                // nog niet gebonden — naar een aanvullende certificaat-
                // gebaseerde wederzijdse-authenticatiestap (SendCertificate0
                // t/m SendKeyChallengeOut) vóórdat TIME_EXTENDED geschreven
                // wordt. Ronde 141/142/143's live-tests bevestigen dit: de
                // sensor stuurde zijn bond-trigger-indicatie simpelweg nooit
                // zonder deze stap. Zie DexcomG7CertMaterial.kt's kdoc voor
                // de volledige herkomst van het benodigde sleutelmateriaal.
                if (!runCertificateExchange(gatt, authChar, extraChar)) {
                    return failHandshake(gatt, "certificaatuitwisseling mislukt")
                }

                // 28/08/2026 (editor, RONDE 141, op basis van een ECHTE
                // geslaagde koppeling — de gebruiker liet xDrip+ met dezelfde
                // sensor koppelen en leverde de HCI-snooplog uit DIE
                // bugreport aan). Dat bewijst wat Ronde 139's write-ack+vaste-
                // marge-aanpak nog miste: xDrip schrijft TIME_EXTENDED, wacht
                // op de Write Response — en wacht dan OOK nog op een
                // BINNENKOMENDE indicatie van de sensor zelf op hetzelfde
                // Authentication-kanaal (in de capture: bytes 06,00 — exact
                // [DexcomG7Protocol.isBondTrigger]'s TIME_EXTENDED_3-variant).
                // Pas 130ms NA die indicatie roept xDrip zijn koppelfunctie
                // aan. Dat komt letterlijk overeen met wat
                // `DexcomG7Protocol.TIME_EXTENDED`'s eigen kdoc al beschreef
                // ("de sensor vraagt om nu te bonden") maar wat nooit
                // daadwerkelijk afgewacht werd — de vaste 500ms-marge uit
                // Ronde 139 was een educated guess die de VERKEERDE
                // voorwaarde afwachtte (de eigen write-ack) i.p.v. het
                // ECHTE signaal (de sensor's eigen bond-trigger-indicatie).
                // Nu: dezelfde `awaitAuthIndication`-helper als alle andere
                // stappen in deze handshake, gewacht op de indicatie die
                // TIME_EXTENDED oplevert, en pas dan createBond().
                val bondTrigger = awaitAuthIndication {
                    writeCharacteristic(gatt, authChar, DexcomG7Protocol.TIME_EXTENDED)
                }
                when {
                    bondTrigger == null ->
                        DiagnosticFileLogger.log("DexcomG7: geen indicatie ontvangen na TIME_EXTENDED (timeout) — ga toch door met createBond(), maar dit wijkt af van het geverifieerde xDrip-patroon")
                    !DexcomG7Protocol.isBondTrigger(bondTrigger) ->
                        DiagnosticFileLogger.log("DexcomG7: onverwachte indicatie na TIME_EXTENDED (geen herkende bond-trigger): ${bondTrigger.joinToString(",")}")
                    else ->
                        DiagnosticFileLogger.log("DexcomG7: bond-trigger ontvangen, createBond() nu aanroepen")
                }
                // RONDE 224 — verbrak de sensor de verbinding al vóór de bond-trigger
                // (log 09/10: status 19, ~0,3 s na TIME_EXTENDED), dan heeft
                // createBond() op een dode link geen zin: Android probeert dan zelf
                // 30 s lang te verbinden/koppelen zonder dat er ooit een
                // koppelvenster komt. Afbreken en bij de volgende poging opnieuw.
                if (bondTrigger == null && bluetoothGatt !== gatt) {
                    DiagnosticFileLogger.log(
                        "DexcomG7: sensor verbrak de verbinding VÓÓR de bond-trigger — createBond() overgeslagen " +
                            "(de sensor accepteert nu geen nieuwe koppeling; mogelijk nog een oude koppeling/rustperiode aan sensorzijde) (RONDE 224)"
                    )
                    return failHandshake(gatt, "sensor verbrak vóór de bond-trigger")
                }
                pendingAfterBond = { onAuthAndBondReady(gatt) }
                // 27/08/2026 (editor, RONDE 138, na live-test — Bond state ging
                // steevast Unpaired -> Pairing -> ~250-300ms later status=19
                // (GATT_CONN_TERMINATE_PEER_USER), ZONDER dat ooit een
                // ACTION_PAIRING_REQUEST-broadcast binnenkwam, dus ook zonder dat
                // Android's systeemdialoog ooit verscheen — de sensor haakt zelf
                // af, diep in de BLE-koppelonderhandeling, ver vóór er sprake kan
                // zijn van een dialoog) — het probleem zat dus NIET bij het
                // onderdrukken/niet-onderdrukken van een dialoog (Ronde 136/137),
                // maar zit vóór dat punt.
                //
                // Onderzoek van xDrip+'s eigen G6-driver (Ob1G5CollectionService.
                // java, NightscoutFoundation/xDrip) bevestigt bovendien dat xDrip
                // op Android 8+ HELEMAAL geen ACTION_PAIRING_REQUEST-receiver meer
                // registreert ("Not registering pairing receiver on Android 8+")
                // — dat bevestigt onafhankelijk dat deze broadcast op moderne
                // Android sowieso niet (betrouwbaar) bij losse apps aankomt, wat
                // hier ook precies is waargenomen.
                //
                // De blijvende, plain `gatt.device.createBond()`-aanroep gebruikt
                // TRANSPORT_AUTO — op een device dat zowel classic (BR/EDR) als
                // LE ondersteunt kan Android dan een classic/dual koppelpoging
                // proberen naast/in plaats van LE, wat een LE-only accessoire als
                // de G7 (geen BR/EDR-radio) direct kan doen afhaken zodra de
                // koppelonderhandeling op dat verkeerde transport start — een
                // bekend Android BLE-koppelvalkuiltje, zie o.a. AOSP-issues en
                // meerdere community-rapporten met exact dit symptoom (BONDING ->
                // vrijwel onmiddellijke disconnect, geen dialoog).
                //
                // 27/08/2026 (editor, RONDE 138c, na build-fout — "Too many
                // arguments for 'fun createBond(): Boolean'") — CORRECTIE op
                // Ronde 138's kdoc: `createBond(int transport)` is WEL sinds
                // API 30 aanwezig in AOSP, maar staat gemarkeerd als
                // `@SystemApi` — hij zit dus niet in de publieke android.jar-
                // stub waartegen we compileren (compileSdk 34), vandaar de
                // compilerfout. Reflectie is de gangbare workaround hiervoor
                // (o.a. bij meerdere BLE-bibliotheken op GitHub) — de methode
                // zelf vereist geen system-permissie, ze is alleen uit de
                // publieke SDK-stub weggelaten. Met try/catch-fallback naar de
                // gewone, publieke `createBond()` als reflectie om wat voor
                // reden dan ook faalt (oudere Android-versie, hidden-API-
                // restrictie, fabrikant-afwijking, etc.) — nooit een harde
                // crash, hooguit terug naar het oude (TRANSPORT_AUTO-)gedrag.
                //
                // 27/09/2026 (editor, RONDE 194) — zie
                // [ownBondNegotiationStartedAtMs]'s kdoc: gezet vlak vóór deze
                // aanroep, zodat de bond-state-listener in
                // [registerBondReceiver] straks weet dat een eventuele
                // "niet gekoppeld -> gekoppeld"-overgang het gevolg is van
                // DEZE aanroep, en dus de zojuist bewaarde [savedSessionKey]
                // niet meteen weer weggooit.
                ownBondNegotiationStartedAtMs = System.currentTimeMillis()
                runCatching {
                    var usedReflectiveTransportLe = false
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        usedReflectiveTransportLe = runCatching {
                            val method = BluetoothDevice::class.java.getMethod(
                                "createBond",
                                Int::class.javaPrimitiveType
                            )
                            method.invoke(gatt.device, BluetoothDevice.TRANSPORT_LE)
                            true
                        }.getOrElse {
                            DiagnosticFileLogger.log("DexcomG7: reflectieve createBond(TRANSPORT_LE) faalde: ${it.message}")
                            false
                        }
                    }
                    if (!usedReflectiveTransportLe) {
                        gatt.device.createBond()
                    }
                }
            } else {
                onAuthAndBondReady(gatt)
            }
        }

        private fun failHandshake(gatt: BluetoothGatt, reason: String) {
            DiagnosticFileLogger.log("DexcomG7: pairing handshake mislukt: $reason")
            runCatching { gatt.disconnect() }
        }

        /**
         * 28/08/2026 (editor, RONDE 145, na de eerste ECHT geslaagde bonding
         * — bewijs: v158's bugreport toonde voor het eerst
         * `AuthStatusRx.isBonded == true` op een reconnect, dus de
         * certificaat-stap uit Ronde 144 werkt — maar de daaropvolgende
         * glucose-aanvraag kreeg nooit antwoord: de sensor verbrak de
         * verbinding (reden 0x13) ~200ms na de aanvraag, exact hetzelfde
         * "schrijf-ack, dan meteen weg"-patroon als de vele vorige rondes,
         * nu op een ANDERE plek in het protocol). Directe vergelijking met
         * xDrip+'s EIGEN bewezen geslaagde HCI-capture (dezelfde sessie als
         * Ronde 141-144's bewijs) op exact dit punt: xDrip+'s Control-
         * characteristic-CCCD-schrijf wordt gevolgd door een
         * `HandleValueInd` (INDICATIE) als antwoord op de glucose-aanvraag —
         * niet een `HandleValueNotif` (NOTIFICATIE). `useIndication = false`
         * hier was dus fout — de sensor verwacht dat wij indicaties
         * inschakelen op de Control-characteristic (net als op
         * Authentication), en verbreekt de verbinding zodra de aanvraag
         * binnenkomt op een kanaal dat daar niet klaar voor staat. */
        private fun onAuthAndBondReady(gatt: BluetoothGatt) {
            val controlChar = charControl
            if (controlChar == null) {
                _connectionState.value = ConnectionState.Error("Control characteristic missing.")
                runCatching { gatt.disconnect() }
                return
            }
            enableNotify(gatt, controlChar, useIndication = true) {
                activeGlucoseRequestJob = scope.launch { requestGlucose(gatt, controlChar) }
            }
        }

        private suspend fun requestGlucose(gatt: BluetoothGatt, controlChar: BluetoothGattCharacteristic) {
            // 28/08/2026 (editor, RONDE 150, op verzoek om ook batterij- en
            // firmwareversie-data terug te geven, zoals xDrip dat ook netjes
            // doet) — batterij/firmware VÓÓR het glucoseverzoek
            // opgevraagd, precies dezelfde volgorde als DexcomG6Driver.kt's
            // runControlSequence() (mirror van xDrip+'s eigen
            // checkVersionAndBattery()-vóór-doGetData()-volgorde). Bewust NA
            // een geslaagde verbinding/CCCD-indicatie-inschakeling (deze
            // functie wordt pas aangeroepen vanuit onAuthAndBondReady()) en
            // bewust NIET blokkerend voor de glucose-uitwisseling zelf: een
            // timeout hier laat het glucoseverzoek gewoon doorgaan, zodat
            // dit nieuwe, nog niet tegen een echte G7 geverifieerde pad de
            // al bewezen kernfunctionaliteit niet in gevaar kan brengen.
            queryBatteryIfStale(gatt, controlChar)
            queryFirmwareIfStale(gatt, controlChar)

            val deferred = CompletableDeferred<DexcomG7Protocol.GlucoseRx?>()
            pendingGlucoseDeferred = deferred
            writeCharacteristic(gatt, controlChar, DexcomG7Protocol.buildGlucoseRequest())
            val result = withTimeoutOrNull(GLUCOSE_TIMEOUT_MS) { deferred.await() }
            pendingGlucoseDeferred = null
            if (result == null) {
                DiagnosticFileLogger.log("DexcomG7: geen glucose-antwoord binnen timeout")
                runCatching { gatt.disconnect() }
                return
            }
            // RONDE 227 — historie opvullen VÓÓR de actuele meting wordt doorgegeven, zodat
            // de readings (smoothing/AAPS) in tijdsvolgorde binnenkomen.
            val prevConnectedAtMs = runCatching { settings.getDexcomG7LastConnectedAtMsOnce(slot) }.getOrNull()
            runCatching { runBackfillIfNeeded(gatt, controlChar, result, prevConnectedAtMs) }
                .onFailure { DiagnosticFileLogger.log("DexcomG7: backfill-fout: ${it.message}") }
            handleGlucoseResult(gatt, result)
        }

        /**
         * RONDE 227 — vult een gat in de metingen op via opcode 0x59 (xDrip+-protocol, zie
         * [DexcomG7Protocol.buildBackfillRequest]). Alleen als het gat > 8 min is; max 24 u
         * terug, niet vóór de sensorstart; zonder bekende vorige verbinding 6 u. Mislukt het,
         * dan hooguit elke 15 min opnieuw (kost verbindingstijd).
         */
        private suspend fun runBackfillIfNeeded(
            gatt: BluetoothGatt,
            controlChar: BluetoothGattCharacteristic,
            rx: DexcomG7Protocol.GlucoseRx,
            prevConnectedAtMs: Long?
        ) {
            val backChar = charBackfill
            if (backChar == null) {
                DiagnosticFileLogger.log("DexcomG7: backfill-characteristic ontbreekt — overgeslagen")
                return
            }
            val state = DexcomG6CalibrationState.fromRaw(rx.calibrationStateRaw)
            if (!(state.usableGlucose() || state.insufficientCalibration())) return
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastBackfillAttemptAtMs < BACKFILL_RETRY_INTERVAL_MS) return
            val measuredAtMs = nowMs - rx.ageSeconds.coerceAtLeast(0) * 1000L
            val sinceMs = prevConnectedAtMs ?: (nowMs - BACKFILL_FRESH_WINDOW_MS)
            if (measuredAtMs - sinceMs < BACKFILL_MIN_GAP_MS) return
            val windowStartMs = maxOf(sinceMs - 5 * 60_000L, nowMs - BACKFILL_MAX_WINDOW_MS)
            val startClock = (rx.clock - (measuredAtMs - windowStartMs) / 1000L).coerceAtLeast(1L)
            val endClock = rx.clock
            if (endClock <= startClock) return
            lastBackfillAttemptAtMs = nowMs
            DiagnosticFileLogger.log("DexcomG7: backfill aangevraagd, klok $startClock..$endClock (gat ${(measuredAtMs - sinceMs) / 60_000L} min) (RONDE 227)")

            val notifyReady = CompletableDeferred<Unit>()
            enableNotify(gatt, backChar, useIndication = false) { notifyReady.complete(Unit) }
            if (withTimeoutOrNull(5_000L) { notifyReady.await() } == null) {
                DiagnosticFileLogger.log("DexcomG7: backfill-notificaties inschakelen duurde te lang — overgeslagen")
                return
            }
            synchronized(backfillBuffer) { backfillBuffer.reset() }
            backfillLastByteAtMs = 0L
            backfillCollecting = true
            val control = CompletableDeferred<Boolean>()
            pendingBackfillControl = control
            try {
                writeCharacteristic(gatt, controlChar, DexcomG7Protocol.buildBackfillRequest(startClock, endClock))
                withTimeoutOrNull(5_000L) { control.await() }
                val expectedBytes = ((endClock - startClock) / 300L + 2) * 9L
                val deadline = System.currentTimeMillis() + BACKFILL_TIMEOUT_MS
                while (System.currentTimeMillis() < deadline) {
                    delay(300L)
                    val size = synchronized(backfillBuffer) { backfillBuffer.size() }
                    if (size >= expectedBytes) break
                    val last = backfillLastByteAtMs
                    if (size > 0 && last > 0 && System.currentTimeMillis() - last > 2_000L) break
                }
            } finally {
                backfillCollecting = false
                pendingBackfillControl = null
            }
            val raw = synchronized(backfillBuffer) { backfillBuffer.toByteArray() }
            val records = DexcomG7Protocol.parseBackfill(raw)
            DiagnosticFileLogger.log("DexcomG7: backfill ontvangen: ${raw.size} bytes, ${records.size} records")

            val startedAt = if (sensorStartedAtMs != 0L) sensorStartedAtMs else nowMs
            val toEmit = records.asSequence()
                .map { rec -> rec to (measuredAtMs - (rx.clock - rec.clock) * 1000L) }
                .filter { (_, t) -> t <= measuredAtMs - 150_000L && t >= nowMs - 26 * 3_600_000L }
                // RONDE 250 — de live meting van die verbinding is al doorgegeven (tijdstip = ontvangst,
                // enkele seconden later dan de sensorklok): zonder deze marge kwam hij als dubbele meting terug.
                .filter { (_, t) -> prevConnectedAtMs == null || t > prevConnectedAtMs + 60_000L }
                .filter { (rec, _) ->
                    val st = DexcomG6CalibrationState.fromRaw(rec.calibrationStateRaw)
                    st.usableGlucose() || st.insufficientCalibration()
                }
                .filter { (rec, _) -> rec.glucoseMgdl in 39..401 }
                // RONDE 255 — zet de sensortijd op het 5-minutenraster van de live-metingen
                // (live tijd min een veelvoud van 5 min). De sensorklok heeft een andere fase dan onze
                // ontvangsttijden (soms 2-3 min ernaast): AAPS zag dat als onregelmatige data ("herberekend",
                // gele driehoek) of als dubbele waarde (rode regel).
                .map { (rec, t) ->
                    val steps = Math.round((nowMs - t) / 300_000.0).coerceAtLeast(1L)
                    rec to (nowMs - steps * 300_000L)
                }
                .distinctBy { it.second }
                .sortedBy { it.second }
                .toList()
            for ((rec, t) in toEmit) {
                _readings.emit(
                    GlucoseReading(
                        glucoseMgdl = rec.glucoseMgdl.toDouble(),
                        trendMgdlPerMin = (if (rec.trendRaw != 127) rec.trendRaw / 10.0 else 0.0).toFloat(),
                        timestampMs = t,
                        sensorStartedAtMs = startedAt,
                        sensorType = SensorType.DEXCOM_G7
                    )
                )
            }
            DiagnosticFileLogger.log("DexcomG7: backfill doorgegeven: ${toEmit.size} metingen (RONDE 227)")
        }

        /** Zie [requestGlucose]'s kdoc voor de volgorde-overweging — letterlijk
         *  dezelfde staleness-cache-aanpak als DexcomG6Driver.kt's eigen
         *  batterijverzoek (BATTERY_QUERY_INTERVAL_MS, per-slot opgeslagen
         *  via AppSettings). Een timeout/`null`-antwoord wordt alleen gelogd
         *  — geen disconnect, geen invloed op de rest van deze cyclus. */
        /**
         * 28/08/2026 (editor, RONDE 151, CRITIEKE FIX — na live-test van
         * v164: "Hij geeft maar 1 keer bij opstarten connectie") — de
         * gebruiker's eigen diagnostiek-logbestand
         * (`fclglucolink_2026-08-28 17.58.txt`) laat exact zien wat er
         * misging: elke reconnect NA de eerste (die een volledige,
         * verse koppeling deed) schreef eerst het batterijverzoek
         * (oversloegen, want binnen 8u), toen het firmwareverzoek — de
         * sensor antwoordde daarop met `"unhandled Control opcode=32
         * bytes=32,2"` (opcode 0x20, een 2-byte echo van ONS EIGEN
         * opcode, GEEN opcode 0x21 met 18+ bytes zoals verwacht) — deze
         * sensor wijst het firmwareverzoek dus gewoon af. Omdat Ronde
         * 150's [queryFirmwareIfStale] de "laatst opgevraagd"-tijdstempel
         * ALLEEN bij een GESLAAGDE parse wegschreef (via
         * `setDexcomG7FirmwareInfo`), bleef die stempel voor deze sensor
         * voor altijd `null` — dus werd de AFGEWEZEN aanvraag bij ELKE
         * volgende reconnect herhaald, niet eens per 30 dagen. Erger: de
         * sensor bleek zelf, ~3,3s na die afwijzing, de verbinding te
         * verbreken (status=19) — VOORDAT het glucoseverzoek ooit
         * verstuurd werd. Resultaat: vrijwel elke reconnect na de eerste
         * strandde, precies het gemelde symptoom. Twee fixes hieronder:
         * (1) een APARTE "laatst GEPROBEERD"-tijdstempel (zie
         * AppSettings.setDexcomG7BatteryQueryAttemptAtMs/
         * setDexcomG7FirmwareQueryAttemptAtMs), geschreven VÓÓR de
         * schrijf-/wachtstap, dus onafhankelijk van succes — mirror van
         * DexcomG6Driver.kt's `setDexcomG6LastVersion2QueryAtMs`-patroon,
         * dat dit al goed deed; (2) [handleControlNotification] geeft nu
         * een ONHERKEND opcode meteen door aan een op dat moment
         * WACHTENDE batterij-/firmwaredeferred (fail-fast) i.p.v. de
         * volle 10-seconden-timeout te laten aflopen — zowel om geen
         * kostbare verbindingstijd te verspillen als om het risico te
         * verkleinen dat de sensor zelf ongeduldig wordt en de
         * verbinding verbreekt vóórdat het glucoseverzoek aan de beurt
         * is.
         */
        private suspend fun queryBatteryIfStale(gatt: BluetoothGatt, controlChar: BluetoothGattCharacteristic) {
            val lastAttempt = settings.getDexcomG7BatteryQueryAttemptAtMsOnce(slot)
            val stale = lastAttempt == null || System.currentTimeMillis() - lastAttempt > BATTERY_QUERY_INTERVAL_MS
            if (!stale) return
            settings.setDexcomG7BatteryQueryAttemptAtMs(slot, System.currentTimeMillis())
            val deferred = CompletableDeferred<DexcomG7Protocol.BatteryInfoRx?>()
            pendingBatteryDeferred = deferred
            writeCharacteristic(gatt, controlChar, DexcomG7Protocol.buildBatteryInfoRequest())
            val battery = withTimeoutOrNull(BATTERY_TIMEOUT_MS) { deferred.await() }
            pendingBatteryDeferred = null
            if (battery != null) {
                DiagnosticFileLogger.log("DexcomG7: battery voltageA=${battery.voltageA} voltageB=${battery.voltageB} temp=${battery.temperatureC} status=${battery.status} resistance=${battery.resistance} runtimeDays=${battery.runtimeDays}")
                // 29/08/2026 (editor, RONDE 159) — status/resistance/
                // runtimeDays waren al langer beschikbaar in BatteryInfoRx,
                // nu ook opgeslagen — zie AppSettings.kt's kdoc.
                settings.setDexcomG7BatteryInfo(
                    slot, battery.voltageA, battery.voltageB, battery.temperatureC, System.currentTimeMillis(),
                    battery.status, battery.resistance, battery.runtimeDays
                )
            } else {
                DiagnosticFileLogger.log("DexcomG7: battery query timed out of niet ondersteund (pas over ${BATTERY_QUERY_INTERVAL_MS / 60_000}min weer geprobeerd)")
            }
        }

        /**
         * Zie [queryBatteryIfStale]'s kdoc voor de RONDE 151-fix
         * (attempt-tijdstempel, niet succes-tijdstempel). RONDE 152 voegt
         * hier bovenop: probeer xDrip+'s EIGEN prioriteitsvolgorde uit
         * `requiredNextFirmwareDetailsType()` — versie 1 (opcode 0x4A)
         * EERST, dan versie 0 (opcode 0x20, alleen relevant voor G7's
         * 6-karakter-txid-vorm), dan versie 2 (opcode 0x52) als laatste
         * redmiddel — i.p.v. Ronde 150's eenmalige (en, bleek uit een
         * live-test, verkeerd geraden) versie-0-poging. Dankzij Ronde 151's
         * fail-fast-dispatch resolvet een AFGEWEZEN variant vrijwel
         * onmiddellijk (geen 10s wachttijd meer per stap), dus drie
         * pogingen na elkaar proberen kost in de praktijk nauwelijks
         * verbindingstijd. Stopt bij de EERSTE geslaagde parse.
         */
        private suspend fun queryFirmwareIfStale(gatt: BluetoothGatt, controlChar: BluetoothGattCharacteristic) {
            val lastAttempt = settings.getDexcomG7FirmwareQueryAttemptAtMsOnce(slot)
            val stale = lastAttempt == null || System.currentTimeMillis() - lastAttempt > FIRMWARE_QUERY_INTERVAL_MS
            if (!stale) return
            settings.setDexcomG7FirmwareQueryAttemptAtMs(slot, System.currentTimeMillis())
            for (version in FIRMWARE_REQUEST_VERSION_ORDER) {
                val deferred = CompletableDeferred<DexcomG7Protocol.FirmwareVersionRx?>()
                pendingFirmwareDeferred = deferred
                writeCharacteristic(gatt, controlChar, DexcomG7Protocol.buildFirmwareVersionRequest(version))
                val firmware = withTimeoutOrNull(FIRMWARE_TIMEOUT_MS) { deferred.await() }
                pendingFirmwareDeferred = null
                if (firmware != null) {
                    DiagnosticFileLogger.log(
                        "DexcomG7: firmware=${firmware.firmwareVersion} bt=${firmware.bluetoothFirmwareVersion} hw=${firmware.hardwareVersion} " +
                                "other=${firmware.otherFirmwareVersion} asic=${firmware.asic} build=${firmware.buildVersion} versionCode=${firmware.versionCode} " +
                                "inactiveDays=${firmware.inactiveDays} maxRuntimeDays=${firmware.maxRuntimeDays} maxInactiveDays=${firmware.maxInactiveDays} serial=${firmware.serial} (versie=$version)"
                    )
                    // 29/08/2026 (editor, RONDE 159) — alle velden die
                    // FirmwareVersionRx meegeeft nu doorgegeven, niet meer
                    // alleen de eerste drie — zie AppSettings.kt's kdoc.
                    settings.setDexcomG7FirmwareInfo(
                        slot, firmware.firmwareVersion, firmware.bluetoothFirmwareVersion, firmware.hardwareVersion, System.currentTimeMillis(),
                        firmware.otherFirmwareVersion, firmware.asic, firmware.buildVersion, firmware.versionCode,
                        firmware.inactiveDays, firmware.maxRuntimeDays, firmware.maxInactiveDays, firmware.serial
                    )
                    // 25/09/2026 (editor, RONDE 185) — een openstaande
                    // looptijd-correctie van een verse bond-onderhandeling
                    // (zie het klasse-veld se kdoc bij
                    // [pendingRunningTimeCorrectionOldSerial]) nu consumeren:
                    // als dit serienummer gelijk is aan het serienummer van
                    // VÓÓR die reset, was het toch dezelfde fysieke sensor —
                    // de reset ongedaan maken door de oude starttijd terug te
                    // zetten. Altijd consumeren (op `null` zetten), ook als
                    // er geen match is of geen serienummer in dit antwoord
                    // zat — een openstaande correctie hoort maar één keer
                    // toegepast te (kunnen) worden.
                    val oldSerial = pendingRunningTimeCorrectionOldSerial
                    val oldStartedAtMs = pendingRunningTimeCorrectionOldStartedAtMs
                    pendingRunningTimeCorrectionOldSerial = null
                    pendingRunningTimeCorrectionOldStartedAtMs = null
                    if (oldSerial != null && oldStartedAtMs != null && firmware.serial > 0 && firmware.serial == oldSerial) {
                        settings.setDexcomG7SessionStartedAtMs(slot, oldStartedAtMs)
                        DiagnosticFileLogger.log("DexcomG7: zelfde serienr ($oldSerial) bevestigd na verse bond — looptijd-reset ongedaan gemaakt (RONDE 185)")
                    }
                    // RONDE 271 (op verzoek: "de echte einde melding die mag bij elke nieuwe
                    // sensor activatie in de agenda komen") — pas HIER, NA de eventuele
                    // looptijd-reset-correctie hierboven, anders zou bij dezelfde fysieke sensor
                    // de (dan alweer achterhaalde) net-gereset starttijd gebruikt worden in plaats
                    // van de teruggezette oude. [firmware.maxRuntimeDays] komt rechtstreeks van de
                    // sensor zelf (zie DexcomG7Protocol.kt's FirmwareVersionRx), -1 als niet
                    // aanwezig.
                    if (firmware.maxRuntimeDays > 0) {
                        appContext?.let { ctx ->
                            val sessionStartedAtMs = settings.dexcomG7SessionStartedAtMs(slot).first()
                            if (sessionStartedAtMs != null) {
                                SensorEndOfWearScheduler.scheduleIfNeeded(
                                    ctx, settings, slot, "Dexcom G7",
                                    sessionStartedAtMs + firmware.maxRuntimeDays * 24L * 60 * 60 * 1000
                                )
                            }
                        }
                    }
                    return
                }
                DiagnosticFileLogger.log("DexcomG7: firmware-versie $version afgewezen/onherkend, volgende poging")
            }
            DiagnosticFileLogger.log("DexcomG7: firmware niet ondersteund/afgewezen na alle varianten (pas over ${FIRMWARE_QUERY_INTERVAL_MS / 86_400_000}d weer geprobeerd)")
        }

        /**
         * 27/08/2026 (editor, RONDE 130, na een live-test die ondanks de
         * Ronde 128/128b-fixes nog steeds "ronde 1: ongeldig bewijs" gaf,
         * ~250-400ms na de aftrap) — [trigger] wordt nu UITGEVOERD NADAT de
         * deferred al klaarstaat, niet ervoor. De oude volgorde (eerst
         * schrijven, dan pas de deferred aanmaken) had een — weliswaar smal —
         * race-venster: `writeCharacteristic()` keert meteen terug zodra de
         * OS-write is aangeboden, en de GATT-notificatie-callback loopt op
         * een ANDER thread (Binder-pool) dan deze coroutine. Kwam de
         * ExtraData-notificatie al binnen vóórdat
         * `pendingExtraDataPacketDeferred` gezet was, dan werd het pakket
         * stilzwijgend "verbruikt" door een lege deferred (no-op complete())
         * en verdween het uit de accumulator — een volgend, ONVOLLEDIG of
         * met een latere notificatie vermengd pakket kon dan alsnog de NIEUW
         * aangemaakte deferred vullen, met precies dit symptoom (snel, maar
         * ONGELDIG). Op zich een smal venster (BLE-rondetrip is normaliter
         * ruim boven de paar CPU-instructies ertussen), maar goedkoop en
         * correct om te sluiten, en niet uit te sluiten als (mede)oorzaak op
         * een trager/drukker toestel. Zie ook [logRound1ValidationFailure]
         * hieronder: mocht dit de oorzaak NIET blijken (ronde 1 faalt na deze
         * fix nog steeds), dan geeft die logging de ruwe bytes om het
         * daadwerkelijk te kunnen narekenen i.p.v. verder te gokken.
         */
        /**
         * 28/08/2026 (editor, RONDE 144) — xDrip+'s `Plugin.java`
         * `SendCertificate0` t/m `SendKeyChallengeOut`-toestandsketen,
         * letterlijk in volgorde gevolgd (zie DexcomG7CertMaterial.kt's kdoc
         * voor waarom dit nodig bleek en waar het sleutelmateriaal vandaan
         * komt):
         *  1. Kondig deel A aan (opcode 0x0b, which=0), wacht op de sensor se
         *     bevestigings-indicatie, stuur dan deel A zelf via ExtraData
         *     (chunked, net als de J-PAKE-rondepakketten hierboven).
         *  2. Zelfde voor deel B (which=1).
         *  3. Stuur een eigen willekeurige 16-byte "sign challenge" (opcode
         *     0x0c), de sensor se indicatie-antwoord bevat (na de eerste 2
         *     header-bytes) DIENS 16-byte uitdaging aan ONS terug — die
         *     ondertekenen we met de EC-privésleutel uit deel C
         *     ([DexcomG7Crypto.signWithCertPrivateKey]).
         *  4. Stuur die 64-byte handtekening via ExtraData, gevolgd door het
         *     vaste `CHALLENGE_OUT`-commando (opcode 0x0d) op Authentication,
         *     wacht op een indicatie (de inhoud wordt, precies zoals in
         *     xDrip+'s eigen `Plugin.java` — geen `case SendKeyChallengeOut`
         *     in `receivedResponse()` — niet geïnspecteerd, alleen als
         *     synchronisatiepunt gebruikt vóór de TIME_EXTENDED-stap
         *     hierna).
         * Geeft `false` terug (en logt) zodra een van de sensor-antwoorden
         * uitblijft — de aanroeper (`runPairingHandshake`) breekt dan af via
         * de bestaande `failHandshake`-route.
         */
        private suspend fun runCertificateExchange(
            gatt: BluetoothGatt,
            authChar: BluetoothGattCharacteristic,
            extraChar: BluetoothGattCharacteristic
        ): Boolean {
            awaitAuthIndication {
                writeCharacteristic(gatt, authChar, DexcomG7Protocol.buildCertInfoRequest(0, DexcomG7CertMaterial.PART_A.size))
            } ?: run {
                DiagnosticFileLogger.log("DexcomG7: geen antwoord op certificaat-info-verzoek deel A")
                return false
            }
            writeChunked(gatt, extraChar, DexcomG7CertMaterial.PART_A)

            awaitAuthIndication {
                writeCharacteristic(gatt, authChar, DexcomG7Protocol.buildCertInfoRequest(1, DexcomG7CertMaterial.PART_B.size))
            } ?: run {
                DiagnosticFileLogger.log("DexcomG7: geen antwoord op certificaat-info-verzoek deel B")
                return false
            }
            writeChunked(gatt, extraChar, DexcomG7CertMaterial.PART_B)

            val ourChallenge = DexcomG7Protocol.randomSignChallenge()
            val sensorChallenge = awaitAuthIndication {
                writeCharacteristic(gatt, authChar, DexcomG7Protocol.buildSignChallenge(ourChallenge))
            }
            if (sensorChallenge == null || sensorChallenge.size < 18) {
                DiagnosticFileLogger.log("DexcomG7: geen (of te korte) sign-challenge-indicatie van de sensor")
                return false
            }
            DiagnosticFileLogger.log("DexcomG7: sign-challenge-indicatie van sensor (${sensorChallenge.size} B): " + sensorChallenge.joinToString("") { "%02x".format(it) })
            // RONDE 227 — log 9/10: de sensor weigerde ruim 3,5 uur lang met
            // `0c 0f` + 16 nul-bytes (geen echte uitdaging) en verbrak direct; pas na een
            // telefoonherstart kwam `0c 00` + echte uitdaging. Herken de weigering meteen.
            val challengeStatus = sensorChallenge[1].toInt() and 0xFF
            val challengeAllZero = (2 until 18).all { sensorChallenge[it].toInt() == 0 }
            if (challengeStatus != 0 || challengeAllZero) {
                DiagnosticFileLogger.log("DexcomG7: sensor WEIGERT de certificaatronde (status=0x%02x, uitdaging %s) — telefoon-Bluetooth uit/aan of herstart helpt vermoedelijk (RONDE 227)".format(
                    challengeStatus, if (challengeAllZero) "alleen nullen" else "aanwezig"))
                scope.launch {
                    runCatching {
                        settings.setDexcomG7Hint(slot, "Sensor weigert koppelen (code 0x%02x). Zet Bluetooth van de telefoon uit en aan; helpt dat niet, herstart de telefoon.".format(challengeStatus))
                    }
                }
                return false
            }
            val presponse = signWithCertPrivateKey(DexcomG7CertMaterial.PART_C, sensorChallenge.copyOfRange(2, 18))
            DiagnosticFileLogger.log("DexcomG7: eigen handtekening (${presponse.size} B): " + presponse.joinToString("") { "%02x".format(it) })

            val challengeOutReply = awaitAuthIndication {
                writeChunked(gatt, extraChar, presponse)
                writeCharacteristic(gatt, authChar, DexcomG7Protocol.CHALLENGE_OUT)
            } ?: run {
                DiagnosticFileLogger.log("DexcomG7: geen antwoord op CHALLENGE_OUT")
                return false
            }
            // RONDE 226 — de sensor-reactie op CHALLENGE_OUT werd nooit gelezen; log de
            // ruwe bytes om te zien of de sensor onze handtekening afwijst.
            DiagnosticFileLogger.log("DexcomG7: antwoord op CHALLENGE_OUT (${challengeOutReply.size} B): " + challengeOutReply.joinToString("") { "%02x".format(it) })

            DiagnosticFileLogger.log("DexcomG7: certificaatuitwisseling voltooid")
            return true
        }

        private suspend fun awaitExtraDataPacket(trigger: suspend () -> Unit): DexcomG7Packet? {
            val deferred = CompletableDeferred<DexcomG7Packet?>()
            pendingExtraDataPacketDeferred = deferred
            trigger()
            val result = withTimeoutOrNull(PAIRING_STEP_TIMEOUT_MS) { deferred.await() }
            pendingExtraDataPacketDeferred = null
            return result
        }

        private suspend fun awaitAuthIndication(trigger: suspend () -> Unit): ByteArray? {
            val deferred = CompletableDeferred<ByteArray?>()
            pendingAuthIndicationDeferred = deferred
            trigger()
            val result = withTimeoutOrNull(PAIRING_STEP_TIMEOUT_MS) { deferred.await() }
            pendingAuthIndicationDeferred = null
            return result
        }

        /**
         * 27/08/2026 (editor, RONDE 130) — de crypto zelf (DexcomG7Crypto.kt)
         * is deze ronde BYTE-VOOR-BYTE geverifieerd tegen de echte, vendored
         * xDrip+-broncode (MTR93600/OpenApsAIMI, dev_OnePlusG7-branch,
         * plugins/libkeks/.../jamorham/keks/{Config,Calc,Packet,JECPoint}.java
         * — rechtstreeks opgehaald en regel-voor-regel nagelopen, niet alleen
         * via een subagent-samenvatting) — inclusief de "alice"/"bob"
         * party-ID-hex-constanten (die op het eerste gezicht verdacht leken,
         * maar bleken byte-voor-byte te kloppen). Geen enkel verschil
         * gevonden. De race hierboven is een plausibele, maar niet zekere
         * verklaring. Om een VIERDE keer blind gokken te voorkomen: log de
         * ruwe hex van het ontvangen ronde-1-pakket + onze eigen "bob"
         * party-ID hier, zodat een volgende live-log daadwerkelijk narekenbaar
         * is (bv. handmatig de zero-knowledge-hash narekenen) i.p.v. opnieuw
         * te moeten raden.
         */
        private fun logRound1ValidationFailure(ctx: DexcomG7JpakeContext, round1: DexcomG7Packet) {
            fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
            DiagnosticFileLogger.log(
                "DexcomG7: ronde1-validatie MISLUKT — diagnose: " +
                        "bob=${hex(ctx.bob)} alice=${hex(ctx.alice)} pairingCodeLen=${ctx.passwordBytes.size} " +
                        "round1.hash=${round1.hash.toString(16)} " +
                        "round1.point1=${hex(round1.point1.getEncoded(false))} " +
                        "round1.point2=${hex(round1.point2.getEncoded(false))} " +
                        "ourKeyA.publicKey=${hex(ctx.keyA.publicKey.getEncoded(false))}"
            )
        }

        /**
         * 17/08/2026 (editor, RONDE 112) — zie DexcomG6Driver.kt's
         * `handleGlucoseResult()`-kdoc voor het volledige "niet elk getal is
         * een echte meting"-inzicht — hier hergebruikt via
         * [DexcomG6CalibrationState] (zie klasse-kdoc voor waarom dat
         * hergebruik correct is). BEWUST GEEN fallback-opwarmtijd-gate zoals
         * G6's Ronde 74 (nog geen bevestigd G7-signaal voor "sessie
         * bevestigd gestart" — sessies starten bij de G7 automatisch, zie
         * klasse-kdoc, dus dat concept is sowieso minder scherp gedefinieerd
         * dan bij G6's expliciete sessie-start-bericht) — puur de
         * transmitter se eigen statusbyte bepaalt hier bruikbaarheid.
         */
        private fun handleGlucoseResult(gatt: BluetoothGatt, rx: DexcomG7Protocol.GlucoseRx) {
            val nowMs = System.currentTimeMillis()
            lastSuccessfulConnectionAtMs = nowMs
            keyNoAnswerCount = 0
            pairingTimedOut = false
            sessionKeyConfirmed = true
            pendingKeyToPersist?.let { (keyB64, address) ->
                scope.launch { runCatching { settings.setDexcomG7SavedSessionKey(slot, keyB64, address) } }
                DiagnosticFileLogger.log("DexcomG7: sessiesleutel bevestigd door meting en definitief opgeslagen (RONDE 228)")
            }
            pendingKeyToPersist = null
            if (cadenceAnchorAtMs == null) cadenceAnchorAtMs = nowMs
            if (sensorStartedAtMs == 0L) sensorStartedAtMs = nowMs
            scope.launch { settings.setDexcomG7LastConnectedAtMs(slot, nowMs) }
            scope.launch { runCatching { settings.setDexcomG7Hint(slot, null) } }
            scope.launch { runCatching { settings.setDexcomG7ConfirmedAddress(slot, gatt.device.address) } }

            val calibrationState = DexcomG6CalibrationState.fromRaw(rx.calibrationStateRaw)
            // RONDE 238 — de sensor warmt op: rx.clock is hier "seconden sinds de sensor actief werd"
            // (zie GlucoseRx.estimatedSensorStartAtMs). Laat 1 slot vóór het einde van de opwarmtijd
            // ruimte, zodat we nooit te laat zijn. Alleen bij een plausibele klok (0 tot 30 minuten).
            warmupSkipSlots = if (calibrationState.warmingUp() && rx.clock in 0L until G7_WARMUP_SECONDS) {
                val remainingSlots = ((G7_WARMUP_SECONDS - rx.clock) / (SENSOR_PERIOD_MS / 1000L)).toInt()
                (remainingSlots - 1).coerceIn(0, G7_WARMUP_MAX_SKIP_SLOTS)
            } else {
                0
            }
            val glucoseUsable = (calibrationState.usableGlucose() || calibrationState.insufficientCalibration()) &&
                    !rx.glucoseIsDisplayOnly

            // 29/08/2026 (editor, RONDE 158, op verzoek om een sensor-error
            // ook bij de sensorstatus te tonen, en om de Bg-waarde uit het
            // Bg-slot van de sensor ook op het statusoverzicht te tonen —
            // maar een foutieve waarde niet door te zetten naar het
            // hoofdscherm en ook niet naar AAPS) — zie AppSettings.kt's kdoc bij
            // setDexcomG7SensorStatus/setDexcomG7LastRawGlucose: BEWUST een
            // aparte opslag, los van [_readings.emit] hieronder — dit
            // schrijft ELKE ontvangen meting weg (geaccepteerd of genegeerd),
            // puur voor het statusscherm, en raakt de daadwerkelijke
            // hoofdscherm-/AAPS-keten niet aan.
            scope.launch {
                // 25/09/2026 (editor, RONDE 183) — geeft nu ook het ruwe
                // kalibratiestatus-getal mee, zie AppSettings.kt's kdoc bij
                // setDexcomG7SensorStatus.
                settings.setDexcomG7SensorStatus(slot, calibrationState.toString(), calibrationState.value, nowMs)
                // 29/08/2026 (editor, RONDE 159) — trend/predictedGlucose/
                // transmitterStatus/sequence waren al beschikbaar in [rx],
                // nu ook meegegeven — zie AppSettings.kt's kdoc.
                settings.setDexcomG7LastRawGlucose(
                    slot, rx.glucoseMgdl.toDouble(), nowMs, glucoseUsable,
                    rx.trendMgdlPerMin, rx.predictedGlucoseMgdl,
                    DexcomG7Protocol.transmitterStatusText(rx.statusRaw), rx.sequence
                )
                // 25/09/2026 (editor, RONDE 186) — zie DexcomG7Protocol.
                // GlucoseRx.estimatedSensorStartAtMs's kdoc voor het "waarom":
                // apparaat-onafhankelijke looptijd-schatting, rechtstreeks uit
                // de sensor se eigen klok, bijgewerkt op ELKE meting.
                val clockEstimate = rx.estimatedSensorStartAtMs(nowMs)
                if (clockEstimate != null) {
                    settings.setDexcomG7ClockEstimatedStartedAtMs(slot, clockEstimate)
                    val storedStartedAtMs = settings.dexcomG7SessionStartedAtMs(slot).first()
                    // RONDE 228 — de sensor meldt zelf hoeveel seconden hij actief is
                    // (rx.clock). Die klok is het enige betrouwbare signaal en wint altijd
                    // van een lokaal bewaarde waarde, in BEIDE richtingen: een lokale
                    // waarde kan van een vorige sensor zijn of bij een koppeling verkeerd
                    // gezet zijn (gezien: 10d13h lokaal tegen 9d19h volgens de sensor).
                    // De grens van 30 min houdt kleine meetverschillen buiten beeld.
                    if (storedStartedAtMs == null || abs(storedStartedAtMs - clockEstimate) > RUNTIME_CLOCK_DISCREPANCY_MS) {
                        settings.setDexcomG7SessionStartedAtMs(slot, clockEstimate)
                        if (storedStartedAtMs != null) {
                            DiagnosticFileLogger.log("DexcomG7: looptijd gezet op de sensorklok (klok ${rx.clock}s), lokaal stond ${(clockEstimate - storedStartedAtMs) / 60_000} min anders (RONDE 228)")
                        }
                    }
                }
            }

            _connectionState.value = ConnectionState.Connected(gatt.device.address, gatt.device.name)
            if (glucoseUsable) {
                val reading = GlucoseReading(
                    glucoseMgdl = rx.glucoseMgdl.toDouble(),
                    trendMgdlPerMin = (rx.trendMgdlPerMin ?: 0.0).toFloat(),
                    timestampMs = nowMs,
                    sensorStartedAtMs = sensorStartedAtMs,
                    sensorType = SensorType.DEXCOM_G7
                )
                DiagnosticFileLogger.log(
                    "DexcomG7: glucose=${rx.glucoseMgdl} seq=${rx.sequence} display_only=${rx.glucoseIsDisplayOnly} state=$calibrationState"
                )
                scope.launch { _readings.emit(reading) }
            } else {
                DiagnosticFileLogger.log(
                    "DexcomG7: glucose value ${rx.glucoseMgdl} IGNORED (not a real measurement) — state=$calibrationState display_only=${rx.glucoseIsDisplayOnly}"
                )
            }

            // Mirror van DexcomG6Driver.kt/xDrip+'s eigen patroon: verbinding
            // actief sluiten na een geslaagde uitwisseling, voorspellend
            // terugkomen — zie klasse-kdoc.
            runCatching { gatt.disconnect() }
        }

        /** 17/08/2026 (editor, RONDE 112) — stuurt [data] in stukjes van
         *  hoogstens [CHUNK_SIZE] bytes met [CHUNK_DELAY_MS] pauze ertussen —
         *  mirror van xDrip+'s Ob1G5StateMachine.doNext()'s ExtraData-
         *  schrijflus (zie DexcomG7Protocol.kt's kdoc-citaat). */
        private suspend fun writeChunked(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, data: ByteArray) {
            var offset = 0
            while (offset < data.size) {
                val end = minOf(offset + CHUNK_SIZE, data.size)
                // RONDE 128: WRITE_TYPE_NO_RESPONSE, zie kdoc bij
                // POST_CHUNK_SETTLE_MS hierboven — mirror van xDrip+'s
                // ExtraData-writes tijdens de J-PAKE-rondes.
                writeCharacteristic(
                    gatt, characteristic, data.copyOfRange(offset, end),
                    writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                )
                offset = end
                if (offset < data.size) delay(CHUNK_DELAY_MS)
            }
            // RONDE 128: zelfde 500ms-marge als xDrip+'s doNext() na de
            // volledige chunk-reeks, vóórdat de aanroeper de bijbehorende
            // ronde-commando-byte naar Authentication schrijft.
            delay(POST_CHUNK_SETTLE_MS)
        }

        private val pendingAfterNotifyEnabled = mutableMapOf<java.util.UUID, () -> Unit>()

        private fun enableNotify(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            useIndication: Boolean,
            onDone: () -> Unit
        ) {
            if (!gatt.setCharacteristicNotification(characteristic, true)) {
                DiagnosticFileLogger.log("DexcomG7: setCharacteristicNotification failed for ${characteristic.uuid}")
            }
            val descriptor = characteristic.getDescriptor(DexcomG7Protocol.CLIENT_CHARACTERISTIC_CONFIG)
            if (descriptor == null) {
                onDone()
                return
            }
            pendingAfterNotifyEnabled[characteristic.uuid] = onDone
            val enableValue = if (useIndication) {
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            } else {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(descriptor, enableValue)
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = enableValue
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(descriptor)
            }
        }

        // RONDE 128: writeType nu een parameter (default WRITE_TYPE_DEFAULT,
        // ongewijzigd voor alle bestaande Authentication-aanroepen) i.p.v.
        // hardcoded — zie kdoc bij POST_CHUNK_SETTLE_MS hierboven:
        // writeChunked() geeft hier voortaan expliciet WRITE_TYPE_NO_RESPONSE
        // mee voor ExtraData, mirror van xDrip+'s echte gedrag.
        private fun writeCharacteristic(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            writeType: Int = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(characteristic, value, writeType)
            } else {
                @Suppress("DEPRECATION")
                characteristic.value = value
                @Suppress("DEPRECATION")
                characteristic.writeType = writeType
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(characteristic)
            }
        }
    }

    private fun bondStateName(state: Int): String = when (state) {
        BluetoothDevice.BOND_NONE -> "Unpaired"
        BluetoothDevice.BOND_BONDING -> "Pairing"
        BluetoothDevice.BOND_BONDED -> "Paired"
        else -> "Unknown($state)"
    }

    /**
     * 29/08/2026 (editor, RONDE 157, KRITIEKE FIX — na de constatering dat de
     * eerdere aanname dat de firmware-uitvraagcache bij iedere nieuwe sensor
     * zou resetten, niet klopte) — klopte tot deze ronde alleen voor een
     * HANDMATIGE nieuwe koppeling via DexcomG7SetupScreen.kt (die
     * `AppSettings.clearDexcomG7BatteryAndFirmwareInfo()` aanroept, zie die
     * kdoc, Ronde 152). Een automatische herkoppeling ná een spontaan
     * verloren Android-bond (bv. na een nacht Bluetooth uit, zie het
     * gemeld/onderzochte "Bond state Unpaired"-geval) loopt NIET via dat
     * scherm — dus bleef een oude "al geprobeerd, wacht 30 dagen"-stempel
     * van een eerdere sessie gewoon staan, ook al begon de sensor
     * feitelijk een compleet verse sessie. [scope]/[settings] nu ook hier
     * doorgegeven zodat deze functie zelf, bij een ECHTE verse
     * bond-onderhandeling (herkenbaar aan `previousBondState ==
     * BOND_NONE` — exact dezelfde "was Unpaired"-overgang die al gelogd
     * werd), diezelfde cache-reset ook proactief kan uitvoeren — vóór
     * [pendingAfterBond] de batterij-/firmware-uitvraag aftrapt.
     */
    private fun registerBondReceiver(
        context: Context, deviceAddress: String, scope: CoroutineScope, settings: AppSettings
    ) {
        unregisterBondReceiver()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                if (device.address != deviceAddress) return

                // 27/08/2026 (editor, RONDE 136) — na een live-test die,
                // dankzij Ronde 134/135's fixes, voor het eerst de VOLLEDIGE
                // J-PAKE-handshake zag slagen (auth-aanvraag EN uitdaging-
                // antwoord beide correct), meldde de gebruiker daarna zelf
                // kort een Android-systeempopup "onjuiste koppelcode" te
                // hebben gezien. Eerste poging: hier `ACTION_PAIRING_REQUEST`
                // afvangen, zelf `device.setPin(...)` aanbieden, en Android's
                // eigen dialoog onderdrukken met `abortBroadcast()`.
                //
                // 27/08/2026 (editor, RONDE 137, direct daarna, op basis van
                // een verduidelijking van de gebruiker) — DIE `abortBroadcast
                // ()` was fout. xDrip+ onderdrukt Android's eigen koppel-
                // dialoog helemaal NIET: het is precies dát systeem-dialoog
                // (met het vinkje "maak deze koppeling permanent" en de optie
                // om Bluetooth-toegang tot contacten/telefoon te geven) dat
                // xDrip+'s gebruikers te zien krijgen en zelf bevestigen —
                // geen stille, app-aangestuurde PIN-invulling. Door
                // `abortBroadcast()` aan te roepen onderdrukten we dus precies
                // het dialoog dat de gebruiker nodig had om de koppeling te
                // voltooien — vandaar dat "de koppeling waarin het vinkje
                // wordt gezet dat de koppeling permanent is" nooit meer
                // voorbijkwam na Ronde 136. `abortBroadcast()` is nu
                // verwijderd: Android's eigen systeemdialoog krijgt weer de
                // kans om te verschijnen (en de gebruiker moet 'm zelf
                // bevestigen, zoals bij xDrip+). `setPin()` blijft staan als
                // onschadelijke, best-effort aanvulling (relevant als de
                // aangeboden variant daadwerkelijk PIN-invoer is i.p.v. een
                // simpele bevestiging) — dat vult höchstens een PIN-veld,
                // het beslist niet zelf en toont geen eigen UI.
                if (intent.action == BluetoothDevice.ACTION_PAIRING_REQUEST) {
                    val variant = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, -1)
                    DiagnosticFileLogger.log("DexcomG7: Pairing request ontvangen (variant=$variant) — Android's eigen dialoog NIET onderdrukt, bevestig 'm zelf op het toestel")
                    // RONDE 228 — de sensor wacht ~25 s; zet een melding met geluid/trillen.
                    G7PairingPrompt.show(ctx.applicationContext, runCatching { device.name }.getOrNull())
                    if (pairingCode.length == 4) {
                        val pinAccepted = runCatching {
                            device.setPin(pairingCode.toByteArray(Charsets.US_ASCII))
                        }.getOrElse {
                            DiagnosticFileLogger.log("DexcomG7: setPin() faalde: ${it.message}")
                            false
                        }
                        DiagnosticFileLogger.log("DexcomG7: setPin() resultaat=$pinAccepted")
                    } else {
                        DiagnosticFileLogger.log("DexcomG7: geen (geldige) koppelcode beschikbaar voor setPin()")
                    }
                    return
                }

                val bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
                val previousBondState = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.BOND_NONE)
                // 27/08/2026 (editor, RONDE 131) — nu ELKE bond-state-overgang
                // gelogd (niet alleen BOND_BONDED), mirror van xDrip+'s eigen
                // informatieve "Bond state N Naam bs: ... was ..."-logregels —
                // bleek in hun log cruciaal om te zien HOEVEEL pogingen (en
                // tussentijdse terugvallen naar Unpaired) er nodig waren
                // voordat het bonden daadwerkelijk lukte.
                DiagnosticFileLogger.log(
                    "DexcomG7: Bond state ${bondStateName(bondState)} (was ${bondStateName(previousBondState)})"
                )
                if (bondState != BluetoothDevice.BOND_BONDING) {
                    // RONDE 228 — koppeling klaar of mislukt: melding weghalen.
                    G7PairingPrompt.cancel(ctx.applicationContext)
                    if (previousBondState == BluetoothDevice.BOND_BONDING && bondState == BluetoothDevice.BOND_NONE) {
                        // Koppelverzoek niet op tijd bevestigd (sensor brak af). Géén bewijs van een
                        // verouderde bond: dit telt dus niet mee voor removeBond().
                        pairingTimedOut = true
                    }
                }
                if (bondState == BluetoothDevice.BOND_BONDED) {
                    // RONDE 224 — een echte nieuwe koppeling gaat via BONDING naar BONDED
                    // (log 16/10: "Paired (was Pairing)"). Alleen BOND_NONE controleren miste
                    // dit, waardoor de looptijd van een vorige sensor bleef staan (21d).
                    if (previousBondState == BluetoothDevice.BOND_NONE || previousBondState == BluetoothDevice.BOND_BONDING) {
                        // Zie deze functie se kdoc — een ECHTE verse
                        // bond-onderhandeling, dus dezelfde proactieve
                        // cache-reset als een handmatige nieuwe koppeling.
                        //
                        // 25/09/2026 (editor, RONDE 183) — zelfde moment nu
                        // ook gebruikt om de looptijd-teller te herstarten
                        // (AppSettings.setDexcomG7SessionStartedAtMs) — zie
                        // die kdoc: dit is precies het punt dat al bewezen
                        // betrouwbaar "nieuwe fysieke sensor" van "gewone
                        // herverbinding" onderscheidt, zowel handmatig als na
                        // een automatisch bond-herstel.
                        // 25/09/2026 (editor, RONDE 184) — een sessiesleutel
                        // afgeleid VOOR deze verse bond-onderhandeling is per
                        // definitie verouderd (de sensor onderhandelt alleen
                        // opnieuw als de vorige bond écht weg was, bv. na
                        // handmatig "vergeten" — precies zoals bij het
                        // herstellen van de RONDE 184-regressie) — wissen,
                        // zowel in het geheugen als persistent, anders zou
                        // een volgende reconnect met deze verouderde sleutel
                        // proberen te hergebruiken.
                        //
                        // 27/09/2026 (editor, RONDE 194, bugfix na
                        // logboekanalyse — geclusterde herhaalde volledige
                        // handshakes) — deze redenering klopt NIET wanneer
                        // DEZE overgang het gevolg is van ons eigen
                        // `createBond()`-aanroep in [runPairingHandshake]:
                        // die functie bewaart de zojuist afgeleide sleutel
                        // AL vóór die aanroep, juist om een afhaak-tijdens-
                        // bonden te overleven. Zonder deze guard wiste dit
                        // blok die sleutel meteen weer, waardoor de volgende
                        // cyclus opnieuw een volledige (createBond()-
                        // gevoelige) handshake moest doen — zie
                        // [ownBondNegotiationStartedAtMs]'s kdoc voor de
                        // volledige toedracht.
                        val ownNegotiation = ownBondNegotiationStartedAtMs?.let {
                            System.currentTimeMillis() - it < OWN_BOND_NEGOTIATION_GUARD_MS
                        } ?: false
                        if (!ownNegotiation) {
                            savedSessionKey = null
                            savedSessionKeyDeviceAddress = null
                        }
                        ownBondNegotiationStartedAtMs = null
                        DiagnosticFileLogger.log(
                            if (ownNegotiation)
                                "DexcomG7: verse bond-onderhandeling gedetecteerd (van onze eigen createBond()-aanroep) — batterij-/firmware-uitvraagcache resetten (RONDE 157), looptijd-teller herstart (RONDE 183), sessiesleutel-cache BEHOUDEN (RONDE 194)"
                            else
                                "DexcomG7: verse bond-onderhandeling gedetecteerd (extern) — batterij-/firmware-uitvraagcache resetten (RONDE 157), looptijd-teller herstart (RONDE 183), sessiesleutel-cache resetten (RONDE 184)"
                        )
                        scope.launch {
                            // 25/09/2026 (editor, RONDE 185) — het OUDE
                            // serienummer/looptijd-startmoment (van VÓÓR de
                            // reset hieronder) vastleggen, zodat
                            // queryFirmwareIfStale() de reset kan terugdraaien
                            // als blijkt dat dit toch dezelfde fysieke sensor
                            // is — zie het klasse-veld se kdoc hierboven.
                            // MOET vóór de reset gebeuren, anders lezen we de
                            // net-geschreven nieuwe waarde in plaats van de
                            // oude.
                            pendingRunningTimeCorrectionOldSerial = settings.getDexcomG7SerialOnce(slot)
                            pendingRunningTimeCorrectionOldStartedAtMs = settings.dexcomG7SessionStartedAtMs(slot).first()
                            settings.clearDexcomG7BatteryAndFirmwareInfo(slot)
                            settings.setDexcomG7SessionStartedAtMs(slot, System.currentTimeMillis())
                            if (!ownNegotiation) {
                                settings.setDexcomG7SavedSessionKey(slot, null, null)
                            }
                        }
                    }
                    DiagnosticFileLogger.log("DexcomG7: bonded, resuming after-bond action")
                    pendingAfterBond?.invoke()
                    pendingAfterBond = null
                }
            }
        }
        bondReceiver = receiver
        val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED).apply {
            addAction(BluetoothDevice.ACTION_PAIRING_REQUEST)
            // Hoge prioriteit: onze best-effort setPin()-poging draait zo
            // vóór Android's eigen systeem-koppeldialoog. Sinds Ronde 137
            // wordt de broadcast NIET meer afgebroken — Android's eigen
            // dialoog (met het "permanent"-vinkje) moet gewoon verschijnen.
            priority = IntentFilter.SYSTEM_HIGH_PRIORITY
        }
        context.registerReceiver(receiver, filter)
    }

    private fun unregisterBondReceiver() {
        val receiver = bondReceiver ?: return
        runCatching { appContext?.unregisterReceiver(receiver) }
        bondReceiver = null
    }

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