package com.fclglucolink.app.ui

import android.nfc.Tag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.fclglucolink.app.data.AppSettings
import com.fclglucolink.app.data.GlucoseReadingStore
import com.fclglucolink.app.logging.DiagnosticFileLogger
import com.fclglucolink.app.sensor.ConnectionState
import com.fclglucolink.app.sensor.SensorEndOfWearScheduler
import com.fclglucolink.app.sensor.SensorSlot
import com.fclglucolink.app.sensor.SensorType
import com.fclglucolink.app.sensor.ble.ConnectionStatusBridge
import com.fclglucolink.app.sensor.libre3.Libre3Activation
import com.fclglucolink.app.sensor.libre3.Libre3NfcBridge
import com.fclglucolink.app.sensor.libre3.Libre3NfcReader
import com.fclglucolink.app.sensor.libre3.Libre3SlotRestartBridge
import com.fclglucolink.app.sensor.libre3.Libre3State
import com.fclglucolink.app.sensor.libre3.Libre3StateStore
import com.fclglucolink.app.startBleConnectionService
import com.fclglucolink.app.update.LibreHulpInstaller
import com.fclglucolink.app.update.UpdateInstaller
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * RONDE 263 (TEST) — status screen for the FreeStyle Libre 3 test sensor, in the same style as
 * CareSensAirStatusScreen.kt/DexcomG7StatusScreen.kt: serial, start/end date and last connected,
 * reusing [SensorInfoBlock]. Only Back/Disconnect, like CareSensAirStatusScreen — there is no
 * pairing flow here (see SensorSelectionScreen.kt's own text for this sensor type).
 *
 * [Libre3State] lives in a plain JSON file, not a Flow, so this screen polls it every few seconds
 * while open — cheap (one small local file) and simple, good enough for a status screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Libre3StatusScreen(
    onBack: () -> Unit,
    onDisconnect: () -> Unit,
    slot: SensorSlot = SensorSlot.A
) {
    val context = LocalContext.current
    val settings = remember { AppSettings(context) }
    val store = remember { GlucoseReadingStore(context) }
    val latest by store.latestReading(slot = slot).collectAsState(initial = null)
    val connectionState by ConnectionStatusBridge.state(slot).collectAsState()
    val scope = rememberCoroutineScope()
    // RONDE 272 — naar boven gehaald (stond eerder ná de NFC-sectie): de activeringsflow
    // hieronder schrijft dit veld al, en Kotlin kan een lokale variabele niet gebruiken vóór
    // de tekstuele plek van z'n declaratie, ook niet vanuit een lambda die pas later uitvoert.
    var libreState by remember { mutableStateOf<Libre3State?>(null) }

    // RONDE 272 (Task A fase 1b) — een getikte NFC-tag komt via MainActivity's foreground-
    // dispatch binnen in Libre3NfcBridge: eerst het info-commando (lezen), en bij succes
    // meteen door naar de echte activering (0xA0/0xA8), als er al een LibreView-account
    // gekoppeld is (zie Libre3LibreViewLogin.kt/Libre3SettingsCard.kt — die koppeling moet
    // vooraf gebeurd zijn, zie de toelichting in de chat over waarom).
    var nfcResult by remember { mutableStateOf<Libre3NfcReader.ReadResult?>(null) }
    var activationOutcome by remember { mutableStateOf<Libre3Activation.ActivationResult?>(null) }
    var nfcScanning by remember { mutableStateOf(false) }
    // RONDE 272 (op verzoek: "mocht het zo zijn dat er op dat slot nog een sensor actief is en
    // waarden binnen krijgt en je scant toch per ongeluk een nieuwe sensor dan moet hij eerst
    // een melding geven") — tag + gelezen info vastgehouden zolang op een ja/nee van de
    // gebruiker gewacht wordt. Alleen de ECHTE activering (het schrijfcommando) wacht hierop;
    // het info-commando zelf is altijd al read-only, dus dat lezen zelf is risicoloos.
    var pendingActivation by remember { mutableStateOf<Pair<Tag, Libre3NfcReader.PatchInfo>?>(null) }
    // RONDE 274 (op verzoek: "er komt ook de melding boven in dat dit de oude is terwijl deze wel
    // de nieuwe is") — de "laatst bekende sensor"-banner hieronder is bedoeld voor het geval de
    // getoonde info ECHT van een vorige sensor kan zijn (scherm net geopend, nog niets verbonden).
    // Vlak na een geslaagde activering IN DEZE SCHERMSESSIE is dat niet zo onzeker: we weten zeker
    // dat de getoonde info bij de NET getikte sensor hoort, hij moet alleen nog verbinden. Deze
    // vlag onderscheidt die twee gevallen voor de bannertekst verderop.
    var justActivatedInThisSession by remember { mutableStateOf(false) }
    val nfcTag by Libre3NfcBridge.lastTag.collectAsState()
    val libreViewEnabled by settings.libre3LibreViewEnabled.collectAsState(initial = false)
    val libreViewAccountId by settings.libre3LibreViewAccountId.collectAsState(initial = null)

    suspend fun performActivation(tag: Tag, info: Libre3NfcReader.PatchInfo) {
        // RONDE 269/272 — LibreView-koppeling UIT (standaard): een lokaal verzonnen, eenmalig
        // gegenereerd fake-ID volstaat voor de NFC-activering zelf (zie Libre3SettingsCard.kt's
        // kdoc en dp_activation.hpp: de sensor controleert dat getal niet bij een server). AAN,
        // maar nog niet ingelogd: wel laten wachten op een echte koppeling, anders zou de sensor
        // straks aan het verkeerde (fake) account hangen terwijl de gebruiker net AAN heeft gezet
        // om wél naar LibreView te zenden.
        val accountId = if (libreViewEnabled) {
            libreViewAccountId
        } else {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                settings.getOrCreateLibre3FakeAccountIdOnce()
            }
        }
        if (accountId == null) {
            activationOutcome = Libre3Activation.ActivationResult.Failed(
                "LibreView-koppeling staat aan maar is nog niet ingelogd — log eerst in bij " +
                    "Instellingen voordat je een sensor activeert."
            )
            return
        }
        val outcome = kotlinx.coroutines.withTimeoutOrNull(20_000L) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                Libre3Activation.activate(tag, info, accountId)
            }
        } ?: Libre3Activation.ActivationResult.Failed("Timeout (20s) tijdens activering")
        activationOutcome = outcome
        if (outcome is Libre3Activation.ActivationResult.Success) {
            val newOfficialEndMs = outcome.activationTimeMs + info.wearDurationMinutes * 60_000L
            val newState = Libre3State(
                serial = info.serial,
                address = outcome.deviceAddress,
                sensorStartMs = outcome.activationTimeMs,
                pin = outcome.pin,
                // Nieuwe sensor: nog geen opgeslagen sleutel, de eerste BLE-verbinding doet de
                // volledige (certificaat-)handshake — zie Libre3State.kt's kdoc bij kAuth.
                kAuth = null,
                lastLifeCount = 0,
                lastHistoricLifeCount = 0,
                updatedAtMs = System.currentTimeMillis(),
                lastConnectedAtMs = null,
                officialEndMs = newOfficialEndMs,
                warmupMinutes = info.warmupMinutes
            )
            Libre3StateStore.save(context, slot, newState)
            // RONDE 278 (CRITIEKE BUGFIX, live-loganalyse: "geen deviceAddress bekend", blijvend
            // leeg ook na 1,5s herhaald proberen én een volledige app-herstart) — root cause:
            // `settings.deviceAddress(slot)` wordt alleen gezet op het moment dat "FreeStyle
            // Libre 3" voor het eerst als sensortype GEKOZEN wordt (FclGlucoLinkNavHost.kt), en
            // juist GEWIST door de "Disconnect"-knop (net als bij elk ander sensortype, zie die
            // kdoc). Een NFC-(her)activering zette dit tot nu toe nooit terug, dus na een
            // Disconnect kon de sensor via NFC prima opnieuw geactiveerd worden (het
            // activeringscommando zelf lukte steeds), maar ensureSlotConnected()'s eigen
            // `deviceAddress ?: return`-poort (BleConnectionService.kt) bleef voor altijd "nee"
            // zeggen — geen enkele hoeveelheid herhaald proberen kon dat oplossen, want de
            // waarde was ECHT leeg, niet kortstondig nog aan het laden. Idempotent: onschadelijk
            // als 'm al stond.
            settings.setDeviceAddress(slot, "juggluco")
            libreState = newState
            justActivatedInThisSession = true
            // RONDE 276 (bugfix, na live-loganalyse: "kun je naar de timing van de fsl kijken") —
            // zie AppSettings.kt's kdoc bij setLibre3SensorStartedAtMs(): zonder dit bleef
            // BleConnectionService's libre3LifeCountMinutes() voor altijd vergelijken met het
            // allereerste-ooit-activeringsmoment van dit slot, ook na een verse heractivering —
            // dat blokkeerde de 5-minuten-AAPS-poort soms uren/dagen. Net als CareSens Air's eigen
            // sensorStartedAtMs (CareSensAirDriver.kt), hier bij ELKE geslaagde activering gezet.
            settings.setLibre3SensorStartedAtMs(slot, outcome.activationTimeMs)
            // RONDE 272 (op verzoek: "als de vorige is gestopt dan moet hij ook gelijk
            // automatisch het slot resetten") — forceert een verse driver voor dit slot, zodat
            // een eventuele nog lopende verbinding met de OUDE sensor niet eindeloos een dood
            // adres blijft proberen. Zie Libre3SlotRestartBridge.kt's kdoc voor waarom dit niet
            // vanzelf gebeurt via de normale sensorType/adres-vergelijking.
            startBleConnectionService(context)
            Libre3SlotRestartBridge.requestRestart(slot)
            // RONDE 274 (op verzoek: "de echte einde melding die mag bij elke nieuwe sensor
            // activatie in de agenda komen", tot nu toe expliciet NOG niet aangeroepen voor Libre3
            // omdat fase 1b nog niet bestond, zie SensorEndOfWearScheduler.kt's kdoc) — de
            // draagtijd is hier, anders dan bij Dexcom/Accu-Chek, al bekend bij activering zelf
            // (patchInfo.wearDurationMinutes, door JugglucoNG's eigen NFC-uitlezing geleverd),
            // dus meteen plannen in plaats van pas later. RONDE 274 (op verzoek: "ik wil dat hij
            // in de agenda het serienummer van de sensor plaatst zodat ik dat altijd beschikbaar
            // heb") — serienummer in het label, komt zo vanzelf in zowel de titel als (via
            // CalendarEventHelper) de agenda terecht.
            SensorEndOfWearScheduler.scheduleIfNeeded(
                context, settings, slot, "FreeStyle Libre 3 (SN ${info.serial})", newOfficialEndMs
            )
        }
    }

    LaunchedEffect(nfcTag) {
        val tag = nfcTag ?: return@LaunchedEffect
        // RONDE 273 (CRITIEKE BUGFIX, live-melding "hij verbindt en activeert niet", na
        // toegevoegde logregels die zelfs niet verschenen) — root cause: `consume()` zette de
        // tag HIER AL op null, en omdat deze hele LaunchedEffect op `nfcTag` gesleuteld is,
        // annuleerde Compose de net gestarte coroutine zodra die wijziging doorkwam — midden in
        // de verwerking, VLAK NA het lezen (dat zelf kale, niet-annuleerbare NFC-aanroepen doet
        // en dus wel afmaakte), maar vóór de bevestigingscheck/activering. Een annulering gooit
        // een CancellationException die standaard niets logt, dus leek het of de code na
        // "gelukt" gewoon nooit draaide — in werkelijkheid werd 'm stopgezet. Nu pas consumeren
        // aan het EIND van de verwerking: de sleutel blijft tijdens het lezen/activeren
        // ongewijzigd, dus niets annuleert meer halverwege.
        nfcScanning = true
        activationOutcome = null
        // RONDE 266 (bugfix na live-test: dialoog bleef op "Aan het lezen…" hangen) — de
        // blokkerende NfcV-aanroepen zelf zijn niet cancel-baar vanuit hier, maar deze
        // withTimeoutOrNull zorgt er in elk geval voor dat het SCHERM na 20s weer reageert
        // i.p.v. voor altijd te blijven wachten op een coroutine die nooit teruggeeft.
        val readResult = kotlinx.coroutines.withTimeoutOrNull(20_000L) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                Libre3NfcReader.read(tag)
            }
        } ?: Libre3NfcReader.ReadResult.Failed(
            "Timeout (20s) — geen antwoord van de tag. Mogelijk viel de verbinding halverwege weg " +
                "(telefoon/sensor bewogen) of het leescommando klopt hier niet voor dit type tag."
        )
        nfcResult = readResult
        if (readResult is Libre3NfcReader.ReadResult.Success) {
            // RONDE 272 (op verzoek, zie kdoc bij pendingActivation hierboven) — een ANDER
            // serienummer dan de laatst bekende sensor, terwijl die oude nog daadwerkelijk
            // verbonden is (dus vermoedelijk nog waarden binnenkrijgt), is vermoedelijk een
            // ongeluk (verkeerde sensor getikt) — eerst bevestigen. Hetzelfde serienummer
            // (opnieuw koppelen van dezelfde sensor) of een oude sensor die al niet meer
            // verbonden is (afgelopen/losgekoppeld) gaat gewoon automatisch door, geen reden
            // om te vragen.
            val previousSerial = libreState?.serial
            val isDifferentSensor = previousSerial != null && previousSerial != readResult.info.serial
            val oldSensorStillRunning = connectionState is ConnectionState.Connected
            // RONDE 273 — expliciet gelogd (niet alleen afgeleid): hiermee is in het logbestand
            // precies te zien welke tak genomen wordt, in plaats van dat achteraf te moeten
            // raden uit het ONTBREKEN van "Libre3Activation:"-regels (zie live-melding "hij
            // verbindt en activeert niet", waar dit zonder deze regel niet te onderscheiden was
            // van een stilzwijgend wachtende bevestigingsvraag).
            DiagnosticFileLogger.log(
                "Libre3StatusScreen: NFC-tik verwerkt (previousSerial=$previousSerial " +
                    "newSerial=${readResult.info.serial} isDifferentSensor=$isDifferentSensor " +
                    "connectionState=$connectionState oldSensorStillRunning=$oldSensorStillRunning)"
            )
            // RONDE 274 (op verzoek: "moet er een melding komen of maakt het niet uit als iemand
            // een al geconnecteerde sensor nog een keer scant") — hetzelfde serienummer EN al
            // verbonden: een hernieuwde activering zou alleen een nieuwe PIN/sleutel-handshake
            // forceren (zie Libre3Activation.kt's kdoc bij kAuth=null) en zo de werkende
            // verbinding onnodig verbreken/herstarten, zonder enig voordeel. Alleen overslaan als
            // het ECHT dezelfde sensor is die NU al verbonden is — een niet-verbonden sensor
            // (afgelopen/losgekoppeld) moet gewoon door naar performActivation(), dat is het
            // "afgestoten sensor, opnieuw koppelen"-geval.
            val sameSensorAlreadyConnected = !isDifferentSensor && oldSensorStillRunning &&
                previousSerial == readResult.info.serial
            when {
                isDifferentSensor && oldSensorStillRunning -> pendingActivation = tag to readResult.info
                sameSensorAlreadyConnected -> {
                    // RONDE 274 — geen tr() hier: net als de bestaande Failed(...)-teksten verderop
                    // in performActivation() (niet-composable context), gewoon platte NL-tekst.
                    activationOutcome = Libre3Activation.ActivationResult.SkippedAlreadyConnected(
                        "Deze sensor is al verbonden en stuurt al waarden — geen nieuwe activering nodig."
                    )
                }
                else -> performActivation(tag, readResult.info)
            }
        }
        nfcScanning = false
        // RONDE 273 — zie de kdoc bovenaan dit blok: pas NU consumeren, niet aan het begin, zodat
        // de sleutel van deze LaunchedEffect tijdens het lezen/activeren ongewijzigd blijft.
        Libre3NfcBridge.consume()
    }

    // RONDE 263 — so this screen keeps noticing on its own when LibreHulp disappears (killed,
    // force-stopped, uninstalled) while the user is already looking at it, not just at the moment
    // of picking the Libre 3 in SensorSelectionScreen.kt (which only runs once, when choosing a
    // NEW sensor — never again once the Libre 3 is already the active one, which is the normal
    // day-to-day state this screen is opened in).
    var libreHulpInstalled by remember { mutableStateOf(LibreHulpInstaller.isInstalled(context)) }
    LaunchedEffect(Unit) {
        while (true) {
            libreState = runCatching { Libre3StateStore.load(context, slot) }.getOrNull()
            libreHulpInstalled = LibreHulpInstaller.isInstalled(context)
            delay(3_000L)
        }
    }

    // RONDE 274 (op verzoek: "hij geeft nu Connected, maar tijdens het opwarmen moet hij dat ook
    // tonen zodat de gebruiker weet waar hij aan toe is") — zie libre3WarmupStatusOverride()'s
    // kdoc verderop in dit bestand: dezelfde functie wordt ook door StatusScreen.kt's hoofdscherm-
    // kaartje gebruikt, zodat beide plekken altijd hetzelfde zeggen (net als dexcomG6StatusText()
    // dat al deed voor Dexcom G6). Herberekend bij elke recompositie die de bestaande 3s-poll-lus
    // hierboven al veroorzaakt (libreState/libreHulpInstalled), dus de aftelling loopt vanzelf
    // door zolang dit scherm open is.
    val warmupStatusOverrideText = libre3WarmupStatusOverride(connectionState, libreState, System.currentTimeMillis())
        ?.let { tr("Warming up ($it min remaining)", "Aan het opwarmen (nog $it min)") }

    var installBusy by remember { mutableStateOf(false) }
    var installError by remember { mutableStateOf<String?>(null) }
    val installScope = rememberCoroutineScope()
    val needsInstallPermissionMessage = tr(
        "Allow \"Install unknown apps\" for FCLGlucoLink first (Android settings), then try again.",
        "Zet eerst \"Onbekende apps installeren\" aan voor FCLGlucoLink (Android-instellingen), " +
            "probeer het dan opnieuw."
    )

    // RONDE 263 — the real end date (14 days for a Libre 3, 15 for a Libre 3 Plus) is something
    // only JugglucoNG can tell, from the NFC activation (see Libre3Export.java). It is carried
    // along in the export/import file as officialEndMs. Only a sensor exported before that field
    // existed falls back to an estimate — shown as a range, not a single date that could be a day
    // off (Abbott's own FAQ: 14 days Libre 3, 15 days Libre 3 Plus).
    // RONDE 263 — a local val, not `libreState?.xxx` repeated: `libreState` is a delegated
    // property (`by remember { mutableStateOf(...) }`), so Kotlin cannot smart-cast it even after
    // a null check (compileReleaseKotlin error "Smart cast ... impossible ... delegated property").
    val currentLibreState = libreState
    val officialEndMs = currentLibreState?.officialEndMs
    val sensorStartMs = currentLibreState?.sensorStartMs
    val fourteenDaysMs = 14L * 24 * 60 * 60 * 1000
    val fifteenDaysMs = 15L * 24 * 60 * 60 * 1000
    val endDateText = when {
        officialEndMs != null ->
            SimpleDateFormat("dd-MM HH:mm", Locale.getDefault()).format(Date(officialEndMs))
        sensorStartMs != null -> {
            val from = SimpleDateFormat("dd-MM", Locale.getDefault()).format(Date(sensorStartMs + fourteenDaysMs))
            val to = SimpleDateFormat("dd-MM", Locale.getDefault()).format(Date(sensorStartMs + fifteenDaysMs))
            "$from – $to (est.)"
        }
        else -> "—"
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("FreeStyle Libre 3") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // RONDE 266 (op melding: "ik zet de sensor op None en kies 'm weer, dan komt gelijk
            // het gevulde scherm met info uit de OUDE sensor terug — heel verwarrend, zie ook
            // Hieke's melding van gisteren over oude sensorgegevens die blijven terugkomen") —
            // Libre3State komt uit een bestand dat blijft bestaan (en legitiem weer gevuld kan
            // worden door JugglucoNG's export, zie Libre3State.kt's kdoc), dus het zomaar wissen
            // bij elke her-selectie zou net zo goed een ECHTE, nog geldige NFC-activering
            // weggooien. Fix: niet wissen, wél duidelijk LABELEN als "laatst bekend" zolang er nog
            // geen actieve verbinding is — pas zodra connectionState().Connected is, is het zeker
            // dat de getoonde info bij een sensor hoort die NU daadwerkelijk antwoordt.
            if (connectionState !is ConnectionState.Connected && libreState != null) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
                ) {
                    Text(
                        // RONDE 274 (op melding: "er komt ook de melding boven in dat dit de oude
                        // is terwijl deze wel de nieuwe is") — direct na een geslaagde activering
                        // in DEZE schermsessie weten we zeker dat de info hieronder bij de zojuist
                        // getikte sensor hoort; dan alleen zeggen dat de verbinding nog wordt
                        // opgezet, niet de twijfel-tekst over "mogelijk een oude sensor" die alleen
                        // van toepassing is als het scherm gewoon geopend is zonder nieuwe tik.
                        if (justActivatedInThisSession) {
                            tr(
                                "Sensor activated — connecting now. This can take up to a minute.",
                                "Sensor geactiveerd — bezig met verbinden. Dit kan tot een minuut duren."
                            )
                        } else {
                            tr(
                                "Not connected yet — the info below is the LAST KNOWN sensor, not necessarily the one now active.",
                                "Nog niet verbonden — de info hieronder is de LAATST BEKENDE sensor, niet per se de nu actieve."
                            )
                        },
                        modifier = Modifier.padding(12.dp),
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            SensorInfoBlock(
                selectedSensor = SensorType.JUGGLUCO_LIBRE3,
                connectionState = connectionState,
                latest = latest,
                endDateText = endDateText,
                serialNumber = libreState?.serial,
                sensorStartedAtMs = libreState?.sensorStartMs,
                lastConnectedAtMs = libreState?.lastConnectedAtMs,
                statusOverrideText = warmupStatusOverrideText
            )

            if (!libreHulpInstalled) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            tr(
                                "LibreHulp is missing (removed, or forced to stop) — the Libre 3 cannot connect without it.",
                                "LibreHulp ontbreekt (verwijderd, of gedwongen gestopt) — de Libre 3 kan zo niet verbinden."
                            ),
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Button(
                            enabled = !installBusy,
                            onClick = {
                                installBusy = true
                                installScope.launch {
                                    when (val result = LibreHulpInstaller.downloadAndLaunchInstall(context)) {
                                        is UpdateInstaller.InstallLaunchResult.Launched -> Unit
                                        is UpdateInstaller.InstallLaunchResult.NeedsInstallPermission ->
                                            installError = needsInstallPermissionMessage
                                        is UpdateInstaller.InstallLaunchResult.Failed ->
                                            installError = result.message
                                        is UpdateInstaller.InstallLaunchResult.DowngradeBlocked -> Unit // n.v.t. hier
                                    }
                                    installBusy = false
                                }
                            }
                        ) { Text(if (installBusy) tr("Downloading…", "Downloaden…") else tr("Download & install LibreHulp", "LibreHulp downloaden & installeren")) }
                    }
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text("Details", style = MaterialTheme.typography.titleMedium)
                    InfoRow("Address", libreState?.address ?: "—")
                    InfoRow("Life count", libreState?.lastLifeCount?.toString() ?: "—")
                    InfoRow("Historic life count", libreState?.lastHistoricLifeCount?.toString() ?: "—")
                    InfoRow(
                        "Key",
                        if (libreState == null) "—" else if (libreState?.kAuth != null) "stored" else "none (full handshake next connection)"
                    )
                    // RONDE 269/270/271 — gevraagd veld: wanneer komt de presoak-agendamelding
                    // (indien aan). De instelling zelf (LibreView-koppeling + presoak-kaart) staat
                    // sinds RONDE 271 niet meer hier maar op SettingsScreen.kt (op verzoek: "zowel
                    // de libre data en de presoak kaart moeten natuurlijk bij de algemene
                    // instellingen komen") — dit veld hier blijft puur ter informatie.
                    val nextReminderAtMsForRow by settings.nextPresoakReminderAtMs(slot).collectAsState(initial = null)
                    // RONDE 277 — presoakEnabled is app-breed geworden (zie AppSettings.kt's kdoc
                    // bij Keys.PRESOAK_ENABLED), dus hier zonder slot uitgelezen.
                    val presoakEnabledForRow by settings.presoakEnabled.collectAsState(initial = false)
                    if (presoakEnabledForRow) {
                        InfoRow(
                            tr("Presoak reminder", "Presoak-melding"),
                            nextReminderAtMsForRow?.let {
                                SimpleDateFormat("dd-MM-yyyy HH:mm", Locale.getDefault()).format(Date(it))
                            } ?: "—"
                        )
                    }
                }
            }

            // RONDE 272 (Task A fase 1b) — tap de sensor tegen de telefoon terwijl dit scherm
            // open is; MainActivity's foreground-dispatch vangt de tag op, geen aparte knop
            // nodig. Bij een nieuwe/niet-gekoppelde sensor volgt meteen de echte activering
            // (0xA0/0xA8), zie de LaunchedEffect hierboven.
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        tr(
                            "Tap a Libre 3 sensor against the phone to activate it (or re-pair it to this phone)",
                            "Tik een Libre3-sensor tegen de telefoon om 'm te activeren (of opnieuw aan deze telefoon te koppelen)"
                        ),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (nfcScanning) {
                        Text(tr("Working…", "Bezig…"), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            if (connectionState !is ConnectionState.Disconnected) {
                OutlinedButton(onClick = onDisconnect, modifier = Modifier.fillMaxWidth()) {
                    Text("Disconnect")
                }
            }
        }
    }

    pendingActivation?.let { (pendingTag, pendingInfo) ->
        AlertDialog(
            onDismissRequest = { pendingActivation = null },
            title = { Text(tr("Different sensor", "Andere sensor")) },
            text = {
                Text(
                    tr(
                        "This is a NEW sensor (serial ${pendingInfo.serial}) while the previous one " +
                            "(serial ${libreState?.serial ?: "?"}) is still connected and sending " +
                            "values. Activate the new one anyway? The current sensor will stop being used.",
                        "Dit is een NIEUWE sensor (serienummer ${pendingInfo.serial}) terwijl de " +
                            "vorige (serienummer ${libreState?.serial ?: "?"}) nog verbonden is en " +
                            "waarden stuurt. Toch de nieuwe activeren? De huidige sensor wordt dan " +
                            "niet meer gebruikt."
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingActivation = null
                    scope.launch { performActivation(pendingTag, pendingInfo) }
                }) { Text(tr("Yes, activate", "Ja, activeren")) }
            },
            dismissButton = {
                TextButton(onClick = { pendingActivation = null }) { Text(tr("No", "Nee")) }
            }
        )
    }

    if (pendingActivation == null) nfcResult?.let { result ->
        AlertDialog(
            onDismissRequest = { nfcResult = null; activationOutcome = null },
            title = { Text(tr("NFC result", "NFC-resultaat")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    when (result) {
                        is Libre3NfcReader.ReadResult.Success -> {
                            InfoRow("UID", result.uidHex)
                            InfoRow("Serial", result.info.serial)
                            InfoRow("Warmup", "${result.info.warmupMinutes} min")
                            InfoRow("Wear duration", "${result.info.wearDurationMinutes} min")
                            InfoRow("State", result.info.state.toString())
                            InfoRow("Product type", result.info.productType.toString())
                            InfoRow("Firmware", result.info.firmwareVersion.toString())
                            when (val outcome = activationOutcome) {
                                null -> Unit
                                is Libre3Activation.ActivationResult.Success -> {
                                    Text(
                                        tr("Activated", "Geactiveerd"),
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    InfoRow("Address", outcome.deviceAddress)
                                }
                                is Libre3Activation.ActivationResult.Busy -> Text(
                                    tr(
                                        "Sensor is still busy internally — tap it against the phone again in a moment.",
                                        "Sensor is intern nog bezig — tik 'm straks nog een keer tegen de telefoon."
                                    ),
                                    color = MaterialTheme.colorScheme.secondary
                                )
                                is Libre3Activation.ActivationResult.Terminated -> Text(
                                    outcome.reason,
                                    color = MaterialTheme.colorScheme.error
                                )
                                is Libre3Activation.ActivationResult.Failed -> Text(
                                    outcome.reason,
                                    color = MaterialTheme.colorScheme.error
                                )
                                is Libre3Activation.ActivationResult.SkippedAlreadyConnected -> Text(
                                    outcome.reason,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                        }
                        is Libre3NfcReader.ReadResult.ParseFailed -> {
                            InfoRow("UID", result.uidHex)
                            Text(
                                tr("Could not parse: ", "Kon niet parsen: ") + result.reason,
                                color = MaterialTheme.colorScheme.error
                            )
                            Text(result.rawHex, style = MaterialTheme.typography.bodySmall)
                        }
                        is Libre3NfcReader.ReadResult.Failed -> {
                            Text(result.reason, color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { nfcResult = null; activationOutcome = null }) { Text(tr("OK", "OK")) }
            }
        )
    }

    val currentInstallError = installError
    if (currentInstallError != null) {
        AlertDialog(
            onDismissRequest = { installError = null },
            title = { Text(tr("Could not install LibreHulp", "LibreHulp installeren mislukt")) },
            text = { Text(currentInstallError) },
            confirmButton = {
                TextButton(onClick = { installError = null }) { Text(tr("OK", "OK")) }
            }
        )
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.secondary)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

/**
 * RONDE 274 (op verzoek: "de melding komt op de statuspagina, nog niet op het hoofdscherm") —
 * puur, niet-composable (net als dexcomG6StatusText() in DexcomG6StatusScreen.kt) zodat zowel dit
 * statusscherm als StatusScreen.kt's compacte hoofdscherm-kaartje (CompactSensorSummary() in
 * StatusScreen.kt) hetzelfde zeggen in plaats van los van elkaar twee keer dezelfde berekening
 * te doen (en de ene daarbij te vergeten, zoals hier gebeurde). Retourneert de resterende minuten
 * ALS de sensor nog aan het opwarmen is (BLE al verbonden, zie Libre3Session.kt — maar nog geen
 * bruikbare meting, zie taak #3's lifeCount-ondergrens-gate), anders null — de aanroeper bouwt er
 * zelf de (eventueel vertaalde) tekst omheen.
 */
fun libre3WarmupStatusOverride(connectionState: ConnectionState, libreState: Libre3State?, nowMs: Long): Long? {
    if (connectionState !is ConnectionState.Connected) return null
    val warmupMinutes = libreState?.warmupMinutes ?: return null
    val warmupEndMs = libreState.sensorStartMs + warmupMinutes * 60_000L
    val remainingMs = warmupEndMs - nowMs
    if (remainingMs <= 0) return null
    return (remainingMs / 60_000L) + 1
}
