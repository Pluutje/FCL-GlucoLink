package com.fclglucolink.app.sensor.ble

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat
import com.fclglucolink.app.MainActivity
import com.fclglucolink.app.alarm.AlarmMonitor
import com.fclglucolink.app.update.UpdateChecker
import com.fclglucolink.app.alarm.AlarmSoundPlayer
import com.fclglucolink.app.alarm.AlarmType
import com.fclglucolink.app.broadcast.WatchdripBridge
import com.fclglucolink.app.broadcast.XDripBroadcaster
import com.fclglucolink.app.calibration.CalibrationStore
import com.fclglucolink.app.calibration.computeCalibration
import com.fclglucolink.app.data.AppSettings
import com.fclglucolink.app.logging.DiagnosticFileLogger
import com.fclglucolink.app.data.GlucoseReadingStore
import com.fclglucolink.app.data.SensorSwitchEventStore
import com.fclglucolink.app.sensor.ConnectionState
import com.fclglucolink.app.sensor.GlucoseReading
import com.fclglucolink.app.sensor.SensorDriver
import com.fclglucolink.app.sensor.SensorRegistry
import com.fclglucolink.app.sensor.SensorSlot
import com.fclglucolink.app.sensor.SensorType
import com.fclglucolink.app.sensor.simulator.PersistedSimulatorMode
import com.fclglucolink.app.sensor.simulator.SimulatorControlBridge
import com.fclglucolink.app.sensor.dexcomg6.DexcomG6TransmitterType
import com.fclglucolink.app.sensor.simulator.readMmolValuesFromUri
import com.fclglucolink.app.smoothing.KalmanSmoother
import com.fclglucolink.app.smoothing.Libre3Filter
import com.fclglucolink.app.ui.GlucoseUnit
import com.fclglucolink.app.ui.formatForDisplay
import com.fclglucolink.app.ui.mgdlToMmol
import com.fclglucolink.app.ui.formatForDisplayWithUnit
import com.fclglucolink.app.ui.mmolToMgdl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.fclglucolink.app.sensor.libre3.Libre3LibreViewUploader
import com.fclglucolink.app.sensor.libre3.Libre3SlotRestartBridge
import com.fclglucolink.app.sensor.libre3.Libre3StateStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.exp

/**
 * ============================================================================
 * FCLGlucoLink — BLE-koppelservice
 * ============================================================================
 *
 * 30/07/2026 (editor) — draait de actief gekozen SensorDriver los van de UI-
 * levenscyclus (foreground service, blijft dus ook door als het scherm dicht
 * is). Bewust GEEN sensor-specifieke code hier — deze service kent alleen
 * het SensorDriver-contract, precies zodat CareSens Air/G7/Accu-Chek elkaar
 * hier nooit in de weg zitten.
 *
 * Elke ontvangen meting gaat naar TWEE plekken, allebei hier en nergens
 * anders getriggerd (single source of truth, geen dubbele broadcasts vanuit
 * losse UI-code):
 *  1. GlucoseReadingStore — lokale opslag voor het status-/grafiekscherm.
 *  2. XDripBroadcaster — de daadwerkelijke koppeling naar AAPS.
 *
 * 10/08/2026 (editor, RONDE 79 — 2-sensoren-architectuur) — TOT vandaag hield deze klasse
 * precies ÉÉN actieve driver/connectie bij (activeDriver/connectionJob/
 * activeSensorType/activeDeviceAddress/smoother/lastConnectionState/
 * latestReadingNotificationText waren allemaal losse velden van de service
 * zelf). Vanaf vandaag: twee volledig onafhankelijke [SlotRuntime]-instanties
 * (SensorSlot.A/B, zie SensorDriver.kt's kdoc bij die enum) — elk met zijn
 * eigen driver/job/smoother/status, zodat bv. Dexcom G6 in Slot A en CareSens
 * Air in Slot B (of straks 2x dezelfde G6-transmitter tijdens een sensor-
 * wissel-overlap) daadwerkelijk GELIJKTIJDIG kunnen draaien zonder elkaar in
 * de weg te zitten. Welke van de twee (indien enige) naar AAPS zendt is een
 * aparte, wisselbare keuze (AppSettings.aapsActiveSlot, nullable — beide
 * slots moeten ook tegelijk uit kunnen staan) die HIER wordt gecontroleerd vlak vóór de
 * broadcast, niet gekoppeld aan de slot-identiteit zelf. Zie AppSettings.kt's
 * kdoc bij de dual-slot-herschrijving voor de volledige achtergrond.
 *
 * Alle onderstaande kdoc's uit rondes 30 t/m 66 (mutex, stillWorking-check,
 * firstReadingThisSession, wakelock) blijven **ongewijzigd van toepassing**
 * — ze golden voorheen per service-instantie (er was toch maar één slot),
 * en gelden nu identiek PER SLOT (elke SlotRuntime doorloopt exact dezelfde
 * logica, onafhankelijk van de andere).
 *
 * 30/07/2026 (editor, na feedback dat de app 15 dagen onbeheerd door moet
 * kunnen draaien) — gevonden bug: als Android dit proces een keer stopt
 * (geheugendruk, of op sommige toestellen agressief batterijbeheer ondanks
 * de foreground-service-status — zie README) en START_STICKY 'm daarna
 * herstart, komt hier een VERSE SimulatorDriver terecht die keurig weer
 * naar commando's luistert, maar er komt er geen meer: het vorige
 * genereer-willekeurige/afgesproken-waarden-commando was een eenmalig
 * signaal vanuit het setup-scherm, niet iets dat vanzelf herhaalt. Resultaat
 * was precies het gerapporteerde symptoom: de app "leeft" nog (tijd-tekst
 * loopt door), maar er komt geen nieuwe data meer bij AAPS binnen.
 * resumeSimulatorIfNeeded() (onderaan) leest na elke connect() de laatst
 * actieve modus terug uit AppSettings en stuurt die zo nodig automatisch
 * opnieuw — zie ook PersistedSimulatorMode's kdoc.
 *
 * 10/08/2026 (editor, RONDE 79 — bekende beperking, NIET vandaag opgelost,
 * zie taak #312) — SimulatorControlBridge.commands/replayState zijn nog
 * altijd EEN globale, niet-slot-bewuste bridge (zie dat bestand's kdoc): als
 * beide slots tegelijk de simulator draaien, ontvangen ALLEBEI de
 * SimulatorDriver-instanties elk verstuurd commando. Onschadelijk zolang er
 * maar één slot tegelijk de simulator gebruikt (het huidige, enige geteste
 * scenario); wordt pas een echt probleem zodra de combi-UI-tests uit taak
 * #312 daadwerkelijk BEIDE slots met de simulator willen aansturen — dan
 * moet deze bridge ook per-slot gemaakt worden, net als ConnectionStatusBridge
 * vandaag al is geworden.
 *
 * 30/07/2026 (editor, kritieke bugfix na feedback over 3x dezelfde
 * Bg-waarde per update) — `onStartCommand()` wordt door Android bij ELKE aanroep van
 * `startService()`/`startForegroundService()` opnieuw uitgevoerd, ook als de
 * service al draait (MainActivity's herstart-check en het simulator-setup-
 * scherm roepen dat allebei aan). De vorige versie maakte dan gewoon een
 * NIEUWE SensorDriver aan zonder de oude eerst af te breken — beide (of
 * drie, bij een derde aanroep) dreven dan tegelijk door, luisterden
 * allemaal op dezelfde SimulatorControlBridge.commands, en schreven dus
 * allemaal onafhankelijk van elkaar naar opslag + AAPS-broadcast zodra er
 * één commando binnenkwam (zeker sinds resumeSimulatorIfNeeded() dat
 * commando nu ook nog actief herhaalt bij elke connect-poging). Vandaar de
 * 2-3 verschillende waarden op exact hetzelfde tijdstip. Fix: connectionJob
 * bijhouden en bij elke onStartCommand eerst de vorige driver+collectors
 * volledig afbreken vóór een nieuwe wordt opgezet — op elk moment is er dus
 * hoogstens één actieve driver (nu: hoogstens één actieve driver PER SLOT).
 *
 * 30/07/2026 (editor, na feedback dat het leek of er een nieuwe sensor
 * start bij het wisselen tussen AAPS en FCLGlucoLink) — bovenstaande fix loste de
 * TRIPLE-emissie op, maar de onderliggende oorzaak (onStartCommand() draait
 * ELKE keer de volledige teardown+heropbouw) bleef bestaan: Android mag een
 * backgrounded Activity op elk moment weggooien en later opnieuw aanmaken
 * (het proces + deze foreground service blijven gewoon draaien) — als de
 * gebruiker dan terugschakelt naar FCLGlucoLink, draait MainActivity's
 * LaunchedEffect(Unit) opnieuw, roept startBleConnectionService() aan, en
 * dat brak zonder enige echte noodzaak de actieve driver af en bouwde 'm
 * opnieuw op. Zichtbaar gevolg: een gloednieuwe SimulatorDriver-instantie
 * (met een verse `System.currentTimeMillis()`-starttijd), dus "Started"
 * sprong telkens naar "nu". Nu: activeSensorType/activeDeviceAddress
 * bijgehouden (per slot), en als die al overeenkomen met wat er aangevraagd
 * wordt EN de connectie nog actief is, gebeurt er simpelweg niets — geen
 * overbodige disconnect/reconnect (voor een echte sensor straks ook geen
 * onnodige BLE-herverbinding). De starttijd zelf staat sowieso niet meer in
 * het driver-object maar in AppSettings — zie getOrInitSensorStartedAtMs().
 *
 * 30/07/2026 (editor, na feedback dat de update onregelmatig kwam i.p.v.
 * iedere 5 minuten met het scherm dicht) — de simulator-replay/random-walk-lussen in
 * SimulatorDriver.kt draaien op `delay(intervalMs)` binnen een gewone
 * coroutine. Zo'n `delay()` is een monotone timer, geen alarm: als de CPU
 * van het toestel in slaap valt (scherm lang uit, Doze/App Standby, of een
 * fabrikant-specifiek "diepe slaap"-batterijbeheer bovenop kaal Android —
 * zie de eerdere README-notitie over Samsung/Xiaomi/Huawei), wordt de
 * onderliggende thread simpelweg niet gewekt op het geplande moment; de
 * `delay()` vuurt dan pas (veel) LATER af, zodra er toevallig weer iets de
 * CPU wekt. Precies het gerapporteerde patroon: eerst een tijdlang keurig
 * om de 5 minuten, dan een gat van 1-2+ uur, dan weer een korte reeks op
 * tijd. Een foreground-service-notificatie alleen is hier niet genoeg
 * tegen — dat voorkomt dat Android het PROCES stopt, niet dat de CPU in
 * slaap valt tussen scheduled werk door.
 *
 * Fix (destijds): een PARTIAL_WAKE_LOCK vastgehouden zolang deze service
 * draait (aangevraagd in onCreate, losgelaten in onDestroy) — dat hield de
 * CPU expliciet wakker, ook met het scherm uit, zodat `delay()`-timers wél
 * op hun geplande moment afgingen.
 *
 * 11/08/2026 (editor, RONDE 89 — na live-melding van beduidend sneller leeg
 * lopende batterij / hoog batterijverbruik) — die
 * permanente wakelock (`acquire(20 dagen)`, nooit tussentijds losgelaten)
 * is vervangen door [ActiveWorkWakeLock] (zie dat bestand's kdoc voor de
 * volledige analyse): sinds Ronde 36 (04/08/2026) loopt de daadwerkelijke
 * herverbind-timing niet meer via kale `delay()`-wachttijden maar via
 * `PredictiveReconnectAlarm` (`AlarmManager.setExactAndAllowWhileIdle()`),
 * die de CPU zelf op tijd wekt, Doze of niet — de permanente wakelock loste
 * dus een probleem op dat voor het reguliere sensorpad allang anders is
 * opgelost, en hield de CPU intussen 24/7 wakker terwijl een volle dag
 * diagnostic-log laat zien dat maar ~10-15% van elke cyclus daadwerkelijk
 * actief BLE-werk is. Nieuw: geen wakelock tijdens de wachtperiodes, alleen
 * kort (zelf-verlopend, ruim boven het gedocumenteerde worst-case scanpad)
 * vastgehouden vlak vóór en tijdens het daadwerkelijke scanwerk, aangeroepen
 * vanuit beide drivers' `scheduleScanAttempt()`.
 */
class BleConnectionService : Service() {

    private var serviceJob: Job = SupervisorJob()
    private lateinit var scope: CoroutineScope

    private lateinit var settings: AppSettings
    private lateinit var readingStore: GlucoseReadingStore
    private lateinit var calibrationStore: CalibrationStore
    // 09/08/2026 (editor, RONDE 64) — zie SensorSwitchEventEntity.kt's kdoc.
    private lateinit var switchEventStore: SensorSwitchEventStore
    // 11/08/2026 (editor, RONDE 89) — verplaatst naar [ActiveWorkWakeLock];
    // zie de klasse-kdoc hierboven en dat bestand's kdoc.

    /**
     * 10/08/2026 (editor, RONDE 79 — 2-sensoren-architectuur) — per-slot
     * tegenhanger van wat vóór vandaag de losse activeDriver/connectionJob/
     * activeSensorType/activeDeviceAddress/lastConnectionState/
     * latestReadingNotificationText-velden van deze klasse waren, plus een
     * eigen [KalmanSmoother]-instantie per slot (06/08/2026, RONDE 49) —
     * elke slot is een fysiek andere sensor met zijn eigen meetruis/
     * toestand, dus mag het filter van de ene slot nooit meelopen met de
     * metingen van de andere. [configuredSensorType] is bewust een los veld
     * van [activeSensorType]: dat laatste is alleen gezet zodra er
     * daadwerkelijk een driver/connectionJob voor draait (zie
     * ensureSlotConnected()'s stillWorking-vergelijking hieronder, exact
     * dezelfde rol als vóór vandaag), terwijl [configuredSensorType] gewoon
     * "welk sensortype staat er voor deze slot gekozen in AppSettings"
     * weergeeft, ook als er nog geen device-adres gekoppeld is — puur voor
     * een informatievere notificatietekst (refreshNotification()).
     */
    private class SlotRuntime {
        var driver: SensorDriver? = null
        var connectionJob: Job? = null
        var activeSensorType: SensorType? = null
        var activeDeviceAddress: String? = null
        var configuredSensorType: SensorType? = null
        var lastConnectionState: ConnectionState = ConnectionState.Disconnected
        var latestReadingNotificationText: String? = null
        // RONDE 228 — alleen de BG-waarde (zonder eenheid/pijl) voor de statusbalk-chip,
        // plus het moment van de meting om de nieuwste van beide slots te kiezen.
        var latestChipText: String? = null
        // RONDE 232 — titelregel zoals AAPS: "6,3 ↘ -0,3" (BG, pijl, laatste verschil).
        var latestTitleText: String? = null
        // RONDE 233 — BG als getal in de weergave-eenheid (voor MetricStyle, Android 17+).
        var latestBgValue: Double? = null
        // RONDE 236 — BG + pijl (regel 1) en delta (regel 2, leeftijd wordt bij het bouwen toegevoegd).
        var latestBgArrowText: String? = null
        var latestDeltaText: String? = null
        var latestBgIsMgdl: Boolean = false
        var latestReadingAtMs: Long = 0L
        // RONDE 229 — BG-cirkel als groot pictogram van de melding, zie LockScreenBgIcon.
        var latestCircleBitmap: Bitmap? = null
        // RONDE 230 — eenkleurig klein pictogram (ring + BG + pijl) voor statusbalk/gedimd lockscreen.
        var latestSmallIconBitmap: Bitmap? = null
        val smoother = KalmanSmoother()
        // RONDE 260 (TEST) — filter for the 1-minute Libre 3 readings, see Libre3Filter.
        val libre3Filter = Libre3Filter()
        // RONDE 291 (op verzoek, na vergelijking met JugglucoNG's ExchangeUpdateGate: "neem dat
        // maar over") — vervangt de oude klok-getriggerde AlarmManager-lus
        // (aapsForwardLoopForLibre3, tot deze ronde) door een reactieve bucket-poort: elke
        // binnenkomende Libre3-meting wordt in een epoch-uitgelijnd 5-minuten-blok ingedeeld
        // (`timestampMs / AAPS_FORWARD_GRID_MS`), en de EERSTE meting die in een nieuw blok valt
        // is de 5-minuten-momentopname — zie libre3HandleFiveMinuteSnapshot()'s kdoc voor de
        // volledige vergelijking. `libre3LastSampleBucket` vervangt zo de oude
        // `libre3LastSampleLifeCount` (metingnummer-gebaseerde "min-gap"-gate, nu overbodig: een
        // blok-vergelijking kan nooit twee keer dezelfde 5 minuten kiezen). `libre3LastSampleReading`
        // blijft ongewijzigd: de trend-referentie voor XDripBroadcaster. Alleen gebruikt/gezet als
        // deze slot Libre3 draait; voor elke andere sensor blijven deze twee velden gewoon null
        // (die zenden nog steeds rechtstreeks vanuit de reading-collector hieronder, ongewijzigd).
        var libre3LastSampleBucket: Long? = null
        var libre3LastSampleReading: GlucoseReading? = null
        // Detectie van concurrerende apps (CompetingAppDetector).
        var sessionStartedAtMs: Long = 0L
        var lastCompetingCheckMs: Long = 0L
        var competingHits: Int = 0
        var lastCompetingNotifyMs: Long = 0L
    }

    private val slotRuntimes: Map<SensorSlot, SlotRuntime> =
        SensorSlot.entries.associateWith { SlotRuntime() }

    /**
     * 09/08/2026 (editor, RONDE 59 — live-test toonde TWEE gelijktijdige
     * BluetoothGatt-verbindingen naar hetzelfde toestel, elk met een eigen
     * clientIf, beide tot en met een geslaagde auth-write, waarna de
     * transmitter blijkbaar in de war raakte en BEIDE meteen weer verbrak)
     * — root cause: `onStartCommand()` hieronder leest de settings
     * (suspend, DataStore-I/O) VOORDAT de `stillWorking`-check en de
     * daaropvolgende `driver`-vervanging plaatsvinden. Als Android (of
     * ConnectionWatchdog, of een dubbele `startBleConnectionService()`-
     * aanroep vanuit MainActivity's levenscyclus) `onStartCommand()` twee
     * keer kort na elkaar aanroept, launcht elke aanroep zijn EIGEN
     * coroutine op dezelfde `scope` — die lopen gelijktijdig, niet na
     * elkaar.
     *
     * Fix: deze Mutex serialiseert de volledige lees-check-vervang-reeks
     * voor BEIDE slots samen (één mutex, niet één per slot — de twee slots
     * hierdoor na elkaar i.p.v. gelijktijdig verwerken kost niets noemens-
     * waardigs, elke stap is een snelle DataStore-lezing, en voorkomt een
     * hele nieuwe klasse race-conditions tussen de twee slots onderling).
     */
    private val startCommandMutex = Mutex()

    override fun onCreate() {
        super.onCreate()
        serviceJob = SupervisorJob()
        scope = CoroutineScope(serviceJob)
        settings = AppSettings(this)
        readingStore = GlucoseReadingStore(this)
        calibrationStore = CalibrationStore(this)
        switchEventStore = SensorSwitchEventStore(this)
        createNotificationChannel()
        ServiceHeartbeat.start(this)
        registerBluetoothStateReceiver()

        // RONDE 224 — de grote waarde in de melding hoort bij de AAPS-zendende slot.
        scope.launch {
            settings.aapsActiveSlot.collect { slot ->
                notificationAapsSlot = slot
                if (slotRuntimes.values.any { it.latestBgArrowText != null }) refreshNotification()
            }
        }

        // RONDE 243 — WatchDrip+ feed (Mi Band / Amazfit): follows the switch in Settings, so
        // no restart of the service is needed. See broadcast/WatchdripBridge.kt.
        scope.launch {
            settings.watchdripEnabled.collect { enabled ->
                if (enabled) {
                    WatchdripBridge.start(this@BleConnectionService, scope) { hours ->
                        buildWatchSnapshot(settings.getAapsActiveSlotOnce(), hours)
                    }
                } else {
                    WatchdripBridge.stop(this@BleConnectionService)
                }
            }
        }

        // RONDE 272 (Task A fase 1b, op verzoek: "als je een nieuwe sensor via NFC activeert op
        // hetzelfde slot als de vorige, moet hij die vorige niet meer willen gebruiken — dan moet
        // hij ook gelijk automatisch het slot resetten") — zie Libre3SlotRestartBridge.kt's kdoc
        // voor waarom de normale sensorType/adres-vergelijking in ensureSlotConnected() dit zelf
        // niet kan zien. Hergebruikt die functie gewoon, na het resetten van de bijhoud-velden
        // zodat de "nog actief?"-check daarin vanzelf "nee" zegt.
        scope.launch {
            Libre3SlotRestartBridge.restartRequests.collect { slot ->
                // RONDE 274 — bulletproof-logging (zie kdoc bij Libre3SlotRestartBridge.kt en de
                // live-melding "zegt nog steeds no connection"): dit bevestigt of de herstart
                // daadwerkelijk BINNENKOMT en AFLOOPT, zodat het volgende log-bestand onderscheid
                // kan maken tussen "de herstart wordt nooit uitgevoerd" en "de herstart draait
                // wel, maar de nieuwe connect() zelf lukt niet/faalt stil".
                DiagnosticFileLogger.log("BleConnectionService: Libre3-herstart ontvangen voor slot=${slot.suffix}")
                startCommandMutex.withLock {
                    val runtime = slotRuntimes.getValue(slot)
                    runtime.connectionJob?.cancel()
                    runtime.driver?.disconnect()
                    runtime.driver = null
                    runtime.activeSensorType = null
                    runtime.activeDeviceAddress = null
                    // RONDE 274 (CRITIEKE BUGFIX, live-melding: nieuwe sensor levert 1-minuut-
                    // waarden, maar de 5-minuten-poort bleef voor altijd "blok overgeslagen —
                    // zelfde of ouder blok als de vorige momentopname" loggen) — root cause:
                    // ensureSlotConnected()'s eigen reset van
                    // `libre3LastSampleBucket`/`libre3LastSampleReading`/smoother/filter (zie
                    // verderop in die functie) zit achter `alreadyClearedForThisDevice ==
                    // deviceAddress`, en voor Libre3 is `deviceAddress` ALTIJD de vaste placeholder
                    // "juggluco" (zie Libre3SlotRestartBridge.kt's kdoc) — dus die check is na de
                    // EERSTE Libre3-koppeling voor dit slot voor altijd "al gewist" en reset nooit
                    // meer, ook niet bij een gloednieuwe fysieke sensor. Een herstart via DEZE
                    // bridge is per definitie altijd een nieuwe fysieke sensor (alleen
                    // performActivation() roept 'm aan, na een geslaagde NFC-activering) — dus hier
                    // expliciet, onvoorwaardelijk resetten, los van die kapotte check.
                    runtime.libre3LastSampleBucket = null
                    runtime.libre3LastSampleReading = null
                    runtime.smoother.reset()
                    runtime.libre3Filter.reset()
                    // RONDE 278 (bugfix, live-loganalyse: "geen deviceAddress bekend" vlak na een
                    // geslaagde NFC-heractivering, terwijl datzelfde adres seconden eerder/later
                    // prima gelezen werd) — een kortstondige lees-hik in AppSettings/DataStore, die
                    // de reguliere 15-30s-heartbeat-controle anders pas bij de VOLGENDE ronde zou
                    // herstellen (zie ensureSlotConnected()'s eigen ongelogde `return`s hierboven,
                    // sinds deze ronde WEL gelogd). Hier, waar een verbinding na een net geslaagde
                    // activering echt verwacht wordt, een paar keer kort opnieuw proberen voordat
                    // ensureSlotConnected() zelf aangeroepen wordt — maximaal 1,5s extra, geen
                    // invloed op de normale, veel vaker genomen "alles was al gewoon goed"-paden.
                    var settingsWaitAttempt = 0
                    while (settingsWaitAttempt < 5 &&
                        (settings.selectedSensor(slot).first() == null || settings.deviceAddress(slot).first() == null)
                    ) {
                        settingsWaitAttempt++
                        DiagnosticFileLogger.log(
                            "BleConnectionService: Libre3-herstart (slot=${slot.suffix}) wacht op instellingen " +
                                "(poging $settingsWaitAttempt)"
                        )
                        kotlinx.coroutines.delay(300L)
                    }
                    ensureSlotConnected(slot)
                }
                DiagnosticFileLogger.log("BleConnectionService: Libre3-herstart afgerond voor slot=${slot.suffix}")
                refreshNotification()
            }
        }

        // RONDE 236 — de melding toont "x min": elke minuut verversen zodat de leeftijd klopt.
        scope.launch {
            while (true) {
                kotlinx.coroutines.delay(60_000L)
                if (slotRuntimes.values.any { it.latestBgArrowText != null }) refreshNotification()
            }
        }

        // 11/08/2026 (editor, RONDE 89) — zie de klasse-kdoc en
        // ActiveWorkWakeLock.kt's kdoc: maakt de onderliggende WakeLock
        // eenmalig aan, houdt 'm verder NIET permanent vast.
        ActiveWorkWakeLock.ensure(this)

        // 13/08/2026 (editor, RONDE 107 — de alarm-EVALUATIEMOTOR) — een
        // volledig LOSSTAANDE, eigen periodieke lus (zie AlarmMonitor.kt's
        // kdoc voor waarom bewust niet gekoppeld aan de readings-collectors
        // hierboven/hieronder) — raakt geen enkel bestaand veld/
        // scan-tijdstip aan, leest alleen (read-only) uit Room/DataStore.
        // `onCreate()` draait precies één keer per service-instantie, dus
        // deze lus wordt nooit per ongeluk dubbel gestart door een
        // hernieuwde `onStartCommand()`-aanroep (die BOVEN al met opzet
        // idempotent is via startCommandMutex, maar dat mechanisme is hier
        // niet eens nodig).
        val alarmMonitor = AlarmMonitor(this)
        scope.launch {
            while (isActive) {
                runCatching { alarmMonitor.checkOnce() }
                delay(AlarmMonitor.CHECK_INTERVAL_MS)
            }
        }

        // 04/09/2026 (editor, RONDE 165) — zelfde patroon als de
        // alarmMonitor-lus hierboven: een losstaande, read-only periodieke
        // lus, geen enkele bestaande sensor-/scan-logica raakt hierdoor
        // aan. UPDATE_CHECK_INTERVAL_MS bewust ruim (12u) — dit is geen
        // tijdkritische controle zoals BG-metingen/alarmen, gewoon "is er
        // een nieuwere APK in de Drive-map" af en toe navragen, zie
        // update/UpdateChecker.kt's kdoc voor het volledige ontwerp
        // (inclusief waarom dit de eerste échte netwerkaanroep in deze
        // verder volledig offline app is).
        scope.launch {
            while (isActive) {
                runCatching {
                    when (val result = UpdateChecker.checkForUpdate(this@BleConnectionService)) {
                        is UpdateChecker.UpdateCheckResult.UpdateAvailable -> {
                            // 08/09/2026 (editor, RONDE 171, op verzoek voor
                            // een notificatie zodra er een update beschikbaar
                            // is) — tot nu toe schreef deze
                            // tak alleen naar AppSettings, zonder ooit iets op
                            // het scherm/in de meldingenbalk te tonen — een
                            // gebruiker kwam een nieuwe versie dus alleen tegen
                            // als die toevallig zelf het About-scherm opende.
                            // Eerst de OUDE bekende versionCode lezen, VOORDAT
                            // 'm overschreven wordt, zodat alleen een ECHT
                            // NIEUWE versie een melding geeft — niet elke 12
                            // uur opnieuw voor dezelfde, al eerder gemelde
                            // update.
                            val previouslyKnownVersionCode = settings.availableUpdateVersionCode.first()
                            settings.setAvailableUpdate(result.versionCode, result.fileId, result.fileName)
                            if (result.versionCode > previouslyKnownVersionCode) {
                                notifyUpdateAvailable(result.fileName)
                            }
                        }
                        is UpdateChecker.UpdateCheckResult.UpToDate ->
                            settings.clearAvailableUpdate()
                        // NotConfigured/Error: bewust NIETS wijzigen aan de
                        // bewaarde staat — een tijdelijke netwerkhapering
                        // mag een eerder gevonden "update beschikbaar" niet
                        // stilletjes laten verdwijnen.
                        is UpdateChecker.UpdateCheckResult.NotConfigured,
                        is UpdateChecker.UpdateCheckResult.Error -> Unit
                    }
                    settings.setLastUpdateCheckAt(System.currentTimeMillis())
                }
                delay(UPDATE_CHECK_INTERVAL_MS)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification("Connecting…"))

        // 09/08/2026 (editor, RONDE 59) — zie startCommandMutex's kdoc
        // hierboven: serialiseert de hele lees-check-vervang-reeks tussen
        // eventueel overlappende onStartCommand()-aanroepen, nu voor beide
        // slots ná elkaar binnen dezelfde lock.
        scope.launch {
            startCommandMutex.withLock {
                for (slot in SensorSlot.entries) {
                    ensureSlotConnected(slot)
                }
            }
            // Eén keer aan het eind: dekt zowel "een slot is niet
            // geconfigureerd" (geen losse statusregel meer nodig, zie
            // slotStatusText()) als de normale eerste-opstart-tekst af,
            // zonder te wachten op de eerste connectionState-emissie.
            refreshNotification()
        }
        // START_STICKY: Android mag de service bij geheugendruk stoppen, maar
        // moet 'm dan weer opstarten — een BLE-koppelservice die zomaar
        // wegblijft is erger dan een keer opnieuw opstarten.
        return START_STICKY
    }

    /**
     * 10/08/2026 (editor, RONDE 79) — precies de lees-check-vervang-launch-
     * reeks die vóór vandaag rechtstreeks in `onStartCommand()` stond, nu
     * geherbruikt per slot. Alle kdoc's uit rondes 33/59/66 (hieronder nog
     * steeds aanwezig bij de exacte regels waar ze bij hoorden) blijven
     * onverkort van toepassing — enige verschil is dat elke lezing/
     * vergelijking/toewijzing nu tegen de [SlotRuntime] van dít [slot] gaat
     * i.p.v. tegen service-brede velden. Ontbreekt een sensorType/adres voor
     * deze slot, dan is dat een normale "niets te doen"-situatie (geen
     * fout) — de andere slot kan prima wél actief zijn.
     */
    private suspend fun CoroutineScope.ensureSlotConnected(slot: SensorSlot) {
        val runtime = slotRuntimes.getValue(slot)

        val sensorType = settings.selectedSensor(slot).first()
        runtime.configuredSensorType = sensorType
        // RONDE 278 (bugfix-onderzoek, live-melding: na een Libre3-herstart liet noch de
        // early-return- noch de nieuwe-driver-log hieronder iets zien — dit zijn de twee enige
        // andere `return`s in deze functie, allebei VÓÓR die logregels, dus onzichtbaar als ze
        // raken. Nu expliciet loggen zodra dat voor Libre3 gebeurt, zodat een volgend log
        // bevestigt OF dit de oorzaak is i.p.v. te moeten gokken uit afwezigheid van logregels.
        if (sensorType == null) {
            DiagnosticFileLogger.log("BleConnectionService: ensureSlotConnected(slot=${slot.suffix}) direct return — geen sensor geselecteerd")
            return
        }
        val deviceAddress = settings.deviceAddress(slot).first()
        if (deviceAddress == null) {
            if (sensorType == SensorType.JUGGLUCO_LIBRE3) {
                DiagnosticFileLogger.log("BleConnectionService: ensureSlotConnected(slot=${slot.suffix}) direct return — geen deviceAddress bekend (sensorType=$sensorType)")
            }
            return
        }

        // 01/08/2026 (editor, na live-test — CareSens Air-koppelpogingen
        // startten telkens een GLOEDNIEUWE driver, ook binnen dezelfde
        // app-sessie zonder dat de gebruiker iets deed) — de oude check
        // (`connectionJob?.isActive == true`) was een verkeerde proxy:
        // `connect()` op een SensorDriver is bewust NIET suspend (start
        // z'n eigen async werk en keert meteen terug), dus de
        // `launch { ... driver.connect(...) }`-job hierboven is bijna
        // METEEN weer "niet actief" nadat onStartCommand voor het eerst
        // liep — ook al is de driver zelf nog volop aan het scannen/
        // verbinden/herverbinden. Elke volgende onStartCommand (bv. omdat
        // MainActivity opnieuw opgebouwd wordt bij het wisselen tussen
        // apps/schermen — zie kdoc bij deze class) zag dus altijd
        // "niet actief" en brak de nog lopende driver af voor een verse,
        // waardoor sensor-interne sessiestatus (zoals CareSens Air's
        // AppID-afwijzings-geheugen, zie CareSensAirDriver.kt) steeds
        // kwijtraakte vóór hij ooit gebruikt kon worden. Nu: kijk naar de
        // ECHTE, actuele staat van de driver zelf.
        val existingDriver = runtime.driver
        val driverLooksHealthy = existingDriver?.connectionState?.value?.let {
            it is ConnectionState.Connected || it is ConnectionState.Connecting || it is ConnectionState.Scanning
        } == true
        // 09/08/2026 (editor, RONDE 66, na live-melding met screenshot —
        // een dichte cluster sensor-wisselmarkers + een steeds
        // afgeknotte grafiek, ondanks maar één echte G6-sensor) — root
        // cause: ConnectionWatchdog.kt herstart deze service
        // ONVOORWAARDELIJK elke 6 minuten (bedoeld als veiligheidsnet
        // voor een écht vastgelopen proces), met als aanname dat de
        // `stillWorking`-check hierboven een gezonde, actieve driver
        // altijd zou herkennen en dan niets doet. Die aanname klopte
        // niet voor de G6: DexcomG6Driver verbreekt de verbinding
        // BEWUST na elke geslaagde meting (zie die klasse's kdoc) en
        // rapporteert in die normale, bedoelde tussenperiode
        // `ConnectionState.Error` (zie updateConnectionStatusAfterDisconnect()'s
        // kdoc — gezet na ELKE disconnect, ook een geslaagde) — geen van
        // de drie waarden die `driverLooksHealthy` hierboven als "nog
        // bezig" telt.
        //
        // Fix: `connectionJob` zelf is een betrouwbaardere graadmeter dan
        // de ruwe ConnectionState — de twee geneste `launch { ...collect
        // {...} }`-blokken verderop (state + readings) zijn kind-taken
        // van deze job, en zo'n kind-`Flow.collect{}` op een StateFlow/
        // SharedFlow eindigt nooit vanzelf — dus `connectionJob` blijft
        // `isActive` zolang er geen crash was, ONGEACHT welke
        // ConnectionState de driver op dat moment toevallig rapporteert.
        // Bewust een OR met de bestaande ConnectionState-check (niet een
        // vervanging).
        val jobStillAlive = runtime.connectionJob?.isActive == true
        val stillWorking = driverLooksHealthy || jobStillAlive
        if (stillWorking && runtime.activeSensorType == sensorType && runtime.activeDeviceAddress == deviceAddress) {
            // RONDE 274 — bulletproof-logging, alleen voor Libre3 (de andere sensortypes hebben dit
            // al jaren stabiel draaien en dit pad wordt hier zeer vaak genomen, bv. elke
            // onStartCommand): laat zien WAAROM een Libre3-herstartverzoek soms toch niets lijkt te
            // doen — dit early-return-pad kan dat zijn als de "oude" runtime-velden nog niet
            // (op tijd) gereset waren toen dit liep.
            if (sensorType == SensorType.JUGGLUCO_LIBRE3) {
                DiagnosticFileLogger.log(
                    "BleConnectionService: ensureSlotConnected(slot=${slot.suffix}) early-return " +
                        "(driverLooksHealthy=$driverLooksHealthy jobStillAlive=$jobStillAlive " +
                        "activeDeviceAddress=${runtime.activeDeviceAddress})"
                )
            }
            return
        }

        if (sensorType == SensorType.JUGGLUCO_LIBRE3) {
            // RONDE 274 — zie kdoc bij de early-return hierboven: dit bevestigt dat we hier WEL
            // doorlopen naar een gloednieuwe driver + connect(), met welk adres.
            DiagnosticFileLogger.log(
                "BleConnectionService: ensureSlotConnected(slot=${slot.suffix}) maakt nieuwe " +
                    "Libre3-driver aan (deviceAddress=$deviceAddress)"
            )
        }

        // Zie kdoc bij deze class — voorkomt meerdere gelijktijdig
        // actieve drivers/collectors PER SLOT (de andere slot's eigen
        // driver/job blijft hier volledig buiten schot).
        runtime.connectionJob?.cancel()
        runtime.driver?.disconnect()
        runtime.driver = null
        runtime.activeSensorType = sensorType
        runtime.activeDeviceAddress = deviceAddress
        runtime.sessionStartedAtMs = System.currentTimeMillis()
        // RONDE 265 — nieuwe sensor-sessie: een oude stilte-melding/herinnertimer van de
        // VORIGE sensor in dit slot mag niet blijven meetellen voor deze nieuwe.
        SensorSilenceNotifier.reset(slot)

        runtime.connectionJob = launch {
            val driver = SensorRegistry.createDriver(sensorType, slot)
            runtime.driver = driver

            // Statusupdates -> notificatietekst + ConnectionStatusBridge (UI).
            // 06/08/2026 (editor, RONDE 53) — was rechtstreeks
            // `updateNotification(describe(state))`; nu via
            // refreshNotification() (zie kdoc verderop), zodat een
            // eenmaal binnengekomen laatste meting de kale statustekst
            // kan blijven overschrijven zolang de verbinding actief
            // blijft.
            launch {
                driver.connectionState.collect { state ->
                    runtime.lastConnectionState = state
                    refreshNotification()
                    ConnectionStatusBridge.update(slot, state)
                    checkCompetingApps(slot, runtime, state)
                    // RONDE 265 — zie SensorSilenceNotifier's kdoc: generieke "al X min geen
                    // geldige meting"-melding, voor elk sensortype, naast de bestaande (alleen
                    // CareSens Air/Dexcom G6/G7, "mogelijk gekaapt door andere app") check hierboven.
                    runtime.activeSensorType?.let { type ->
                        SensorSilenceNotifier.checkAndNotifyIfDue(
                            this@BleConnectionService, slot, type,
                            runtime.latestReadingAtMs, runtime.sessionStartedAtMs, state
                        )
                    }
                }
            }
            // RONDE 291 — zie libre3HandleFiveMinuteSnapshot()'s kdoc: Libre3's eigen 1-minuut-
            // metingen gaan NOOIT rechtstreeks vanuit de reading-collector hieronder naar AAPS
            // (de twee `sensorType != JUGGLUCO_LIBRE3`-gates daar blijven ongewijzigd) — de
            // 5-minuten-momentopname zelf wordt nu reactief, in diezelfde reading-collector,
            // bepaald zodra een Libre3-meting opgeslagen wordt (geen losse klok-lus meer, zie die
            // functie's kdoc voor waarom). De LibreView-batch-upload-lus hieronder blijft wél een
            // losse, uur-getriggerde lus.
            if (sensorType == SensorType.JUGGLUCO_LIBRE3) {
                launch { libreViewUploadLoopForLibre3(slot) }
            }
            // Elke meting -> opslag + AAPS-broadcast. sensorStartedAtMs
            // komt altijd uit AppSettings (stabiel per gekozen sensor,
            // nu per slot), niet uit het driver-object zelf — zie
            // getOrInitSensorStartedAtMs()'s kdoc.
            //
            // 02/08/2026 (editor, controlevraag: bij een normale sensor
            // wissel heeft de nieuwe sensor amper historische data, dus zou
            // alleen de data uit het geheugen gewist moeten worden vanaf het
            // tijdstip van de eerste nieuwe sensor waarde, zodat de historie
            // wel zichtbaar blijft) — dit `connectionJob`-blok (en dus deze
            // `readings.collect`) start alleen opnieuw bij een
            // daadwerkelijk NIEUWE sensor-/apparaatkeuze VOOR DEZE SLOT
            // (zie de early-return hierboven bij eenzelfde
            // sensorType+adres), dus `firstReadingThisSession` bakent
            // precies één sessie af. Bij de EERSTE meting van die sessie
            // ruimen we eerst alles vanaf dat tijdstip op, MAAR ALLEEN
            // VOOR DIT SENSORTYPE (zie GlucoseReadingStore.trimFrom()'s
            // kdoc, RONDE 79 — anders zou een trim op deze slot ook de
            // nog geldige, gelijktijdig lopende historie van de ANDERE
            // slot wegvegen) — de oudere, nog geldige historie blijft
            // gewoon staan voor een naadloze aansluiting in de grafiek.
            var firstReadingThisSession = true
            launch {
                driver.readings.collect { reading ->
                    // RONDE 259 — safety net for ALL sensors. A value outside
                    // 20..600 mg/dL is outside every supported sensor's range,
                    // so it is a decode error. Never store it, chart it or send
                    // it to AAPS.
                    if (reading.glucoseMgdl > 600.0 || reading.glucoseMgdl < 20.0) {
                        DiagnosticFileLogger.log(
                            "BleConnectionService: implausible glucose ${reading.glucoseMgdl} mg/dL " +
                                "(slot=$slot) dropped, not stored and not sent."
                        )
                        return@collect
                    }
                    // RONDE 244 — use the start time of the CURRENT physical sensor (CareSens
                    // Air / G6 / G7), not the generic per-slot time that is set only once.
                    // AAPS makes a "sensor change" event from this value, and it skips a
                    // start time that is equal to or older than its last event. With the
                    // generic time, AAPS never saw a new sensor of the same type. Simulator and
                    // SmartGuide have no own session start and still use the generic time.
                    val startedAtMs = settings.effectiveSensorSessionStartedAtMs(slot, sensorType)
                    val stableReading = reading.copy(sensorStartedAtMs = startedAtMs)
                    if (firstReadingThisSession) {
                        firstReadingThisSession = false
                        // 09/08/2026 (editor, RONDE 66, na live-melding
                        // met screenshot — een dichte cluster
                        // sensor-wisselmarkers + een steeds afgeknotte
                        // grafiek) — zelfde bug-categorie als ronde 46's
                        // fix bij calibrationStore.clearAll() hieronder:
                        // `firstReadingThisSession` is een in-memory
                        // vlaggetje dat niet alleen bij een ECHTE nieuwe
                        // sensor op true staat, maar ook bij elke
                        // (voorheen te gretige, zie de `stillWorking`-fix
                        // hierboven) onnodige driver-herstart. Trim +
                        // wisselmarker horen alleen te gebeuren als dit
                        // device-adres daadwerkelijk NIEUW is t.o.v. de
                        // vorige keer dat deze twee al zijn uitgevoerd —
                        // net als bij kalibratie hieronder, persistent
                        // bijgehouden PER SLOT.
                        val alreadyHandledForThisDevice =
                            settings.getSensorSessionStartedForDeviceAddressOnce(slot) == deviceAddress
                        if (!alreadyHandledForThisDevice) {
                            // 28/08/2026 (editor, RONDE 153, CRITIEKE FIX) —
                            // was `trimFrom(timestampMs, sensorType)`: met
                            // twee gelijktijdig actieve slots van HETZELFDE
                            // sensortype (bv. CareSens Air + CareSens Air)
                            // zou een trim op deze slot ook de nog geldige
                            // historie van de ANDERE slot van datzelfde type
                            // hebben weggeveegd — zie GlucoseReadingStore.kt's
                            // kdoc bij trimFrom() voor de volledige analyse.
                            readingStore.trimFrom(stableReading.timestampMs, slot)
                            // 09/08/2026 (editor, RONDE 64) — een
                            // sensor wissel icoontje op de grafiek, dat
                            // binnen hetzelfde sensortype minder opvallend
                            // van kleur is en bij een sensortype-
                            // wissel opvallender — zelfde
                            // moment als trimFrom() hierboven (eerste meting
                            // van een nieuwe sensor-sessie). consumePending
                            // CrossTypeSwitch() geeft true terug precies
                            // wanneer AppSettings.setSelectedSensor() sinds de
                            // vorige sessie VAN DEZE SLOT een ECHTE
                            // type-wissel zag (G6 <-> CareSens <-> Simulator)
                            // — anders (bv. gewoon een nieuwe G6-sensorcode of
                            // een nieuwe transmitter binnen hetzelfde type)
                            // false, dus de subtiele kleur. Zie
                            // SensorSwitchEventEntity.kt's kdoc voor het
                            // volledige verhaal.
                            //
                            // 10/08/2026 (editor, RONDE 84, BUGFIX) — `sensorType`
                            // hier nu meegegeven (zie SensorSwitchEventEntity.kt's
                            // RONDE-84-kdoc): zonder dit kon een wisselmarker van
                            // deze slot niet onderscheiden worden van de andere
                            // slot's markers, en verscheen 'm dus op BEIDE
                            // tabbladen's grafiek.
                            switchEventStore.record(
                                timestampMs = stableReading.timestampMs,
                                crossType = settings.consumePendingCrossTypeSwitch(slot),
                                sensorType = sensorType
                            )
                            settings.setSensorSessionStartedForDeviceAddress(slot, deviceAddress)
                        }
                        // 05/08/2026 (editor, RONDE 43, op verzoek) — bij
                        // iedere sensorwissel moeten de kalibratiegegevens
                        // van de vorige sensor gewist worden.
                        //
                        // 06/08/2026 (editor, RONDE 46, BUGFIX na
                        // live-melding dat de kalibratiedata niet persistent
                        // was over een app-update of een telefoonherstart)
                        // — alleen legen als het
                        // device-adres AFWIJKT van waarvoor de laatste keer
                        // al geleegd is (persistent bijgehouden PER SLOT,
                        // overleeft dus zelf ook een herstart) — dat adres
                        // verandert alleen bij een ECHTE nieuwe koppeling
                        // (ander fysiek BLE-apparaat), niet bij gewoon
                        // opnieuw verbinden met dezelfde sensor.
                        //
                        // 10/08/2026 (editor, RONDE 79) — `calibrationStore.
                        // clearAll()` wist voorheen de HELE tabel (er was
                        // toch maar één actieve sensor); nu VERPLICHT
                        // gescoped op [sensorType] (zie CalibrationStore.kt's
                        // kdoc) — anders zou een nieuwe-sensor-detectie op
                        // deze slot ook de nog geldige kalibratiedata van een
                        // gelijktijdig actieve ANDERE slot wegvegen, exact
                        // dezelfde bugklasse als GlucoseReadingStore hierboven.
                        val alreadyClearedForThisDevice =
                            settings.getCalibrationClearedForDeviceAddressOnce(slot) == deviceAddress
                        if (!alreadyClearedForThisDevice) {
                            // 11/08/2026 (editor, RONDE 90 — op verzoek: één
                            // gedeelde vingerprik-database tussen beide
                            // slots) — `calibrationStore.clearAll(sensorType)`
                            // stond hier voorheen: bij elke nieuwe fysieke
                            // sensor-sessie werd de kalibratiedata van het
                            // VORIGE sensortype volledig gewist. Met een
                            // gedeelde rij per vingerprik (i.p.v. impliciet
                            // "eigendom" van precies één sensor) zou dat nu
                            // een vingerprik kunnen wegvegen die de ANDERE,
                            // gelijktijdig actieve slot nog gebruikt — zie
                            // CalibrationStore.kt's klasse-kdoc. Vervangen
                            // door een pure tijdfilter aan de leeskant
                            // (CalibrationScreen.kt filtert al op
                            // `timestampMs >= sensorStartedAtMs` van DEZE
                            // sessie): een oude vingerprik van vóór deze
                            // sensorwissel wordt zo simpelweg niet meer
                            // OPGEHAALD, zonder 'm te hoeven wissen — geen
                            // functieverlies voor deze sessie, wel behoud
                            // voor de andere slot.
                            settings.setCalibrationClearedForDeviceAddress(slot, deviceAddress)
                            // 06/08/2026 (editor, RONDE 49) — zelfde
                            // moment als de kalibratie-leging hierboven:
                            // een daadwerkelijk nieuwe fysieke sensor
                            // start ook met een vers smoothing-filter
                            // (nu: dit slot's EIGEN smoother-instantie),
                            // zodat de oude sensor's geleerde meetruis/
                            // toestand niet blijft doorwerken op de
                            // eerste metingen van de nieuwe sensor.
                            runtime.smoother.reset()
                            runtime.libre3Filter.reset()
                            // RONDE 264/291 — een echt nieuwe fysieke sensor begint ook met een
                            // vers blok-tegenhouder: het vorige blok-nummer heeft niets te maken
                            // met deze nieuwe sensor's eigen metingen, en de vorige "laatst
                            // gekozen momentopname" hoort ook niet meer als trend-referentie te
                            // dienen.
                            runtime.libre3LastSampleBucket = null
                            runtime.libre3LastSampleReading = null
                            // 06/08/2026 (editor, RONDE 53) — zelfde
                            // moment: een eventueel nog getoonde waarde
                            // van de VORIGE fysieke sensor hoort niet in
                            // de notificatie te blijven hangen terwijl er
                            // op de nieuwe nog niets binnen is.
                            runtime.latestReadingNotificationText = null
                            runtime.latestChipText = null
                            runtime.latestTitleText = null
                            runtime.latestBgValue = null
                            runtime.latestBgArrowText = null
                            runtime.latestDeltaText = null
                            runtime.latestReadingAtMs = 0L
                            runtime.latestCircleBitmap = null
                            runtime.latestSmallIconBitmap = null
                        }
                    }
                    // 05/08/2026 (editor, RONDE 43) — kalibratie toepassen
                    // vóór opslag/broadcast, zodat de gekalibreerde
                    // waarde overal "telt" (thuisscherm, grafiek, én de
                    // xDrip-broadcast naar AAPS) — zie
                    // GlucoseReading.rawSensorMgdl's kdoc voor hoe de
                    // ruwe waarde ernaast bewaard blijft voor de UI.
                    //
                    // 06/08/2026 (editor, RONDE 49) — smoothing volgt HIERNA,
                    // niet ervoor: zie smoothing/KalmanSmoother.kt's kdoc
                    // en het overleg dat daaraan voorafging, waarin bevestigd
                    // werd dat eerst de kalibratie en dan pas de smoothing
                    // moet gebeuren — het filter ziet
                    // dus steeds de al-gekalibreerde waarde, nooit de
                    // ruwe sensorwaarde, precies zoals AAPS's eigen UKF
                    // (`calibratedOrValue`) dat ook doet.
                    val calibratedReading = applyCalibrationIfEnabled(stableReading, sensorType, slot)
                    val smoothedReading = applySmoothingIfEnabled(calibratedReading, runtime.smoother, runtime.libre3Filter, slot, sensorType)
                    // Lokale opslag (status-/grafiekscherm) gebeurt
                    // ALTIJD; alleen de broadcast naar AAPS zelf is
                    // voorwaardelijk.
                    //
                    // 10/08/2026 (editor, RONDE 79) — vervangt de oude,
                    // globale `settings.isBroadcastEnabled()`-schakelaar:
                    // beide slots moeten kunnen zenden naar AAPS, waarbij er
                    // uiteraard maar max 1 tegelijk actief kan zijn, maar ze
                    // moeten ook allebei uit kunnen staan — daarom is er nu
                    // een nullable AAPS_ACTIVE_SLOT —
                    // deze slot zendt alleen als hij daadwerkelijk de
                    // gekozen actieve slot is; `null` (of de ANDERE slot)
                    // betekent gewoon niet zenden, zonder dat dat de lokale
                    // opslag/UI voor deze slot raakt.
                    // 28/08/2026 (editor, RONDE 153, CRITIEKE FIX) — [slot]
                    // nu meegegeven, zie GlucoseReadingStore.kt's kdoc bij
                    // record()/GlucoseReadingEntity.kt's kdoc bij `slot`.
                    // 08/09/2026 (editor, RONDE 173) — zie XDripBroadcaster.kt's
                    // kdoc bij buildBundle(): de broadcast-richting moet
                    // voortaan hetzelfde GEMETEN verschil gebruiken als het
                    // thuisscherm, niet de ruwe trendbyte. Daarvoor is de
                    // meting VAN VÓÓR deze nieuwe (dus de huidige
                    // `latestReading` op het moment vlak vóór `record()`
                    // hieronder) nodig — bewust vóór `record()` opgevraagd,
                    // anders zou de net-opgeslagen `smoothedReading` zichzelf
                    // als "vorige" meting terugkrijgen.
                    val previousReadingForBroadcast = readingStore.latestReading(slot = slot).first()
                    readingStore.record(smoothedReading, slot)
                    // RONDE 291 — zie libre3HandleFiveMinuteSnapshot()'s kdoc: Libre3's 5-minuten-
                    // momentopname voor AAPS wordt nu meteen hier, reactief, gekozen i.p.v. door een
                    // losse klok-lus.
                    if (sensorType == SensorType.JUGGLUCO_LIBRE3) {
                        libre3HandleFiveMinuteSnapshot(slot, runtime, smoothedReading)
                    }
                    // RONDE 280/281 (Task A fase 3) — GEEN upload-poging meer hier per meting (dat
                    // zou de telefoon elke minuut even belasten, zie het batterijgesprek) — de lokale
                    // opslag hierboven IS de backlog; libreViewUploadLoopForLibre3() hieronder stuurt
                    // 'm eens per uur (plus bij verbinden/loskoppelen/netwerk-terugkeer) in één batch.
                    // RONDE 256 — raw / calibrated / filtered of the AAPS-sending (reference) sensor to a
                    // CSV file, for the comparison with the Juggluco (Libre 3) test. Writing only.
                    if (sensorType != SensorType.JUGGLUCO_LIBRE3 && settings.getAapsActiveSlotOnce() == slot) {
                        runCatching {
                            com.fclglucolink.app.sensor.juggluco.ReferenceCsvLog.append(
                                this@BleConnectionService, slot.name, stableReading, calibratedReading, smoothedReading
                            )
                        }
                    }
                    // RONDE 285 (was: "readings of the Juggluco (Libre 3) test sensor never go to
                    // AAPS" — stale since RONDE 264 added aapsForwardLoopForLibre3() below, which
                    // DOES broadcast Libre3 to AAPS, just on its own 5-minute clock instead of every
                    // 1-minute reading) — Libre3 is excluded HERE only to avoid double-broadcasting
                    // every 1-minute reading on top of that 5-minute loop, not to keep it off AAPS.
                    if (settings.getAapsActiveSlotOnce() == slot && sensorType != SensorType.JUGGLUCO_LIBRE3) {
                        // 20/08/2026 (editor, RONDE 115) — zie
                        // XDripBroadcaster.kt's kdoc bij sourceInfo(): AAN ->
                        // dezelfde AAPS-v3+v4-vertrouwde code voor elke
                        // sensor, UIT -> de bestaande per-sensor omschrijving.
                        val universalSourceCode = settings.isXdripUniversalSourceCodeEnabledOnce()
                        XDripBroadcaster.broadcast(
                            this@BleConnectionService,
                            smoothedReading,
                            universalSourceCode,
                            previousReadingForBroadcast
                        )
                    }
                    // RONDE 243 — WatchDrip+ feed. Follows the AAPS slot; when AAPS is set
                    // to "Off", every slot is shown. Never touches the AAPS broadcast above.
                    if (WatchdripBridge.isActive()) {
                        val watchSlot = settings.getAapsActiveSlotOnce()
                        if (watchSlot == null || watchSlot == slot) {
                            runCatching {
                                buildWatchSnapshot(watchSlot ?: slot, WatchdripBridge.hoursNeeded())
                                    ?.let { WatchdripBridge.publish(this@BleConnectionService, it) }
                            }.onFailure { DiagnosticFileLogger.log("WatchDrip+: versturen mislukt: ${it.message}") }
                        }
                    }
                    // 06/08/2026 (editor, RONDE 53) — zie
                    // refreshNotification()'s kdoc verderop: laat de
                    // notificatie voortaan de laatste BG-waarde tonen
                    // i.p.v. alleen de kale verbindingsstatus.
                    // 13/08/2026 (editor, RONDE 104, Fase 1) — zie ui/Units.kt's
                    // [GlucoseUnit]-kdoc: notificatietekst volgt voortaan de
                    // gekozen weergave-eenheid i.p.v. hardcoded mmol/L.
                    // 05/10/2026 (editor, RONDE 214) — trendpijl erbij, zodat
                    // de (nu ook op het lock screen zichtbare) melding in
                    // één oogopslag waarde + richting toont.
                    runtime.latestReadingNotificationText =
                        smoothedReading.glucoseMgdl.formatForDisplayWithUnit(settings.getDisplayUnitOnce()) +
                            " " + trendArrow(smoothedReading.trendMgdlPerMin)
                    val bgOnly = smoothedReading.glucoseMgdl.formatForDisplay(settings.getDisplayUnitOnce())
                    // RONDE 229 — chip-tekst met trendpijl (klein, ~7 tekens).
                    // RONDE 232 — chip/grote tekst rechts alleen de BG (zoals AAPS); pijl en delta in de titel.
                    runtime.latestChipText = bgOnly
                    val displayUnit = settings.getDisplayUnitOnce()
                    val deltaText = previousReadingForBroadcast?.let {
                        val d = smoothedReading.glucoseMgdl - it.glucoseMgdl
                        if (displayUnit == GlucoseUnit.MGDL) "%+.0f".format(d) else "%+.1f".format(d.mgdlToMmol())
                    }
                    runtime.latestBgValue = if (displayUnit == GlucoseUnit.MGDL) Math.round(smoothedReading.glucoseMgdl).toDouble()
                        else Math.round(smoothedReading.glucoseMgdl.mgdlToMmol() * 10.0) / 10.0
                    runtime.latestBgIsMgdl = displayUnit == GlucoseUnit.MGDL
                    runtime.latestBgArrowText = bgOnly + " " + trendArrow(smoothedReading.trendMgdlPerMin)
                    runtime.latestDeltaText = deltaText
                    runtime.latestTitleText = bgOnly + " " + trendArrow(smoothedReading.trendMgdlPerMin) +
                        (deltaText?.let { " $it" } ?: "")
                    runtime.latestCircleBitmap = runCatching {
                        LockScreenBgIcon.render(
                            bgText = bgOnly,
                            glucoseMgdl = smoothedReading.glucoseMgdl,
                            deltaMgdl = previousReadingForBroadcast?.let { smoothedReading.glucoseMgdl - it.glucoseMgdl }
                        )
                    }.getOrNull()
                    runtime.latestSmallIconBitmap = runCatching {
                        LockScreenBgIcon.renderSmall(
                            bgText = bgOnly,
                            deltaMgdl = previousReadingForBroadcast?.let { smoothedReading.glucoseMgdl - it.glucoseMgdl }
                        )
                    }.getOrNull()
                    runtime.latestReadingAtMs = smoothedReading.timestampMs
                    refreshNotification()
                }
            }

            driver.connect(this@BleConnectionService, deviceAddress)

            // Zie kdoc bij deze class — alleen relevant voor de
            // simulator, echte sensoren hebben hier geen "hervat
            // commando" nodig (die scannen/verbinden vanuit connect()
            // zelf opnieuw).
            if (sensorType == SensorType.SIMULATOR) {
                resumeSimulatorIfNeeded(slot)
            }
        }
    }

    /**
     * RONDE 243 — the data for one WatchDrip+ answer: the stored readings of the last [hours]
     * hours (oldest first), the display unit and the alarm limits. Null when there is nothing.
     * [slot] null means all slots.
     */
    private suspend fun buildWatchSnapshot(slot: SensorSlot?, hours: Long): WatchdripBridge.WatchSnapshot? {
        val readings = readingStore.recentReadings(hours, slot).first()
        if (readings.isEmpty()) return null
        return WatchdripBridge.WatchSnapshot(
            readings = readings.sortedBy { it.timestampMs },
            doMgdl = settings.getDisplayUnitOnce() == GlucoseUnit.MGDL,
            lowMgdl = settings.getAlarmThresholdMgdlOnce(AlarmType.LOW),
            highMgdl = settings.getAlarmThresholdMgdlOnce(AlarmType.HIGH)
        )
    }

    // RONDE 248 — Bluetooth-adapter aan/uit: loggen en na "aan" alle sensorverbindingen
    // vers opzetten (Juggluco doet hetzelfde: STATE_ON -> connectToAllActiveDevices).
    private var bluetoothStateReceiver: BroadcastReceiver? = null

    private fun registerBluetoothStateReceiver() {
        if (bluetoothStateReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
                when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                    BluetoothAdapter.STATE_OFF ->
                        DiagnosticFileLogger.log("Bluetooth-adapter UIT (door gebruiker, systeem of energiebeheer)")
                    BluetoothAdapter.STATE_ON -> {
                        DiagnosticFileLogger.log("Bluetooth-adapter weer AAN — sensorverbindingen worden vers opgezet")
                        scope.launch {
                            delay(1_500L)
                            restartAllSlotConnections()
                        }
                    }
                }
            }
        }
        bluetoothStateReceiver = receiver
        runCatching { registerReceiver(receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)) }
            .onFailure { DiagnosticFileLogger.log("Bluetooth-ontvanger registreren mislukt: ${it.message}") }
    }

    private suspend fun CoroutineScope.restartAllSlotConnections() {
        startCommandMutex.withLock {
            for (slot in SensorSlot.entries) {
                val runtime = slotRuntimes.getValue(slot)
                if (runtime.activeSensorType == null) continue
                runtime.connectionJob?.cancel()
                runtime.driver?.disconnect()
                runtime.driver = null
                runtime.activeSensorType = null
                runtime.activeDeviceAddress = null
                DiagnosticFileLogger.log("Bluetooth terug: slot $slot opnieuw gestart")
            }
            for (slot in SensorSlot.entries) ensureSlotConnected(slot)
        }
        refreshNotification()
    }

    override fun onDestroy() {
        bluetoothStateReceiver?.let { runCatching { unregisterReceiver(it) } }
        bluetoothStateReceiver = null
        ServiceHeartbeat.stop()
        WatchdripBridge.stop(this)
        for (runtime in slotRuntimes.values) {
            runtime.connectionJob?.cancel()
            runtime.driver?.disconnect()
            runtime.driver = null
            runtime.activeSensorType = null
            runtime.activeDeviceAddress = null
        }
        serviceJob.cancel()
        // 11/08/2026 (editor, RONDE 89) — zie ActiveWorkWakeLock.kt's kdoc.
        ActiveWorkWakeLock.releaseAll()
        // 13/08/2026 (editor, RONDE 107) — deze service stopt zelden (zie
        // android:stopWithTask="false"), maar als het toch gebeurt terwijl
        // er net een alarm klinkt, moet dat geluid niet eindeloos
        // doorspelen zonder dat AlarmMonitor.kt er nog iets aan kan doen
        // (die lus stopt immers mee met `serviceJob.cancel()` hierboven).
        AlarmSoundPlayer.stop()
        super.onDestroy()
    }

    /**
     * Zie kdoc bij deze class. Leest de laatst actieve simulator-modus terug
     * (AppSettings.readActiveSimulatorMode(slot)) en stuurt 'm zo nodig
     * opnieuw naar SimulatorControlBridge — de SimulatorDriver die net via
     * driver.connect() is opgezet luistert daar al op. Bewust GEEN commando
     * sturen als de modus None is (bv. gebruiker had zelf op Stop gedrukt) —
     * dan moet de simulator na een herstart ook stil blijven staan, niet
     * vanzelf weer beginnen.
     *
     * List-replay's waarden staan niet in de opgeslagen modus zelf — die
     * worden hier opnieuw uit AppSettings.externalListUri(slot) gelezen
     * (dezelfde bestandslees-helper als het setup-scherm, zie
     * sensor/simulator/SimulatorListFile.kt), zodat een ondertussen
     * gewijzigd bestand altijd de actuele inhoud gebruikt. Als het bestand
     * niet meer leesbaar is (bv. verplaatst/verwijderd), gebeurt er simpelweg
     * niets — geen crash, de gebruiker moet dan zelf opnieuw een bestand
     * kiezen via het setup-scherm.
     *
     * 10/08/2026 (editor, RONDE 79) — zie kdoc bij deze class: het commando
     * zelf gaat nog via de niet-slot-bewuste SimulatorControlBridge, dus dit
     * werkt vandaag alleen correct als er maar één slot tegelijk de
     * simulator gebruikt (het huidige, geteste scenario).
     */
    private suspend fun resumeSimulatorIfNeeded(slot: SensorSlot) {
        when (val mode = settings.readActiveSimulatorMode(slot)) {
            is PersistedSimulatorMode.None -> {}
            is PersistedSimulatorMode.Repeat ->
                SimulatorControlBridge.startRepeating(mode.glucoseMgdl, mode.intervalMs)
            is PersistedSimulatorMode.RandomWalk ->
                SimulatorControlBridge.startRandomWalk(mode.intervalMs)
            is PersistedSimulatorMode.ListReplay -> {
                val uriString = settings.externalListUri(slot).first() ?: return
                val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return
                val mgdlValues = runCatching { readMmolValuesFromUri(this, uri) }
                    .getOrDefault(emptyList())
                    .map { it.mmolToMgdl() }
                if (mgdlValues.isNotEmpty()) {
                    // 29/08/2026 (editor, RONDE 163) — mode.baselineMgdl
                    // doorgeven, zie PersistedSimulatorMode.ListReplay's
                    // kdoc: zonder dit zou een service-herstart halverwege
                    // de baseline-opwarm-/eindfase op de verkeerde waarde
                    // hervatten.
                    SimulatorControlBridge.startListReplay(mode.baselineMgdl, mgdlValues, mode.intervalMs)
                }
            }
        }
    }

    /**
     * 05/08/2026 (editor, RONDE 43) — past CalibrationEngine.computeCalibration()
     * toe op één binnenkomende meting. `reading.glucoseMgdl` blijft ONgewijzigd
     * als kalibratie uitstaat (identity — geen enkele overhead/gedragswijziging
     * voor gebruikers die de functie niet gebruiken). Zodra aan: `glucoseMgdl`
     * wordt de gekalibreerde waarde, `rawSensorMgdl` blijft de ruwe sensorwaarde
     * (zie GlucoseReading.rawSensorMgdl's kdoc).
     *
     * 10/08/2026 (editor, RONDE 79) — [sensorType] erbij: `calibrationStore.
     * entriesOnce()` is nu verplicht gescoped (zie CalibrationStore.kt's
     * kdoc), zodat de fit-wiskunde van deze slot nooit vingerprik-data van
     * een gelijktijdig actieve ANDERE slot meeweegt.
     *
     * 10/08/2026 (editor, RONDE 80, op verzoek na live-test — kalibratie-
     * offset bleek bij zowel slot A als B gebruikt te worden) — [slot] erbij:
     * modus/handmatige-offset zijn nu ook per-slot (zie AppSettings.kt's
     * kdoc), dus die moeten hier ook gescoped opgevraagd worden. `enabled`
     * (aan/uit) blijft bewust globaal, geen apart verzoek daarvoor.
     *
     * 11/08/2026 (editor, RONDE 90 — gedeelde vingerprik-database) —
     * `entriesOnce()` vereist nu ook [sinceMs] (zie CalibrationStore.kt's
     * kdoc): dezelfde sensor-start-tijd van deze sessie die
     * CalibrationScreen.kt gebruikt voor de rijlijst/fit, zodat de LIVE
     * kalibratie die hier op elke binnenkomende meting wordt toegepast
     * nooit een ANDERE verzameling vingerprikken gebruikt dan wat de
     * gebruiker op dat scherm daadwerkelijk ziet/aangevinkt heeft.
     *
     * 18/08/2026 (editor, RONDE 113) — zet nu ook [GlucoseReading.
     * calibratedMgdl] (zie dat veld's kdoc): dezelfde waarde als
     * `glucoseMgdl` hieronder, maar dit veld overleeft de daaropvolgende
     * applySmoothingIfEnabled()-stap ongewijzigd, zodat StatusScreen.kt's
     * pipeline-regel raw/gekalibreerd/gefilterd alle drie tegelijk kan tonen.
     *
     * 22/08/2026 (editor, RONDE 122, CRITICAL FIX — na live-melding dat de
     * kalibratiecurve van de vorige sensor nog steeds actief was nadat de
     * nieuwe sensor gestart was) — [sinceMs] komt nu van AppSettings.
     * effectiveSensorSessionStartedAtMs() i.p.v. de generieke, NOOIT-per-
     * fysieke-sensor-herziene getOrInitSensorStartedAtMs() — zie die
     * functie's kdoc voor de volledige root-cause-analyse. Zonder deze fix
     * bleven vingerprik-entries (en dus de fit-curve) van een VORIGE
     * fysieke sensor van hetzelfde type gewoon meewegen na het starten van
     * een nieuwe.
     */
    private suspend fun applyCalibrationIfEnabled(reading: GlucoseReading, sensorType: SensorType, slot: SensorSlot): GlucoseReading {
        if (!settings.isCalibrationEnabled()) return reading
        val sinceMs = settings.effectiveSensorSessionStartedAtMs(slot, sensorType)
        val entries = calibrationStore.entriesOnce(sensorType, sinceMs)
        val mode = settings.getCalibrationModeOnce(slot)
        val manual = settings.getCalibrationManualOnce(slot, sinceMs)
        val manualOffsetMgdl = manual.offsetMmol.mmolToMgdl()
        val result = computeCalibration(
            sensorMgdl = reading.glucoseMgdl,
            allEntries = entries,
            mode = mode,
            manual = manual,
            manualOffsetMgdl = manualOffsetMgdl,
            now = reading.timestampMs,
            forcedEntryIds = settings.getCalibrationForcedEntryIdsOnce()
        )
        return reading.copy(
            glucoseMgdl = result.calibratedMgdl,
            rawSensorMgdl = reading.glucoseMgdl,
            calibratedMgdl = result.calibratedMgdl
        )
    }

    /**
     * 06/08/2026 (editor, RONDE 49) — past het Kalman-filter (KalmanSmoother.kt)
     * toe op één binnenkomende (al-gekalibreerde) meting. Zelfde identity-
     * patroon als applyCalibrationIfEnabled hierboven: `reading.glucoseMgdl`
     * blijft ONgewijzigd als smoothing uitstaat. `rawSensorMgdl` (de ruwe
     * sensorwaarde, al dan niet via kalibratie aangepast — zie
     * applyCalibrationIfEnabled) wordt hier bewust NIET aangeraakt: de UI's
     * "raw"-weergave (StatusScreen.kt, GlucoseChart.kt's open cirkel) moet de
     * ongefilterde meting blijven tonen, alleen de hoofdwaarde wordt gladgestreken.
     *
     * 10/08/2026 (editor, RONDE 79) — [smoother] komt nu van de aanroeper
     * (dit slot's eigen `runtime.smoother`) i.p.v. een enkel, service-breed
     * gedeeld filter — zie SlotRuntime's kdoc.
     *
     * 16/08/2026 (editor, RONDE 111) — geeft nu ook een [breakInDecayFactor]
     * mee aan de smoother, zie [computeBreakInDecayFactor]'s kdoc en
     * KalmanSmoother.kt's klasse-kdoc voor het volledige mechanisme.
     *
     * 18/08/2026 (editor, RONDE 113) — [GlucoseReading.calibratedMgdl] wordt
     * hier bewust NIET aangeraakt (net als `rawSensorMgdl` hierboven): dat
     * veld moet de gekalibreerde-maar-nog-niet-gladgestreken tussenwaarde
     * blijven, zie dat veld's kdoc.
     *
     * 18/08/2026 (editor, RONDE 114) — leest nu ook AppSettings.
     * smoothingStrength en geeft die door aan [KalmanSmoother.smooth] — zie
     * [SmoothingStrength]'s kdoc voor waarom dit, net als
     * [breakInDecayFactor], per aanroep vers gelezen wordt i.p.v. eenmalig in
     * de smoother gebakken: een wijziging in Settings werkt zo direct door
     * op de eerstvolgende meting.
     */
    /**
     * RONDE 291 (op verzoek, na vergelijking met JugglucoNG's `ExchangeUpdateGate`: "neem dat maar
     * over") — vervangt [aapsForwardLoopForLibre3] (tot deze ronde: een losse, klok-getriggerde
     * AlarmManager-lus met een vaste grace-marge). Libre3 levert elke minuut een meting, maar AAPS
     * verwacht een stabiele 5-minuten-cadans. In plaats van zelf op de wandklok te TIKKEN en dan de
     * laatst-opgeslagen meting te PAKKEN, reageert deze functie nu direct op elke binnenkomende
     * meting (aangeroepen vanuit de reading-collector, meteen na `readingStore.record()`): ze deelt
     * de meting in een epoch-uitgelijnd 5-minuten-blok in (`timestampMs / AAPS_FORWARD_GRID_MS`,
     * dus vast op xx:00/xx:05/.../xx:55 — net als het oude grid) en de EERSTE meting die in een
     * NIEUW blok valt, is de 5-minuten-momentopname.
     *
     * Vergelijking met de oude lus (zie Juggluco's `ExchangeUpdateGate.kt`, hetzelfde principe:
     * `bucket = tijdstempel / intervalMs`, eerste meting van een nieuw blok wint):
     * - Geen vaste grace-marge meer nodig: de oude lus moest GOKKEN hoe laat na elke kloktik de
     *   "echte" 5de-minuut-meting al binnen zou zijn (RONDE 286 zette die marge van 18s naar 35s,
     *   op basis van een gemeten landingsfase van ~21-26s) — een gok die bij een toekomstige
     *   BLE-(her)verbinding met een andere landingsfase een heel AAPS-interval kon laten missen.
     *   Deze bucket-poort heeft niets te gokken: ze reageert op wat er binnenkomt, wanneer het ook
     *   binnenkomt.
     * - Geen apart "metingnummer-ondergrens"-mechanisme (`AAPS_FORWARD_MIN_LIFECOUNT_GAP`) meer
     *   nodig: een blok-vergelijking (`bucket > lastBucket`) kan per constructie nooit twee keer
     *   dezelfde 5 minuten kiezen, dus die aparte gate was overbodige complexiteit.
     * - Verzendmoment ligt hierdoor gemiddeld ~9-14s EERDER dan bij de oude lus (die wachtte tot
     *   de grace-marge verstreken was, ook als de meting al eerder binnen was) — niet dat dit voor
     *   de dosering uitmaakt: AAPS berekent de leeftijd van een meting altijd uit de ingebakken
     *   tijdstempel, nooit uit het ontvangstmoment, dus dat verschil is puur kosmetisch.
     *
     * 28/11/2026 (RONDE 264, behouden) — deze 5-minuten-keuze gebeurt voor ELKE Libre3-slot, OOK
     * als die slot niet de AAPS-actieve slot is: zo laat de grafiek (via
     * [GlucoseReading.isFiveMinuteSample]) altijd zien welke meting bij een echte 5-minuten-cyclus
     * zou horen. Alleen de daadwerkelijke [XDripBroadcaster.broadcast]-aanroep naar AAPS blijft
     * voorwaardelijk op `settings.aapsActiveSlot`.
     *
     * Geen eigen coroutine/opruimcode meer nodig (in tegenstelling tot de oude lus): dit is een
     * gewone functie, aangeroepen synchroon binnen de bestaande reading-collector-coroutine, die
     * toch al stopt zodra deze slot herstart/stopt/van sensortype wisselt.
     */
    private suspend fun libre3HandleFiveMinuteSnapshot(
        slot: SensorSlot,
        runtime: SlotRuntime,
        candidate: GlucoseReading
    ) {
        val bucket = candidate.timestampMs / AAPS_FORWARD_GRID_MS
        val lastBucket = runtime.libre3LastSampleBucket
        if (lastBucket != null && bucket <= lastBucket) {
            // Deze meting hoort bij een blok dat al een momentopname heeft (of is ouder/gelijk,
            // bv. een dubbele/vertraagde levering) — niets te doen, wacht op de eerste meting van
            // het volgende blok.
            return
        }

        // Vanaf hier: dit IS de 5-minuten-momentopname voor deze slot, ongeacht of hij ook
        // daadwerkelijk naar AAPS gaat — zie functie-kdoc hierboven. Eerst de VORIGE momentopname
        // bewaren (voor de trendberekening van XDripBroadcaster hieronder), dan pas de
        // runtime-velden bijwerken — anders zou de zojuist gekozen meting zichzelf als "vorige"
        // teruggeven.
        val previousSampleForTrend = runtime.libre3LastSampleReading
        readingStore.markFiveMinuteSample(candidate.timestampMs, slot)
        runtime.libre3LastSampleBucket = bucket
        runtime.libre3LastSampleReading = candidate

        if (settings.getAapsActiveSlotOnce() == slot) {
            val universalSourceCode = settings.isXdripUniversalSourceCodeEnabledOnce()
            XDripBroadcaster.broadcast(
                this@BleConnectionService,
                candidate,
                universalSourceCode,
                previousSampleForTrend
            )
            DiagnosticFileLogger.log(
                "Libre3 5-minuten-poort (slot=$slot): momentopname gekozen EN naar AAPS verzonden — " +
                    "${candidate.glucoseMgdl} mg/dL, blok=$bucket, tijdstip=" +
                    java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date(candidate.timestampMs))
            )
        } else {
            DiagnosticFileLogger.log(
                "Libre3 5-minuten-poort (slot=$slot): momentopname gekozen (${candidate.glucoseMgdl} mg/dL, " +
                    "blok=$bucket) — NIET naar AAPS verzonden, deze slot is niet de AAPS-actieve slot"
            )
        }
    }

    /**
     * RONDE 280/281 (Task A fase 3, "metingen zenden naar LibreView") — zie
     * Libre3LibreViewUploader.kt's klasse-kdoc voor het volledige ontwerp (batch-upload i.p.v.
     * per meting). Deze lus bepaalt alleen WANNEER [Libre3LibreViewUploader.attemptBatchUpload]
     * aangeroepen wordt, niet HOE — drie momenten:
     *
     * 1. Meteen bij het starten van deze lus (sensor net verbonden) — vangt zowel een gloednieuwe
     *    sensor (eerste registratie + sensor-start-event) als een offline-periode sinds de vorige
     *    sessie in één keer op, zonder op de eerste volle uur-tik te hoeven wachten.
     * 2. Elk uur via [Libre3LibreViewUploadAlarm] — zelfde Doze-vrije AlarmManager-architectuur
     *    als [aapsForwardLoopForLibre3]'s 5-minuten-wekker hierboven, zie die kdoc voor de
     *    analyse van waarom een kale `delay()` hier niet volstaat.
     * 3. Eenmalig in de `finally` zodra deze lus stopt (sensor losgekoppeld/gewisseld) — een
     *    laatste flush zodat er nooit tot wel 59 minuten ongestuurde data blijft liggen tot de
     *    volgende sensor toevallig weer verbindt. `NonCancellable`: deze coroutine wordt op dat
     *    moment zelf al geannuleerd (ouder-`connectionJob` stopt), een gewone suspend-aanroep zou
     *    meteen een CancellationException krijgen vóór er iets verstuurd is.
     *
     * Kind-coroutine van [runtime]'s eigen connectionJob, net als [aapsForwardLoopForLibre3] —
     * stopt dus vanzelf (op de laatste flush hierboven na) zodra deze slot herstart/stopt/van
     * sensortype wisselt.
     */
    private suspend fun libreViewUploadLoopForLibre3(slot: SensorSlot) {
        DiagnosticFileLogger.log("LibreView-upload-lus (slot=$slot): gestart")
        Libre3LibreViewUploader.onLoopStarted(this@BleConnectionService, slot)
        try {
            runCatching { Libre3LibreViewUploader.attemptBatchUpload(this@BleConnectionService, slot) }
            while (true) {
                val deferred = Libre3LibreViewUploadAlarm.schedule(this@BleConnectionService, slot, LIBREVIEW_UPLOAD_INTERVAL_MS)
                try {
                    withTimeoutOrNull(LIBREVIEW_UPLOAD_INTERVAL_MS + 30_000L) { deferred.await() }
                } finally {
                    Libre3LibreViewUploadAlarm.cancel(this@BleConnectionService, slot)
                }
                runCatching { Libre3LibreViewUploader.attemptBatchUpload(this@BleConnectionService, slot) }
            }
        } finally {
            Libre3LibreViewUploader.onLoopStopped(slot)
            withContext(NonCancellable) {
                withTimeoutOrNull(20_000L) {
                    runCatching { Libre3LibreViewUploader.attemptBatchUpload(this@BleConnectionService, slot) }
                }
            }
            DiagnosticFileLogger.log("LibreView-upload-lus (slot=$slot): gestopt (laatste flush geprobeerd)")
        }
    }

    private suspend fun applySmoothingIfEnabled(
        reading: GlucoseReading,
        smoother: KalmanSmoother,
        libre3Filter: Libre3Filter,
        slot: SensorSlot,
        sensorType: SensorType
    ): GlucoseReading {
        // RONDE 260 (TEST) — the Juggluco (Libre 3) test sensor has its own filter (Libre3Filter) with
        // its own switch in Settings. It does not use the Kalman filter below: 1-minute data needs a
        // different filter than the 5-minute Kalman settings. The raw value stays in rawSensorMgdl, so
        // the chart and the status screen show raw and filtered side by side.
        if (sensorType == SensorType.JUGGLUCO_LIBRE3) {
            if (!settings.isLibre3FilterEnabledOnce()) return reading
            // RONDE 283 (op verzoek: "ipv de schuiven een 3 knoppen systeem met weak/medium/
            // strong" + "een eigen inloop en uitloop filter instelbaar") — de knop levert de
            // basis-alpha/lead/max-lead (Libre3FilterStrength), de inloop-/uitloop-demping
            // hieronder trekt alpha/lead daar vandaan GELEIDELIJK (lerp, geen harde stap, zie
            // CLAUDE.md's "gradual transitions"-regel) naar een zwaar gedempte stand toe, net als
            // het algemene inloop-/uitloopfilter dat met de Kalman-sterkte doet — alleen werkt dit
            // hier op de Libre3-eigen alpha/lead i.p.v. op KalmanSmoother's Q. Libre3 gebruikt
            // bewust NOOIT de algemene SMOOTHING_BREAK_IN/OUT_FILTER_*-instellingen (zie de
            // vroege return hierboven/hieronder in deze functie) — eigen instellingen op de FSL3-
            // kaart zelf, zie Libre3SettingsCard.kt.
            val strength = settings.getLibre3FilterStrengthOnce()
            val dampFactor = maxOf(
                computeLibre3BreakInDecayFactor(reading.timestampMs, slot),
                computeLibre3BreakOutDecayFactor(reading.timestampMs, slot)
            ).coerceIn(0.0, 1.0)
            // Zwaarst gedempte stand tijdens volle inloop/uitloop: lage alpha (veel gladstrijken),
            // geen lead (geen vooruitschuiven) — dezelfde richting als Libre3FilterStrength.STRONG,
            // maar met een nog lagere vloer zodat er ook vanuit WEAK/MEDIUM echt iets te merken is.
            val dampedAlpha = lerp(strength.alpha, 0.05, dampFactor)
            val dampedLead = lerp(strength.leadMinutes, 0.0, dampFactor)
            val out = libre3Filter.filter(
                rawMgdl = reading.glucoseMgdl,
                timestampMs = reading.timestampMs,
                alpha = dampedAlpha,
                leadMinutes = dampedLead,
                maxLeadMgdl = strength.maxLeadMgdl
            )
            return reading.copy(glucoseMgdl = out.glucoseMgdl)
        }
        if (!settings.isSmoothingEnabled()) return reading
        val breakInDecayFactor = computeBreakInDecayFactor(reading.timestampMs, slot, sensorType)
        val breakOutDecayFactor = computeBreakOutDecayFactor(reading.timestampMs, slot, sensorType)
        val strength = settings.getSmoothingStrengthOnce()
        val output = smoother.smooth(reading.glucoseMgdl, reading.timestampMs, breakInDecayFactor, breakOutDecayFactor, strength)
        // RONDE 239 — zodat achteraf te zien is wat de ruispoort deed (alleen tijdens inloop/uitloop).
        if (breakInDecayFactor > 0.01 || breakOutDecayFactor > 0.01) {
            DiagnosticFileLogger.log(
                "Smoothing slot=$slot ruw=${"%.0f".format(reading.glucoseMgdl)} gefilterd=${"%.1f".format(output.glucoseMgdl)} " +
                    "ruis=${"%.1f".format(output.noiseMgdl)} poort=${"%.2f".format(output.noiseGate)} " +
                    "inloop=${"%.2f".format(breakInDecayFactor)} uitloop=${"%.2f".format(breakOutDecayFactor)} (RONDE 239)"
            )
        }
        return reading.copy(glucoseMgdl = output.glucoseMgdl)
    }

    /**
     * 16/08/2026 (editor, RONDE 111) — berekent de sterkte (0..1) van
     * KalmanSmoother.kt's inloop-demping op dit moment, voor deze slot.
     * `0.0` (geen extra demping) als de instelling uitstaat of de duur op 0
     * staat. Gebruikt bij voorkeur de sensortype-specifieke, al bestaande
     * "sessie gestart op"-tijdstippen (CareSens Air/Dexcom G6 — die worden
     * daadwerkelijk opnieuw gezet bij elke NIEUWE fysieke sensor, zie hun
     * eigen aanroepsites in CareSensAirDriver.kt/DexcomG6Driver.kt), met
     * [AppSettings.getOrInitSensorStartedAtMs] als vangnet voor sensortypes
     * zonder eigen sessie-tracking (de simulator) — die generieke sleutel
     * wordt alleen bij een sensor-TYPE-wissel gewist (zie
     * `setSelectedSensor()`'s kdoc), dus voor eenzelfde type is 'ie voor dit
     * doel minder precies, vandaar de voorkeur voor de type-specifieke
     * waarde waar die bestaat.
     *
     * 22/08/2026 (editor, RONDE 122) — deze voorkeursvolgorde is nu
     * gecentraliseerd in AppSettings.effectiveSensorSessionStartedAtMs()
     * (ook gebruikt door applyCalibrationIfEnabled() hierboven, zie die
     * functie's Ronde-122-kdoc voor de aanleiding) — deze functie roept 'm
     * nu aan i.p.v. de logica hier zelf te dupliceren.
     */
    private suspend fun computeBreakInDecayFactor(nowMs: Long, slot: SensorSlot, sensorType: SensorType): Double {
        if (!settings.isBreakInFilterEnabledOnce()) return 0.0
        val durationHours = settings.getBreakInFilterDurationHoursOnce()
        if (durationHours <= 0.0) return 0.0

        val startedAtMs = settings.effectiveSensorSessionStartedAtMs(slot, sensorType)

        val hoursSinceStart = (nowMs - startedAtMs) / 3_600_000.0
        if (hoursSinceStart < 0.0) return 1.0 // klok-scheefstand: veiligst aannemen dat de sensor net gestart is.

        val tau = durationHours / 5.0 // zie KalmanSmoother.kt's klasse-kdoc: na "duur" nog ~0,7% over.
        return exp(-hoursSinceStart / tau).coerceIn(0.0, 1.0)
    }

    /**
     * 24/08/2026 (editor, RONDE 125, op verzoek voor een breakout-filter dat
     * eigenlijk precies omgekeerd werkt t.o.v. de breakin-filter — na
     * CareSens Air-meldingen dat sensoren de laatste dagen van hun looptijd
     * weer instabiel worden) — spiegelbeeld van [computeBreakInDecayFactor]
     * hierboven: in plaats van uren SINDS de start telt deze functie uren
     * TOT een geschat EINDE van de sensor-looptijd, met dezelfde
     * exponentiële opbouw (τ = duur/5) maar dan aflopend naar het einde toe
     * i.p.v. aflopend vanaf het begin.
     *
     * De geschatte einddatum is bewust per sensortype anders bepaald, omdat
     * er geen universeel betrouwbare bron voor "hoeveel dagen gaat deze
     * sensor nog mee" bestaat:
     * - CareSens Air: vaste 15 dagen na sessiestart — zelfde constante als
     *   CareSensAirStatusScreen.kt's "End (est.)"-veld, voor consistentie
     *   tussen wat de gebruiker ziet en wat hier gebruikt wordt.
     * - Dexcom G6, Original-transmitter (fromTypicalSensorDays() == ORIGINAL
     *   of nog onbekend maar wél een typicalSensorDays-waarde): gebruikt de
     *   door de transmitter zelf gerapporteerde `typicalSensorDays` — voor
     *   deze hardware is dat getal betrouwbaar (stock G6 rapporteert
     *   consistent 10).
     * - Dexcom G6, Anubis-transmitter: het transmitter-gerapporteerde getal
     *   is voor DEZE hardware juist NIET te vertrouwen (kan tot 60 dagen
     *   melden, zie DexcomG6TransmitterType's kdoc) — gebruikt in plaats
     *   daarvan [AppSettings.dexcomG6ExpectedLifespanDays], een per-slot,
     *   door de gebruiker zelf ingestelde verwachting (default 14 dagen).
     * - Overige sensortypes (G7/ONE+, simulator): bewust nog buiten scope
     *   dit ronde (deze ronde expliciet beperkt tot CareSens Air + G6),
     *   geeft 0.0 terug (geen uitloop-demping) tot dat later uitgebreid
     *   wordt.
     *
     * Als het typicalSensorDays-getal voor een G6 nog helemaal niet bekend
     * is (nog geen VersionRequest2-antwoord binnengekomen), kan er nog geen
     * zinnige einddatum bepaald worden — geeft dan ook 0.0 terug i.p.v. te
     * gokken.
     */
    private suspend fun computeBreakOutDecayFactor(nowMs: Long, slot: SensorSlot, sensorType: SensorType): Double {
        if (!settings.isBreakOutFilterEnabledOnce()) return 0.0
        val durationHours = settings.getBreakOutFilterDurationHoursOnce()
        if (durationHours <= 0.0) return 0.0

        val startedAtMs = settings.effectiveSensorSessionStartedAtMs(slot, sensorType)
        val expectedLifespanDays: Double = when (sensorType) {
            SensorType.CARESENS_AIR -> 15.0
            SensorType.DEXCOM_G6 -> {
                val typicalSensorDays = settings.getDexcomG6TypicalSensorDaysOnce(slot) ?: return 0.0
                when (DexcomG6TransmitterType.fromTypicalSensorDays(typicalSensorDays)) {
                    DexcomG6TransmitterType.ANUBIS -> settings.getDexcomG6ExpectedLifespanDaysOnce(slot).toDouble()
                    else -> typicalSensorDays.toDouble()
                }
            }
            else -> return 0.0 // RONDE 125: G7/ONE+ en simulator bewust nog buiten scope.
        }
        val endAtMs = startedAtMs + (expectedLifespanDays * 24.0 * 3_600_000.0).toLong()

        val hoursUntilEnd = (endAtMs - nowMs) / 3_600_000.0
        if (hoursUntilEnd <= 0.0) return 1.0 // op of voorbij het geschatte einde: veiligst volle demping aannemen.

        val tau = durationHours / 5.0
        return exp(-hoursUntilEnd / tau).coerceIn(0.0, 1.0)
    }

    /** RONDE 283 — lineaire interpolatie, [a] bij t=0 naar [b] bij t=1. Gebruikt om alpha/lead
     *  GELEIDELIJK (geen harde stap) naar de gedempte stand te trekken tijdens Libre3's eigen
     *  inloop-/uitloopfilter, zie [applySmoothingIfEnabled]. */
    private fun lerp(a: Double, b: Double, t: Double): Double = a + (b - a) * t

    /**
     * RONDE 283 — Libre3's EIGEN inloopdemping (los van [computeBreakInDecayFactor] hierboven, dat
     * nooit voor Libre3 aangeroepen wordt). Zelfde exponentiële opbouw/afbouw (τ = duur/5) als het
     * algemene filter, maar met de eigen LIBRE3_FILTER_BREAK_IN_*-instellingen van de FSL3-kaart
     * (Libre3SettingsCard.kt) en [AppSettings.effectiveSensorSessionStartedAtMs] (kent Libre3's
     * eigen sensorStartedAtMs al, zie die functie's `when`).
     */
    private suspend fun computeLibre3BreakInDecayFactor(nowMs: Long, slot: SensorSlot): Double {
        if (!settings.isLibre3BreakInFilterEnabledOnce()) return 0.0
        val durationHours = settings.getLibre3BreakInFilterDurationHoursOnce()
        if (durationHours <= 0.0) return 0.0

        val startedAtMs = settings.effectiveSensorSessionStartedAtMs(slot, SensorType.JUGGLUCO_LIBRE3)
        val hoursSinceStart = (nowMs - startedAtMs) / 3_600_000.0
        if (hoursSinceStart < 0.0) return 1.0 // klok-scheefstand: veiligst aannemen dat de sensor net gestart is.

        val tau = durationHours / 5.0
        return exp(-hoursSinceStart / tau).coerceIn(0.0, 1.0)
    }

    /**
     * RONDE 283 — spiegelbeeld van [computeLibre3BreakInDecayFactor] hierboven, met de eigen
     * LIBRE3_FILTER_BREAK_OUT_*-instellingen. Anders dan [computeBreakOutDecayFactor] (dat voor
     * CareSens Air/G6 met een SCHATTING van het einde moet werken) kent Libre3 het echte einde van
     * de looptijd al exact uit de NFC-activering (`Libre3State.officialEndMs`, zie
     * Libre3Activation.kt/Libre3StatusScreen.kt's performActivation()) — gebruikt die waarde als
     * ze er is, en valt alleen terug op een schatting (14 dagen vanaf sensorStartMs) voor een
     * sensor die vóór RONDE 263 geactiveerd is en dus nog geen officialEndMs heeft opgeslagen.
     */
    private suspend fun computeLibre3BreakOutDecayFactor(nowMs: Long, slot: SensorSlot): Double {
        if (!settings.isLibre3BreakOutFilterEnabledOnce()) return 0.0
        val durationHours = settings.getLibre3BreakOutFilterDurationHoursOnce()
        if (durationHours <= 0.0) return 0.0

        val state = Libre3StateStore.load(this, slot) ?: return 0.0
        val fourteenDaysMs = 14L * 24 * 3_600_000L
        val endAtMs = state.officialEndMs ?: (state.sensorStartMs + fourteenDaysMs)

        val hoursUntilEnd = (endAtMs - nowMs) / 3_600_000.0
        if (hoursUntilEnd <= 0.0) return 1.0 // op of voorbij het (geschatte) einde: veiligst volle demping aannemen.

        val tau = durationHours / 5.0
        return exp(-hoursUntilEnd / tau).coerceIn(0.0, 1.0)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 06/08/2026 (editor, RONDE 53, na live-melding met een screenshot dat
     * het beter zou zijn als de notificatie de laatste Bg-waarde vermeldt
     * in plaats van "nu verbinden") — de notificatietekst toonde voorheen
     * ALTIJD de kale verbindingsstatus ([describe]), ook lang nadat de
     * sensor allang verbonden was en gewoon metingen binnenkwamen — voor
     * een langdurig draaiende achtergrondservice is dat minder nuttig dan
     * gewoon de laatste BG-waarde kunnen aflezen zonder de app te hoeven
     * openen.
     *
     * 10/08/2026 (editor, RONDE 79 — 2-sensoren-architectuur) — was één
     * enkele statustekst voor "de" verbinding; nu een samenvatting van BEIDE
     * slots (zie slotStatusText() hieronder), gescheiden door " · ".
     * Een slot zonder gekozen sensortype wordt gewoon weggelaten (geen
     * "Slot B: niets gekozen"-ruis) — als GEEN van beide iets gekozen heeft,
     * valt terug op de oorspronkelijke "geen sensor gekozen"-tekst.
     */
    // RONDE 224 — laatst bekende AAPS-zendende slot, voor de melding.
    @Volatile private var notificationAapsSlot: SensorSlot? = null

    private fun refreshNotification() {
        val parts = SensorSlot.entries.mapNotNull { slot -> slotStatusText(slot) }
        val text = if (parts.isEmpty()) {
            "No sensor chosen — open the app to choose one."
        } else {
            parts.joinToString("  ·  ")
        }
        updateNotification(text)
    }

    /** 10/08/2026 (editor, RONDE 79) — zie refreshNotification()'s kdoc.
     *  `null` als deze slot nog geen sensortype gekozen heeft — die slot
     *  wordt dan simpelweg niet in de notificatie getoond. */
    private fun slotStatusText(slot: SensorSlot): String? {
        val runtime = slotRuntimes.getValue(slot)
        val type = runtime.configuredSensorType ?: return null
        val readingText = runtime.latestReadingNotificationText
        val body = if (runtime.lastConnectionState is ConnectionState.Connected && readingText != null) {
            readingText
        } else {
            describe(runtime.lastConnectionState)
        }
        return "${type.displayName}: $body"
    }

    // 06/08/2026 (editor, RONDE 53) — deze en de twee stukken tekst in
    // createNotificationChannel() hieronder stonden nog in het Nederlands,
    // een gemiste plek bij ronde 88's "vertaal alle gebruikers-zichtbare
    // tekst naar het Engels" (notificatietekst zat kennelijk niet in die
    // sweep, want die staat niet in een Composable maar in een gewone
    // Kotlin-string in deze Service-klasse) — nu ook naar het Engels, voor
    // consistentie met de rest van de app.
    private fun describe(state: ConnectionState): String = when (state) {
        is ConnectionState.Disconnected -> "Not connected"
        is ConnectionState.Scanning -> "Searching for sensor…"
        is ConnectionState.Connecting -> "Connecting to ${state.deviceAddress}…"
        is ConnectionState.Connected -> "Connected (${state.deviceName ?: state.deviceAddress})"
        is ConnectionState.Error -> "Error: ${state.message}"
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // 05/10/2026 (editor, RONDE 214b, live-melding: "ik zie op het
            // lock screen niks") — een IMPORTANCE_LOW-melding geldt voor
            // Android als "stil" en wordt op het lock screen standaard
            // verborgen (Instellingen > Meldingen > Meldingen op
            // vergrendelscherm > "Stille meldingen"). De belangrijkheid van
            // een bestaand kanaal kan na aanmaak niet meer door de app
            // gewijzigd worden, dus een NIEUW kanaal (id _v2) met
            // IMPORTANCE_DEFAULT; geluid en trilling expliciet uit, zodat
            // het toch onopvallend blijft. Het oude kanaal wordt verwijderd.
            val manager = getSystemService(NotificationManager::class.java)
            runCatching { manager.deleteNotificationChannel("fclglucolink_ble_status") }
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Sensor connection",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Status of the active CGM sensor connection(s)"
                // 05/10/2026 (editor, RONDE 214) — zie buildNotification().
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
            // 08/09/2026 (editor, RONDE 171) — apart, hogere-belangrijkheid
            // kanaal voor de nieuwe update-melding hieronder: bewust NIET
            // hetzelfde IMPORTANCE_LOW-kanaal als de permanente BLE-status
            // hierboven (die is expres stil/onopvallend) — een "er staat een
            // nieuwe versie klaar"-melding mag wél normaal in de
            // meldingenbalk verschijnen, en moet (in tegenstelling tot de
            // permanente statusmelding) ook gewoon wegveegbaar zijn.
            val updateChannel = NotificationChannel(
                UPDATE_CHANNEL_ID,
                "App updates",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Lets you know when a newer FCLGlucoLink version is ready to install"
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(updateChannel)
        }
    }

    /**
     * 08/09/2026 (editor, RONDE 171) — zie de kdoc bij de periodieke
     * update-check-lus in onCreate(): alleen aangeroepen wanneer die lus
     * een ECHT nieuwe (nog niet eerder gemelde) versionCode vindt. Simpele,
     * wegveegbare melding (`setAutoCancel(true)`, GEEN `setOngoing(true)`)
     * die de app opent — zelfde open-de-app-patroon als [buildNotification]
     * hierboven; een gerichte deep-link rechtstreeks naar het About-scherm
     * bestaat nog niet, dus opent dit gewoon de app (van waaruit About via
     * het bestaande menu bereikbaar is).
     */
    /**
     * Als er al ruim 15 min geen meting is en de driver niet verbonden is:
     * kijk lokaal of een andere app de sensor kan kapen (zie
     * CompetingAppDetector). Hoogstens elke 10 min; pas na 2 opeenvolgende
     * verdachte controles komt er een melding (hoogstens 1x per 6 uur).
     */
    private suspend fun checkCompetingApps(slot: SensorSlot, runtime: SlotRuntime, state: ConnectionState) {
        val type = runtime.activeSensorType ?: return
        if (type != SensorType.CARESENS_AIR && type != SensorType.DEXCOM_G6 && type != SensorType.DEXCOM_G7) return
        val now = System.currentTimeMillis()
        val lastSignOfLife = if (runtime.latestReadingAtMs > 0L) runtime.latestReadingAtMs else runtime.sessionStartedAtMs
        if (now - lastSignOfLife < COMPETING_STALE_MS) {
            runtime.competingHits = 0
            return
        }
        if (now - runtime.lastCompetingCheckMs < COMPETING_CHECK_INTERVAL_MS) return
        runtime.lastCompetingCheckMs = now
        val ownConnected = state is ConnectionState.Connected || state is ConnectionState.Connecting
        val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            CompetingAppDetector.check(this@BleConnectionService, runtime.activeDeviceAddress, ownConnected)
        }
        CompetingAppDetector.logResult("slot ${slot.name}", result)
        if (!result.suspicious) {
            runtime.competingHits = 0
            return
        }
        runtime.competingHits++
        if (runtime.competingHits < 2 || now - runtime.lastCompetingNotifyMs < COMPETING_NOTIFY_INTERVAL_MS) return
        runtime.lastCompetingNotifyMs = now
        val nl = runCatching { settings.getAppLanguageOnce() == com.fclglucolink.app.ui.AppLanguage.DUTCH }.getOrDefault(false)
        val apps = result.installedApps.joinToString(", ")
        val title = if (nl) "Sensorverbinding verstoord" else "Sensor connection disturbed"
        val text = when {
            result.sensorHeldByOther && apps.isNotEmpty() ->
                if (nl) "De sensor is verbonden met een andere app. Op deze telefoon staat ook: $apps. Sluit of verwijder die app."
                else "The sensor is connected to another app. Also installed: $apps. Close or remove that app."
            result.sensorHeldByOther ->
                if (nl) "De sensor lijkt verbonden met een andere app op deze telefoon. Sluit die app."
                else "The sensor seems connected to another app on this phone. Close that app."
            else ->
                if (nl) "Geen meting meer. Op deze telefoon staat ook: $apps. Zo'n app kan de sensorverbinding afpakken; sluit of verwijder die."
                else "No readings. Also installed: $apps. Such an app can take over the sensor connection; close or remove it."
        }
        val openAppIntent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, UPDATE_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentIntent(openAppIntent)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(COMPETING_NOTIFICATION_ID + slot.ordinal, notification)
    }

    private fun notifyUpdateAvailable(fileName: String) {
        val openAppIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, UPDATE_CHANNEL_ID)
            .setContentTitle("FCLGlucoLink update available")
            .setContentText("$fileName is ready — open the app to install.")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentIntent(openAppIntent)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(UPDATE_NOTIFICATION_ID, notification)
    }

    /** 05/10/2026 (editor, RONDE 214) — trendpijl uit mg/dL per minuut
     *  (zelfde eenheid als xDrip's slope). */
    private fun trendArrow(slopeMgdlPerMin: Float): String = when {
        slopeMgdlPerMin >= 2f -> "⇈"
        slopeMgdlPerMin >= 1f -> "↑"
        slopeMgdlPerMin >= 0.5f -> "↗"
        slopeMgdlPerMin > -0.5f -> "→"
        slopeMgdlPerMin > -1f -> "↘"
        slopeMgdlPerMin > -2f -> "↓"
        else -> "⇊"
    }

    private fun buildNotification(text: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        // RONDE 228 — de nieuwste meting van beide slots bepaalt titel (BG + pijl) en chip (alleen
        // BG). Een promoted ongoing melding heeft een titel nodig.
        // RONDE 224 — de AAPS-zendende slot gaat voor: zijn waarde staat groot bovenaan, ook als
        // de andere sensor een nieuwere meting heeft. Alleen als de AAPS-sensor (bijna) 15 minuten
        // niets heeft gemeten valt de melding terug op de nieuwste meting van beide.
        val nowMsForNotification = System.currentTimeMillis()
        val aapsRuntime = notificationAapsSlot?.let { slotRuntimes[it] }
            ?.takeIf { it.latestChipText != null && nowMsForNotification - it.latestReadingAtMs < 15 * 60_000L }
        val newest = aapsRuntime ?: slotRuntimes.values
            .filter { it.latestChipText != null && it.lastConnectionState is ConnectionState.Connected }
            .maxByOrNull { it.latestReadingAtMs }
        val chipText = newest?.latestChipText
        // RONDE 236 — indeling: één sensor met BG: regel 1 = "BG pijl", regel 2 = "delta · x min".
        // Twee sensoren met BG: per sensor één regel "naam: BG pijl delta · x min".
        // Sensoren zonder BG (verbinding kwijt e.d.) komen als status op de tweede regel.
        val withBg = SensorSlot.entries
            .map { slotRuntimes.getValue(it) }
            .filter { it.latestBgArrowText != null && (it.lastConnectionState is ConnectionState.Connected || it === aapsRuntime) }
            .sortedWith(compareByDescending<SlotRuntime> { it === aapsRuntime }.thenByDescending { it.latestReadingAtMs })
        fun ageText(r: SlotRuntime): String {
            val min = ((System.currentTimeMillis() - r.latestReadingAtMs) / 60_000L).coerceAtLeast(0)
            return "$min min"
        }
        fun lineFor(r: SlotRuntime, withName: Boolean): String {
            val name = if (withName) (r.configuredSensorType?.displayName?.let { "$it: " } ?: "") else ""
            return name + r.latestBgArrowText + (r.latestDeltaText?.let { " $it" } ?: "") + " · " + ageText(r)
        }
        val titleText: String
        val bodyText: String?
        if (newest != null && withBg.size >= 2) {
            titleText = lineFor(withBg[0], true)
            bodyText = withBg.drop(1).joinToString("\n") { lineFor(it, true) }
        } else if (newest != null) {
            titleText = newest.latestBgArrowText ?: newest.latestTitleText ?: "FCLGlucoLink"
            val second = (listOfNotNull(newest.latestDeltaText) + ageText(newest)).joinToString(" · ")
            val others = SensorSlot.entries
                .filter { slotRuntimes.getValue(it) !== newest }
                .mapNotNull { slotStatusText(it) }
            bodyText = (listOf(second) + others).joinToString("  ·  ")
        } else {
            titleText = "FCLGlucoLink"
            bodyText = text
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(titleText)
            .setContentText(bodyText)
            .setSmallIcon(
                newest?.latestSmallIconBitmap?.let { IconCompat.createWithBitmap(it) }
                    ?: IconCompat.createWithResource(this, NOTIFICATION_ICON)
            )
            .setContentIntent(openAppIntent)
            .setLargeIcon(if (SHOW_CIRCLE_LARGE_ICON) newest?.latestCircleBitmap else null)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            // 05/10/2026 (editor, RONDE 214, op verzoek) — BG-waarde ook op
            // het lock screen: PUBLIC toont de volledige tekst i.p.v. de
            // standaard "inhoud verborgen" (zie ook het kanaal hieronder).
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
        applySamsungLiveUpdate(builder, titleText, bodyText, newest?.latestSmallIconBitmap)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            builder.setRequestPromotedOngoing(true)
        }
        var notification = builder.build()
        // setShortCriticalText bestaat als platform-API (API 36) op Notification.Builder; via
        // recoverBuilder() blijven alle andere velden/extras behouden.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA && !chipText.isNullOrBlank()) {
            notification = runCatching {
                val recovered = Notification.Builder.recoverBuilder(this, notification)
                    .setShortCriticalText(chipText)
                // RONDE 233 — Android 17+ (API 37): grote BG-waarde rechts via MetricStyle, zoals AAPS.
                if (Build.VERSION.SDK_INT >= 37) applyMetricStyleReflective(recovered, newest?.latestBgValue, newest?.latestBgIsMgdl == true, bodyText ?: titleText)
                recovered.build()
            }.onFailure {
                DiagnosticFileLogger.log("Notificatie: promoted/chip-opbouw mislukt: ${it.message}")
            }.getOrDefault(notification)
        }
        return notification
    }

    /**
     * RONDE 233 — AAPS gebruikt `NotificationCompat.MetricStyle` (androidx.core 1.19, compileSdk 37) voor de
     * grote BG rechts in de melding (Android 17). Die compileSdk/core hebben we hier (nog) niet; daarom
     * hetzelfde via het platform-type `android.app.Notification.MetricStyle`, per reflectie (API 37).
     * Mislukt het (andere klassenamen/handtekeningen), dan wordt dat gelogd en blijft de melding gewoon staan.
     */
    private fun applyMetricStyleReflective(builder: Notification.Builder, value: Double?, isMgdl: Boolean, label: String?) {
        if (value == null) return
        try {
            val metricCls = Class.forName("android.app.Notification\$Metric")
            val valueCls = Class.forName(if (isMgdl) "android.app.Notification\$Metric\$FixedInt" else "android.app.Notification\$Metric\$FixedFloat")
            val styleCls = Class.forName("android.app.Notification\$MetricStyle")
            val number: Any = if (isMgdl) value.toInt() else value.toFloat()
            val metricValue = newInstanceLoose(valueCls, number, null)
            val metric = newInstanceLoose(metricCls, metricValue, label)
            val style = styleCls.getConstructor().newInstance()
            styleCls.methods.first { it.name == "addMetric" && it.parameterCount == 1 }.invoke(style, metric)
            styleCls.methods.first { it.name == "setCriticalMetric" && it.parameterCount == 1 }.invoke(style, 0)
            builder.setStyle(style as Notification.Style)
        } catch (e: Throwable) {
            val cause = (e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e
            DiagnosticFileLogger.log("Notificatie: MetricStyle (reflectie) niet gelukt: ${cause.javaClass.simpleName}: ${cause.message}")
            // RONDE 234 — Uitleg voor de ontwikkelaar: welke constructors/methodes heeft het platform echt?
            for (name in listOf("Metric", "Metric\$FixedInt", "Metric\$FixedFloat", "Metric\$MetricValue", "MetricStyle")) {
                runCatching {
                    val c = Class.forName("android.app.Notification\$" + name)
                    DiagnosticFileLogger.log("Notificatie: API ${c.name} ctors=" + c.constructors.joinToString { k -> k.parameterTypes.joinToString(",", "(", ")") { it.simpleName } } +
                        " methods=" + c.declaredMethods.filter { java.lang.reflect.Modifier.isPublic(it.modifiers) }.joinToString { it.name + it.parameterTypes.joinToString(",", "(", ")") { t -> t.simpleName } })
                }.onFailure { DiagnosticFileLogger.log("Notificatie: API $name niet gevonden: ${it.javaClass.simpleName}") }
            }
        }
    }

    private fun newInstanceLoose(cls: Class<*>, vararg args: Any?): Any {
        val prim = mapOf<Class<*>, Class<*>>(
            Int::class.javaPrimitiveType!! to Int::class.javaObjectType,
            Float::class.javaPrimitiveType!! to Float::class.javaObjectType,
            Long::class.javaPrimitiveType!! to Long::class.javaObjectType,
            Double::class.javaPrimitiveType!! to Double::class.javaObjectType,
            Boolean::class.javaPrimitiveType!! to Boolean::class.javaObjectType
        )
        for (c in cls.constructors) {
            if (c.parameterCount != args.size) continue
            val ok = c.parameterTypes.indices.all { i ->
                val p = c.parameterTypes[i].let { prim[it] ?: it }
                args[i] == null || p.isInstance(args[i])
            }
            if (ok) return c.newInstance(*args)
        }
        throw NoSuchMethodException("${cls.name}: geen constructor voor ${args.size} argumenten")
    }

    /**
     * RONDE 228 — Samsung One UI 7+ toont "Live-meldingen" en de lockscreen-Now Bar via eigen
     * `android.ongoingActivityNoti.*`-extras (niet via Android's standaard promoted notification)
     * plus de manifest-meta-data `com.samsung.android.support.ongoing_activity`. Letterlijk
     * dezelfde sleutels als AAPS (PersistentNotificationPlugin). One UI tekent de melding dan
     * alleen uit deze extras, dus ze moeten alles dragen wat titel/tekst ook dragen. Alleen op
     * Samsung; mislukt iets, dan blijft de gewone melding gewoon staan.
     */
    private fun applySamsungLiveUpdate(builder: NotificationCompat.Builder, primary: String, secondary: String?, chipBitmap: Bitmap?) {
        if (!Build.MANUFACTURER.equals("samsung", ignoreCase = true)) return
        runCatching {
            val extras = android.os.Bundle().apply {
                putInt("android.ongoingActivityNoti.style", 1)
                putString("android.ongoingActivityNoti.primaryInfo", primary)
                if (secondary != null) putString("android.ongoingActivityNoti.secondaryInfo", secondary)
                putString("android.ongoingActivityNoti.nowbarPrimaryInfo", primary)
                if (secondary != null) putString("android.ongoingActivityNoti.nowbarSecondaryInfo", secondary)
                putString("android.ongoingActivityNoti.chipExpandedText", primary)
                putParcelable(
                    "android.ongoingActivityNoti.chipIcon",
                    if (chipBitmap != null) Icon.createWithBitmap(chipBitmap)
                    else Icon.createWithResource(this@BleConnectionService, NOTIFICATION_ICON)
                )
            }
            builder.addExtras(extras)
        }
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    companion object {
        private const val CHANNEL_ID = "fclglucolink_ble_status_v2"
        private const val NOTIFICATION_ID = 1
        // RONDE 232 — met een groot pictogram toont de Pixel dat rechts in de melding; zonder
        // toont hij de korte chip-tekst (alleen de BG) groot op die plek, zoals bij AAPS.
        private const val SHOW_CIRCLE_LARGE_ICON = false
        private const val NOTIFICATION_ICON = android.R.drawable.ic_menu_compass
        // 08/09/2026 (editor, RONDE 171) — zie createNotificationChannel()/
        // notifyUpdateAvailable()'s kdoc. Aparte ID zodat deze melding nooit
        // de permanente BLE-statusmelding (NOTIFICATION_ID=1) overschrijft.
        private const val UPDATE_CHANNEL_ID = "fclglucolink_updates"
        private const val UPDATE_NOTIFICATION_ID = 2
        private const val COMPETING_NOTIFICATION_ID = 30
        private const val COMPETING_STALE_MS = 15 * 60 * 1000L
        private const val COMPETING_CHECK_INTERVAL_MS = 10 * 60 * 1000L
        private const val COMPETING_NOTIFY_INTERVAL_MS = 6 * 60 * 60 * 1000L

        // 04/09/2026 (editor, RONDE 165) — zie de update-check-lus in
        // onCreate() hierboven: 12 uur, niet vaker — dit is een "is er een
        // nieuwe APK klaargezet"-check, geen tijdkritisch signaal, dus
        // bewust ruim om onnodig netwerkverkeer te vermijden.
        private const val UPDATE_CHECK_INTERVAL_MS = 12 * 60 * 60 * 1000L

        // RONDE 264/291 — zie [libre3HandleFiveMinuteSnapshot]'s kdoc.
        /** Het epoch-uitgelijnde 5-minuten-blok waarop Libre3's AAPS-zending bucketet. */
        private const val AAPS_FORWARD_GRID_MS = 5 * 60_000L

        // RONDE 281 — zie [libreViewUploadLoopForLibre3]'s kdoc: 1 keer per uur i.p.v. elke
        // minuut, op verzoek na het batterijgesprek ("niet iedere minuut de telefoon belasten").
        private const val LIBREVIEW_UPLOAD_INTERVAL_MS = 60 * 60_000L
    }
}
