package com.fclglucolink.app.ui

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.fclglucolink.app.BuildConfig
import com.fclglucolink.app.data.AppSettings
import com.fclglucolink.app.export.GlucoseCsvExporter
import com.fclglucolink.app.logging.DiagnosticFileLogger
import com.fclglucolink.app.logging.LogUploader
import com.fclglucolink.app.sensor.SensorSlot
import com.fclglucolink.app.sensor.SensorType
import com.fclglucolink.app.sensor.libre3.Libre3State
import com.fclglucolink.app.sensor.libre3.Libre3StateStore
import com.fclglucolink.app.smoothing.Libre3Filter
import com.fclglucolink.app.smoothing.SmoothingStrength
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * 31/07/2026 (editor, na feedback over de menu-indeling) — algemene
 * instellingen, losgetrokken van sensor-specifieke communicatie (die zit nu
 * op SensorManagementScreen.kt, geopend via de sensorkaart op het
 * statusscherm). Geopend via het ⋮-menu rechtsboven op het statusscherm.
 *
 * 06/08/2026 (editor, RONDE 53, op verzoek om de "about"-knop elders te
 * plaatsen, bij voorkeur onder het laatste hoofdstuk in de manual en niet
 * meer bij de settings) — de link naar het About-scherm die hier onderaan
 * stond is destijds verplaatst naar de handleiding.
 *
 * 11/09/2026 (editor, RONDE 174, op verzoek om de update-knop weer terug
 * naar Settings te verplaatsen, samen met een nieuwe "Send log files"-knop,
 * en om de losse diagnose-logging-aan/uit-schakelaar te laten vervallen nu
 * logging altijd aan staat) — die eerdere verplaatsing (RONDE 53/165) is
 * hiermee grotendeels teruggedraaid: [onOpenAbout] is terug als parameter,
 * en een nieuwe "Support"-kaart onderaan dit scherm bevat zowel de link naar
 * het About-scherm (app-info, versie, update-check) als de nieuwe
 * "Send log files"-knop (zie [SendLogFilesDialog]/LogUploader.kt) — de
 * oude "Debug"-kaart met de aan/uit-schakelaar is vervallen, zie
 * DiagnosticFileLogger.kt's kdoc voor waarom logging niet meer uitgezet
 * kan worden. ManualScreen.kt's eigen "About FCLGlucoLink"-rij is in
 * dezelfde ronde verwijderd, zie de kdoc daar.
 *
 * @OptIn(ExperimentalMaterial3Api::class) — zie kdoc bij PairingScreen.kt,
 * puur vanwege TopAppBar.
 */
/**
 * 29/11/2026 (editor, RONDE 271, op verzoek: "gezien het aantal kaarten wat nu bij de
 * instellingen staat is het goed dat een aantal niet vaak gebruikte kaarten standaard ingeklapt
 * zijn, dat zijn waarschijnlijk de meeste kaarten") — vervangt elke kaart se vaste
 * `Text(titleMedium)`-kopregel door deze klikbare rij (titel + in-/uitklap-pijltje). Elke kaart
 * hieronder bewaart zijn eigen `expanded`-status (standaard dicht, zie elke `Card(...)`-blok) en
 * wrapt zijn bestaande inhoud in `if (expanded) { ... }` — geen enkele kaart se interne logica is
 * veranderd, alleen zichtbaar/onzichtbaar gemaakt.
 */
@Composable
// RONDE 274 — niet langer `private`: PresoakReminderCard.kt (andere bestand, zelfde package)
// gebruikt dit nu ook voor zijn hernoemde "Sensor-eind-agendaherinnering"-kaart.
fun CollapsibleCardHeader(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    // RONDE 271 — sommige kaarten (bv. "FSL3 filter (TEST)") toonden hun hoofdschakelaar al
    // direct naast de titel, zodat de belangrijkste status ook zichtbaar blijft terwijl de kaart
    // dichtgeklapt is. `trailing` behoudt dat; de meeste kaarten geven 'm gewoon niet mee.
    trailing: (@Composable () -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        trailing?.invoke()
        Icon(
            if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
            contentDescription = if (expanded) tr("Collapse", "Inklappen") else tr("Expand", "Uitklappen")
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onBack: () -> Unit, onOpenAlarms: () -> Unit, onOpenAbout: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { AppSettings(context) }
    val scope = rememberCoroutineScope()
    // 10/08/2026 (editor, RONDE 79 — 2-sensoren-architectuur) — vervangt de
    // oude, globale broadcastEnabled aan/uit-schakelaar: zie
    // AAPS-slotkiezer's kdoc verderop in dit bestand.
    val aapsActiveSlot by settings.aapsActiveSlot.collectAsState(initial = null)
    // 20/08/2026 (editor, RONDE 115) — zie XDripBroadcaster.kt's kdoc bij
    // sourceInfo().
    val xdripUniversalSourceCodeEnabled by settings.xdripUniversalSourceCodeEnabled.collectAsState(initial = false)
    // RONDE 243 — see broadcast/WatchdripBridge.kt.
    val watchdripEnabled by settings.watchdripEnabled.collectAsState(initial = false)
    val g7AutoConnect by settings.g7AutoConnect.collectAsState(initial = false)
    // 13/08/2026 (editor, RONDE 104, Fase 1) — zie ui/Units.kt's
    // [GlucoseUnit]-kdoc.
    val displayUnit by settings.displayUnit.collectAsState(initial = GlucoseUnit.MMOL)
    // 25/09/2026 (editor, RONDE 189) — zie ui/Localization.kt's klasse-kdoc:
    // deze knop verandert alleen wélke tekst getoond wordt (via [tr] overal
    // in de app, doorgegeven via FclGlucoLinkNavHost's
    // CompositionLocalProvider) — geen enkele andere instelling of het
    // AAPS-broadcast-gedrag hangt hiervan af.
    val appLanguage by settings.appLanguage.collectAsState(initial = AppLanguage.ENGLISH)
    // 05/08/2026 (editor, RONDE 43) — zie CalibrationScreen.kt's kdoc.
    val calibrationEnabled by settings.calibrationEnabled.collectAsState(initial = false)
    // 06/08/2026 (editor, RONDE 49) — zie smoothing/KalmanSmoother.kt's kdoc.
    val smoothingEnabled by settings.smoothingEnabled.collectAsState(initial = false)
    // 29/08/2026 (editor, RONDE 160) — zie AppSettings.kt's
    // PREDICTION_ENABLED-kdoc en de nieuwe "Bg prediction"-kaart hieronder.
    val predictionEnabled by settings.predictionEnabled.collectAsState(initial = false)
    // 18/08/2026 (editor, RONDE 114) — zie SmoothingStrength's kdoc in
    // KalmanSmoother.kt.
    val smoothingStrength by settings.smoothingStrength.collectAsState(initial = SmoothingStrength.MEDIUM)
    // 17/08/2026 (editor, RONDE 111, op verzoek voor een instelbare filtering
    // die de eerste 2 dagen iets heftiger filtert en dan langzaam afbouwt
    // gedurende de looptijd, met minder gewicht voor dalingen) — zie smoothing/KalmanSmoother.kt's kdoc (het
    // asymmetrische, alleen-bij-stijgingen "break-in filter") en
    // BleConnectionService.kt's computeBreakInDecayFactor() voor hoe deze
    // twee waarden uiteindelijk worden toegepast.
    val breakInFilterEnabled by settings.breakInFilterEnabled.collectAsState(initial = false)
    val breakInFilterDurationHours by settings.breakInFilterDurationHours.collectAsState(initial = 24.0)
    // 24/08/2026 (editor, RONDE 125, op verzoek voor een breakout-filter dat
    // precies omgekeerd werkt t.o.v. het break-in-filter — na CareSens
    // Air-meldingen dat sensoren de laatste dagen van hun looptijd weer
    // instabiel worden) — zie smoothing/KalmanSmoother.kt's klasse-kdoc
    // (RONDE-125-paragraaf) en BleConnectionService.kt's
    // computeBreakOutDecayFactor() voor het volledige mechanisme.
    // RONDE 274 — libre3FilterEnabled/Alpha/Lead/MaxLead zijn verhuisd naar Libre3SettingsCard.kt
    // (zie die kdoc: de voorheen losse "FSL3 filter"-kaart is daarin samengevoegd), dus hier niet
    // meer nodig.
    val breakOutFilterEnabled by settings.breakOutFilterEnabled.collectAsState(initial = false)
    val breakOutFilterDurationHours by settings.breakOutFilterDurationHours.collectAsState(initial = 48.0)
    // 18/08/2026 (editor, RONDE 113, op verzoek om gefilterde data op het
    // hoofdscherm te tonen) — zie AppSettings.kt's kdoc bij Keys.
    // SMOOTHING_SHOW_PIPELINE_ON_MAIN_SCREEN en StatusScreen.kt's
    // SlotStatusContent voor waar dit uiteindelijk gelezen wordt.
    val showFilteredPipelineOnMainScreen by settings.showFilteredPipelineOnMainScreen.collectAsState(initial = false)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(tr("Settings", "Instellingen")) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = tr("Back", "Terug"))
                    }
                }
            )
        }
    ) { padding ->
        // 06/08/2026 (editor, RONDE 51, na live-melding dat de settingspagina
        // niet scrolt waardoor de laatste regel niet leesbaar is) — deze
        // Column miste een `.verticalScroll(...)`, dus zodra de kaarten
        // samen hoger zijn dan het scherm (met de nieuwe Smoothing-kaart uit
        // ronde 49 erbij, plus de waarschuwingsregels uit ronde 50, was dat
        // hier het geval) viel de rest gewoon buiten beeld zonder enige
        // manier om ernaartoe te scrollen. Zelfde patroon als
        // CalibrationScreen.kt/ManualScreen.kt gebruiken.
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    var expandedConnection by remember { mutableStateOf(false) }
                    CollapsibleCardHeader(tr("Connection", "Verbinding"), expandedConnection, onToggle = { expandedConnection = !expandedConnection })
                    if (expandedConnection) {
                    // 10/08/2026 (editor, RONDE 79 — 2-sensoren-architectuur,
                    // op verzoek dat beide slots naar AAPS moeten kunnen
                    // zenden, met maximaal 1 actief tegelijk maar ook beide
                    // uit) — vervangt de oude,
                    // enkelvoudige "Send BG to AAPS"-schakelaar door een
                    // 3-standen-kiezer: Slot A / Slot B / Off, nooit meer dan
                    // één tegelijk (SingleChoiceSegmentedButtonRow dwingt dat
                    // al af). Interim-bediening totdat de echte tab-UI (taak
                    // #311) hier een visuele groen/rood-indicator per tab
                    // van maakt — functioneel al volledig: AppSettings.
                    // aapsActiveSlot is de enige bron van waarheid die
                    // BleConnectionService.kt raadpleegt vóór elke broadcast.
                    Text(
                        tr(
                            "Choose which slot's BG values are sent to AAPS via the " +
                                "xDrip protocol — at most one at a time, or neither. " +
                                "Turn this off (or point it at a different slot) if " +
                                "you're using this slot to test a sensor while a " +
                                "separate xDrip app is the one actually feeding AAPS " +
                                "— otherwise AAPS would receive conflicting values " +
                                "from two sources at once.",
                            "Kies van welk slot de BG-waarden naar AAPS gestuurd " +
                                "worden via het xDrip-protocol — maximaal één " +
                                "tegelijk, of geen van beide. Zet dit uit (of wijs " +
                                "een ander slot aan) als je dit slot gebruikt om een " +
                                "sensor te testen terwijl een aparte xDrip-app AAPS " +
                                "daadwerkelijk voedt — anders krijgt AAPS " +
                                "tegenstrijdige waarden van twee bronnen tegelijk."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    Text(tr("Send BG to AAPS from", "Zend BG naar AAPS vanaf"), style = MaterialTheme.typography.bodyMedium)
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SegmentedButton(
                            selected = aapsActiveSlot == SensorSlot.A,
                            onClick = { scope.launch { settings.setAapsActiveSlot(SensorSlot.A) } },
                            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 3)
                        ) { Text(tr("Slot A", "Slot A")) }
                        SegmentedButton(
                            selected = aapsActiveSlot == SensorSlot.B,
                            onClick = { scope.launch { settings.setAapsActiveSlot(SensorSlot.B) } },
                            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 3)
                        ) { Text(tr("Slot B", "Slot B")) }
                        SegmentedButton(
                            selected = aapsActiveSlot == null,
                            onClick = { scope.launch { settings.setAapsActiveSlot(null) } },
                            shape = SegmentedButtonDefaults.itemShape(index = 2, count = 3)
                        ) { Text(tr("Off", "Uit")) }
                    }

                    HorizontalDivider()

                    // 20/08/2026 (editor, RONDE 115, op verzoek voor een knop
                    // die, indien ingeschakeld, elke sensor (ook virtuele)
                    // een universele code meegeeft die zowel in AAPS 3 als 4
                    // werkt, en anders gewoon de best passende omschrijving
                    // meestuurt) — zie XDripBroadcaster.kt's kdoc bij
                    // sourceInfo() voor de volledige AAPS v3-vs-v4-analyse
                    // die tot "AAPS-Dexcom" als universele waarde leidde.
                    // Zelfde kopje/toelichting/switch-volgorde als de
                    // Smoothing-kaart (RONDE 114c).
                    Text(
                        tr("Universal trusted source code", "Universele vertrouwde broncode"),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        tr(
                            "Dexcom G6/G7 and FreeStyle Libre 3 already send their own, honestly " +
                                "labelled source that's trusted for \"SMB Always\" on both AAPS 3 " +
                                "and AAPS 4 — this switch never touches those. CareSens Air, " +
                                "Accu-Chek SmartGuide and the simulator are not reliably trusted on " +
                                "every AAPS version (the simulator and SmartGuide not on any). On " +
                                "sends those three a generic Dexcom label instead so \"SMB Always\" " +
                                "still works for them too — including continuous SMB-testing on the " +
                                "simulator — at the cost of AAPS/Nightscout not showing the real " +
                                "source name. Off sends each its own description instead, which may " +
                                "not enable SMB Always on every AAPS version.",
                            "Dexcom G6/G7 en FreeStyle Libre 3 sturen al hun eigen, eerlijke " +
                                "brontype dat vertrouwd wordt voor \"SMB Always\" op zowel AAPS 3 " +
                                "als AAPS 4 — deze schakelaar raakt die drie nooit. CareSens Air, " +
                                "Accu-Chek SmartGuide en de simulator zijn niet op elke AAPS-versie " +
                                "betrouwbaar vertrouwd (de simulator en SmartGuide op geen enkele). " +
                                "Aan stuurt die drie in plaats daarvan een generieke Dexcom-label " +
                                "zodat \"SMB Always\" ook voor hen werkt — inclusief doorlopend " +
                                "SMB-testen op de simulator — ten koste van de echte bronnaam in " +
                                "AAPS/Nightscout. Uit stuurt voor elk hun eigen omschrijving, wat " +
                                "mogelijk niet op elke AAPS-versie SMB Always inschakelt."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        Switch(
                            checked = xdripUniversalSourceCodeEnabled,
                            onCheckedChange = { enabled ->
                                scope.launch { settings.setXdripUniversalSourceCodeEnabled(enabled) }
                            }
                        )
                    }
                    }
                }
            }

            // RONDE 243 — WatchDrip+ feed for Mi Band / Amazfit watches. Own card with
            // one switch. Default off. Does not change what AAPS receives.
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    var expandedWatchDrip by remember { mutableStateOf(false) }
                    CollapsibleCardHeader(tr("WatchDrip+ (Mi Band / Amazfit)", "WatchDrip+ (Mi Band / Amazfit)"), expandedWatchDrip, onToggle = { expandedWatchDrip = !expandedWatchDrip })
                    if (expandedWatchDrip) {
                    Text(
                        tr(
                            "Send glucose values to the WatchDrip+ app, which shows them on " +
                                "Mi Band, Amazfit and Zepp OS watches. In WatchDrip+ keep " +
                                "xDrip+ as the source. The values come from the same slot " +
                                "that sends to AAPS (or from every slot if that is set to Off). " +
                                "This does not change what AAPS receives.",
                            "Stuur glucosewaarden naar de WatchDrip+-app, die ze toont op " +
                                "Mi Band-, Amazfit- en Zepp OS-horloges. Laat in WatchDrip+ " +
                                "xDrip+ als bron staan. De waarden komen van dezelfde slot " +
                                "die naar AAPS stuurt (of van elke slot als dat op Uit staat). " +
                                "Dit verandert niets aan wat AAPS ontvangt."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        Switch(
                            checked = watchdripEnabled,
                            onCheckedChange = { enabled ->
                                scope.launch { settings.setWatchdripEnabled(enabled) }
                            }
                        )
                    }
                    }
                }
            }

            // RONDE 248 — optionele test voor Dexcom G7 op telefoons die scans met het scherm uit dempen (Xiaomi/HyperOS).
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    var expandedG7AutoConnect by remember { mutableStateOf(false) }
                    CollapsibleCardHeader(tr("Dexcom G7: autoConnect with screen off", "Dexcom G7: autoConnect bij scherm uit"), expandedG7AutoConnect, onToggle = { expandedG7AutoConnect = !expandedG7AutoConnect })
                    if (expandedG7AutoConnect) {
                    Text(
                        tr(
                            "For phones that lose the G7 with the screen off (e.g. Xiaomi). When the " +
                                "sensor is not found after a minute with the screen off, the phone's " +
                                "Bluetooth chip waits for it itself instead of the app scanning. " +
                                "Off by default; only switch on if the G7 connection is lost.",
                            "Voor telefoons die de G7 verliezen met het scherm uit (bv. Xiaomi). Als " +
                                "de sensor met het scherm uit na een minuut niet gevonden is, wacht de " +
                                "Bluetooth-chip van de telefoon zelf op de sensor in plaats van dat de " +
                                "app scant. Standaard uit; zet alleen aan als de G7-verbinding wegvalt."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        Switch(
                            checked = g7AutoConnect,
                            onCheckedChange = { enabled ->
                                scope.launch { settings.setG7AutoConnect(enabled) }
                            }
                        )
                    }
                    }
                }
            }

            // 13/08/2026 (editor, RONDE 104, Fase 1, op verzoek voor een
            // mg/dL-vs-mmol/L-knop die alleen de UI-weergave van Bg-waarden
            // omschakelt, zonder interne wijzigingen) — zie ui/Units.kt's [GlucoseUnit]-kdoc voor de
            // volledige achtergrond/scope van deze ronde.
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    var expandedDisplay by remember { mutableStateOf(false) }
                    CollapsibleCardHeader(tr("Display", "Weergave"), expandedDisplay, onToggle = { expandedDisplay = !expandedDisplay })
                    if (expandedDisplay) {
                    Text(
                        tr(
                            "Which unit BG values are shown in — charts, the status " +
                                "ring, fingerstick/simulator input, and the connection " +
                                "notification. Storage and the AAPS broadcast always " +
                                "stay mg/dL regardless of this setting.",
                            "In welke eenheid BG-waarden getoond worden — grafieken, de " +
                                "statuscirkel, vingerprik-/simulatorinvoer, en de " +
                                "verbindingsmelding. Opslag en de AAPS-uitzending blijven " +
                                "altijd mg/dL, ongeacht deze instelling."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SegmentedButton(
                            selected = displayUnit == GlucoseUnit.MMOL,
                            onClick = { scope.launch { settings.setDisplayUnit(GlucoseUnit.MMOL) } },
                            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2)
                        ) { Text("mmol/L") }
                        SegmentedButton(
                            selected = displayUnit == GlucoseUnit.MGDL,
                            onClick = { scope.launch { settings.setDisplayUnit(GlucoseUnit.MGDL) } },
                            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2)
                        ) { Text("mg/dL") }
                    }
                    }
                }
            }

            // 25/09/2026 (editor, RONDE 189, op verzoek van de gebruiker
            // namens een gezinslid — zie ui/Localization.kt's klasse-kdoc voor het
            // volledige ontwerp) — taalkeuze-kaart, zelfde
            // SegmentedButton-patroon als de Display-kaart hierboven.
            // Bewust GEEN systeemtaal-detectie: een expliciete keuze in de
            // app, onafhankelijk van de eigen taalinstelling van het toestel
            // (zie de kdoc voor de reden).
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    var expandedLanguage by remember { mutableStateOf(false) }
                    CollapsibleCardHeader(tr("Language", "Taal"), expandedLanguage, onToggle = { expandedLanguage = !expandedLanguage })
                    if (expandedLanguage) {
                    Text(
                        tr(
                            "Which language the app's text is shown in. Technical " +
                                "sensor diagnostics (sensor life, battery voltage, " +
                                "temperature, etc.) stay in English.",
                            "In welke taal de tekst van de app getoond wordt. " +
                                "Technische sensordiagnostiek (sensor life, battery " +
                                "voltage, temperature, e.d.) blijft in het Engels."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SegmentedButton(
                            selected = appLanguage == AppLanguage.ENGLISH,
                            onClick = { scope.launch { settings.setAppLanguage(AppLanguage.ENGLISH) } },
                            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2)
                        ) { Text("English") }
                        SegmentedButton(
                            selected = appLanguage == AppLanguage.DUTCH,
                            onClick = { scope.launch { settings.setAppLanguage(AppLanguage.DUTCH) } },
                            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2)
                        ) { Text("Nederlands") }
                    }
                    }
                }
            }

            // 13/08/2026 (editor, RONDE 106, Fase 2 stap 1, op verzoek voor
            // één hoofdschakelaar om alle alarmen tegelijk aan/uit te
            // zetten, met daaronder per alarm een eigen aan/uit-schakelaar
            // en instellingen) — bewust een KORT kaartje
            // hier, alleen met een link naar het nieuwe, uitgebreide
            // AlarmSettingsScreen.kt — zelfde opzet als Calibration
            // hierboven (dat ook een eigen scherm heeft voor de details).
            // Bij Alarms staat zelfs de "overal knop" zelf op het eigen
            // scherm i.p.v. hier, puur omdat 'm daar direct boven de 6
            // losse per-type schakelaars staat — in één oogopslag
            // duidelijker dan een schakelaar hier en de details een scherm
            // verderop.
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    var expandedAlarms by remember { mutableStateOf(false) }
                    CollapsibleCardHeader(tr("Alarms", "Alarmen"), expandedAlarms, onToggle = { expandedAlarms = !expandedAlarms })
                    if (expandedAlarms) {
                    Text(
                        tr(
                            "Low/high glucose alerts, a predictive early warning, and " +
                                "a stale-data alert — each with its own on/off switch, " +
                                "threshold, sound, and vibration, plus one master " +
                                "switch for all of them at once.",
                            "Lage/hoge glucosemeldingen, een voorspellende " +
                                "vroegtijdige waarschuwing, en een verouderde-" +
                                "data-melding — elk met een eigen aan/uit-" +
                                "schakelaar, drempel, geluid en trilling, plus " +
                                "één hoofdschakelaar voor ze allemaal tegelijk."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = onOpenAlarms) { Text(tr("Configure alarms", "Alarmen instellen")) }
                    }
                    }
                }
            }

            // 11/09/2026 (editor, RONDE 174, op verzoek om de update-knop
            // terug naar Settings te verplaatsen, samen met een nieuwe
            // "Send log files"-knop, en om de losse diagnose-logging-
            // aan/uit-schakelaar te laten vervallen nu logging altijd aan
            // staat) — vervangt de oude "Debug"-kaart hierboven.
            // Diagnostic logging zelf heeft geen schakelaar meer, zie
            // DiagnosticFileLogger.kt's kdoc: altijd aan, met automatische
            // opruiming na 16 dagen (DiagnosticFileLogger.pruneOldLogs(),
            // aangeroepen vanuit FclGlucoLinkApp.kt) zodat de logmap niet
            // ongelimiteerd doorgroeit.
            var showSendLogDialog by remember { mutableStateOf(false) }
            var showExportCsvDialog by remember { mutableStateOf(false) }
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    var expandedSupport by remember { mutableStateOf(false) }
                    CollapsibleCardHeader(tr("Support", "Ondersteuning"), expandedSupport, onToggle = { expandedSupport = !expandedSupport })
                    if (expandedSupport) {
                    Text(
                        tr(
                            "Connection/scan diagnostics are always written to a " +
                                "text file (one per day, Android/data/" +
                                "com.fclglucolink.app/files/log/) — files older " +
                                "than 16 days are deleted automatically. Use " +
                                "\"Send log files\" below to share one while " +
                                "troubleshooting.",
                            "Verbindings-/scandiagnostiek wordt altijd naar een " +
                                "tekstbestand geschreven (één per dag, Android/" +
                                "data/com.fclglucolink.app/files/log/) — " +
                                "bestanden ouder dan 16 dagen worden automatisch " +
                                "verwijderd. Gebruik \"Logbestanden verzenden\" " +
                                "hieronder om er één te delen bij het oplossen " +
                                "van problemen."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    // 25/09/2026 (editor, RONDE 188, op verzoek na de
                    // meegestuurde screenshot van een gezinslid van een
                    // Samsung S24 — dit was
                    // taak #180, "About & update"-knop verdwijnt op smalle
                    // schermen) — root cause: deze `Row` gebruikte
                    // `Arrangement.SpaceBetween` met de tekst op zijn
                    // ONBEPERKTE natuurlijke breedte. Zodra de tekst +
                    // knop samen breder zijn dan het scherm, verschuift
                    // Compose de knop simpelweg voorbij de rechterrand
                    // i.p.v. terug te laten wrappen — de knop bestaat dan
                    // nog wel, maar staat onzichtbaar buiten beeld. Fix:
                    // de tekst krijgt `Modifier.weight(1f)` (schikt in het
                    // resterende, gegarandeerd beschikbare deel) plus
                    // `maxLines`/`overflow` (nette afkapping i.p.v.
                    // clipping), zodat de knop zelf altijd zijn volledige,
                    // vaste breedte behoudt en dus altijd zichtbaar blijft.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            tr("App info, credits, and software update", "App-info, credits en software-update"),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        TextButton(onClick = onOpenAbout) { Text(tr("About & update", "Over & update")) }
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { showExportCsvDialog = true }) { Text(tr("CSV export", "CSV-uitvoer")) }
                        TextButton(onClick = { showSendLogDialog = true }) { Text(tr("Send log files", "Logbestanden verzenden")) }
                    }
                    }
                }
            }

            if (showSendLogDialog) {
                SendLogFilesDialog(onDismiss = { showSendLogDialog = false })
            }
            if (showExportCsvDialog) {
                ExportCsvDialog(onDismiss = { showExportCsvDialog = false })
            }

            // 05/08/2026 (editor, RONDE 43 — "Bij het menu. komt een
            // kalibratie aan/uit knop") — het "menu aan/uit knop"-onderdeel
            // van de kalibratiefunctie. Zet AppSettings.calibrationEnabled;
            // StatusScreen.kt toont de "Calibration"-knop op het hoofdscherm
            // alleen als dit aan staat (zie kdoc daar).
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    var expandedCalibration by remember { mutableStateOf(false) }
                    CollapsibleCardHeader(tr("Calibration", "Kalibratie"), expandedCalibration, onToggle = { expandedCalibration = !expandedCalibration })
                    if (expandedCalibration) {
                    Text(
                        tr(
                            "Adjust sensor readings using your own fingerstick " +
                                "values (linear offset or spline fit). When on, a " +
                                "\"Calibration\" button appears on the home screen. " +
                                "Calibration data is cleared automatically whenever " +
                                "you start a new sensor. Works independently of " +
                                "smoothing. You can leave calibration on: as long " +
                                "as you have not entered 2 or more fingerstick " +
                                "values, the reading is not changed.",
                            "Past sensormetingen aan met je eigen vingerprik-" +
                                "waarden (lineaire offset of spline-fit). Als dit " +
                                "aan staat, verschijnt een \"Kalibratie\"-knop op " +
                                "het hoofdscherm. Kalibratiegegevens worden " +
                                "automatisch gewist zodra je een nieuwe sensor " +
                                "start. Werkt los van filtering. Je kunt " +
                                "kalibratie altijd aan laten staan: zolang je " +
                                "geen 2 of meer vingerprikwaarden invoert, " +
                                "verandert er niets aan de meting."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    // 06/08/2026 (editor, RONDE 50, op verzoek om duidelijk
                    // te vermelden dat calibratie/smoothing in AAPS zelf
                    // uitgeschakeld moet worden als deze functies hier aan
                    // staan) — bewust in de errorkleur i.p.v. de
                    // gewone secondary-kleur hierboven, precies om dit
                    // regeltje visueel te laten opvallen tussen de rest van
                    // de (neutrale) uitleg. Dezelfde boodschap staat
                    // uitgebreider in ManualScreen.kt's WarningCard.
                    Text(
                        tr(
                            "If you turn this on, also turn off AAPS's own " +
                                "calibration — otherwise the same correction is " +
                                "applied twice.",
                            "Als je dit aanzet, zet dan ook AAPS' eigen " +
                                "kalibratie uit — anders wordt dezelfde " +
                                "correctie twee keer toegepast."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(tr("Enable calibration", "Kalibratie inschakelen"), style = MaterialTheme.typography.bodyMedium)
                        Switch(
                            checked = calibrationEnabled,
                            onCheckedChange = { enabled ->
                                scope.launch { settings.setCalibrationEnabled(enabled) }
                            }
                        )
                    }
                    }
                }
            }

            // 06/08/2026 (editor, RONDE 49, op verzoek om de aan/uit-knop
            // gewoon onder het ⋮-menu te plaatsen) — de "aan/
            // uit"-helft van de smoothing-functie, hier bij de rest van het ⋮-menu, in dezelfde
            // Card-stijl als de Calibration-schakelaar hierboven. Zet
            // AppSettings.smoothingEnabled; BleConnectionService past het
            // Kalman-filter alleen toe als dit aan staat (zie
            // applySmoothingIfEnabled()'s kdoc daar).
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    var expandedSmoothing by remember { mutableStateOf(false) }
                    CollapsibleCardHeader(tr("Smoothing", "Filtering"), expandedSmoothing, onToggle = { expandedSmoothing = !expandedSmoothing })
                    if (expandedSmoothing) {
                    Text(
                        tr(
                            "Smooths out sensor noise and single-reading spikes " +
                                "using a Kalman filter. Works independently of " +
                                "calibration. If calibration is on, the " +
                                "calibrated value is smoothed, otherwise the raw " +
                                "sensor value. Improves stability for looping without meaningfully " +
                                "delaying real trend changes.",
                            "Vlakt sensorruis en losse-meting-uitschieters af " +
                                "met een Kalman-filter. Werkt los van " +
                                "kalibratie. Is kalibratie aan, dan wordt de " +
                                "gekalibreerde waarde gefilterd, anders de ruwe " +
                                "sensorwaarde. Verbetert de stabiliteit voor looping zonder " +
                                "echte trendveranderingen merkbaar te vertragen."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    // 06/08/2026 (editor, RONDE 50) — zie kdoc bij de
                    // gelijkaardige regel in de Calibration-kaart hierboven.
                    Text(
                        tr(
                            "If you turn this on, also turn off AAPS's own " +
                                "smoothing (e.g. its Unscented Kalman Filter " +
                                "plugin) — otherwise the same correction is " +
                                "applied twice.",
                            "Als je dit aanzet, zet dan ook AAPS' eigen " +
                                "filtering uit (bv. de Unscented Kalman Filter-" +
                                "plugin) — anders wordt dezelfde correctie twee " +
                                "keer toegepast."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(tr("Enable smoothing", "Filtering inschakelen"), style = MaterialTheme.typography.bodyMedium)
                        Switch(
                            checked = smoothingEnabled,
                            onCheckedChange = { enabled ->
                                scope.launch { settings.setSmoothingEnabled(enabled) }
                            }
                        )
                    }

                    // 18/08/2026 (editor, RONDE 114, op verzoek voor een
                    // algemene 3-keuze filteringsterkte-schakelaar onder
                    // "Enable smoothing", die meegrijst als smoothing
                    // uitgeschakeld is) — zelfde
                    // SegmentedButton-opzet als AlarmSettingsScreen.kt's
                    // escalatie-/alert-keuzes. `enabled = smoothingEnabled`
                    // op elke SegmentedButton geeft Material3's automatische
                    // uitgrijs-gedrag (geen handmatige alpha nodig zoals bij
                    // de break-in-Text/Slider hieronder, SegmentedButton
                    // grijst zelf al net als Switch dat doet).
                    //
                    // 18/08/2026 (editor, RONDE 114b/c, twee live-meldingen op
                    // rij met screenshot) — 114b: deze rij stond zonder eigen
                    // toelichting direct BOVEN de break-in-filter-tekst,
                    // waardoor die tekst leek te horen bij "Filtering
                    // strength" i.p.v. bij "Break-in filter for new sensors"
                    // eronder — opgelost met een eigen toelichting + een
                    // HorizontalDivider. 114c, op verzoek om de volgorde
                    // kopje (vetgedrukt) -> uitleg -> switch consequent aan
                    // te houden, omdat de openingswoorden van de uitleg
                    // anders de indruk wekten bij het vorige blok te horen —
                    // de kern van het (herhaalde) probleem was dat
                    // Break-in filter/Show-filtered-data hun toelichtende
                    // TEKST vóór hun eigen (vetgedrukte) kopje toonden i.p.v.
                    // erna, waardoor die tekst als vervolg op het VORIGE
                    // blok leek. Alle drie de sub-secties in deze kaart
                    // (Filtering strength/Break-in filter/Show filtered data)
                    // volgen nu consequent dezelfde volgorde: vetgedrukt
                    // kopje -> toelichting -> schakelaar/besturing, elk
                    // gescheiden door een HorizontalDivider. "Enable
                    // smoothing" hierboven blijft bewust in het bestaande
                    // kopje+switch-op-één-regel-patroon (zelfde als "Enable
                    // calibration" in de Calibration-kaart hierboven) — dat
                    // is de kaart-brede hoofdschakelaar, niet een van de drie
                    // sub-features, en heeft al een eigen toelichting via de
                    // algemene kaart-intro bovenaan.
                    Text(
                        tr("Filtering strength", "Filtersterkte"),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (smoothingEnabled) 1.0f else 0.38f)
                    )
                    Text(
                        tr(
                            "How strongly ALL readings are smoothed, all the " +
                                "time — separate from the break-in filter below, " +
                                "which only adds extra damping right after a new " +
                                "sensor starts.",
                            "Hoe sterk ALLE metingen voortdurend gefilterd " +
                                "worden — los van het inloopfilter hieronder, dat " +
                                "alleen extra demping toevoegt vlak na het " +
                                "starten van een nieuwe sensor."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary.copy(alpha = if (smoothingEnabled) 1.0f else 0.38f)
                    )
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SmoothingStrength.entries.forEachIndexed { index, option ->
                            SegmentedButton(
                                selected = smoothingStrength == option,
                                enabled = smoothingEnabled,
                                onClick = { scope.launch { settings.setSmoothingStrength(option) } },
                                shape = SegmentedButtonDefaults.itemShape(index = index, count = SmoothingStrength.entries.size)
                            ) {
                                Text(option.displayLabel)
                            }
                        }
                    }

                    HorizontalDivider()

                    // 17/08/2026 (editor, RONDE 111, op verzoek om dit
                    // visueel onder "Enable smoothing" in hetzelfde kader te
                    // plaatsen, en beide uit te grijzen als smoothing uit
                    // staat) — zelfde Card/Column als hierboven, dus
                    // geen aparte Card. `enabled = smoothingEnabled` op de
                    // Switch geeft Material3's automatische uitgrijs-gedrag
                    // (zie AlarmSettingsScreen.kt's idioom); de labels/
                    // Slider hieronder grijzen we zelf bij via een expliciete
                    // content-alpha, aangezien Text/Slider dat niet vanzelf
                    // doen zoals Switch dat wel doet.
                    //
                    // 18/08/2026 (editor, RONDE 114c) — kopje/toelichting/
                    // switch nu in die volgorde, zie de kdoc hierboven bij
                    // "Filtering strength".
                    val breakInDimAlpha = if (smoothingEnabled) 1.0f else 0.38f
                    Text(
                        tr("Break-in filter for new sensors", "Inloopfilter voor nieuwe sensoren"),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = breakInDimAlpha)
                    )
                    Text(
                        tr(
                            "Filters noisy rises more heavily right after a new " +
                                "physical sensor is started, then eases off over " +
                                "the duration below. Only affects rises, not " +
                                "falls — meant to stop break-in noise from " +
                                "falsely triggering SMB/dosing decisions.",
                            "Filtert ruizige stijgingen zwaarder vlak na het " +
                                "starten van een nieuwe fysieke sensor, en bouwt " +
                                "dat daarna af over de duur hieronder. Werkt " +
                                "alleen op stijgingen, niet op dalingen — " +
                                "bedoeld om te voorkomen dat inloopruis ten " +
                                "onrechte SMB-/doseerbeslissingen triggert."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary.copy(alpha = breakInDimAlpha)
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        Switch(
                            checked = breakInFilterEnabled,
                            enabled = smoothingEnabled,
                            onCheckedChange = { enabled ->
                                scope.launch { settings.setBreakInFilterEnabled(enabled) }
                            }
                        )
                    }
                    val breakInDurationInteractive = smoothingEnabled && breakInFilterEnabled
                    val breakInDurationAlpha = if (breakInDurationInteractive) 1.0f else 0.38f
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            tr("Duration", "Duur"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = breakInDurationAlpha)
                        )
                        Text(
                            "${breakInFilterDurationHours.roundToInt()}h",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = breakInDurationAlpha)
                        )
                    }
                    Slider(
                        value = breakInFilterDurationHours.toFloat().coerceIn(1f, 72f),
                        onValueChange = { newValue ->
                            scope.launch { settings.setBreakInFilterDurationHours(newValue.roundToInt().toDouble()) }
                        },
                        valueRange = 1f..72f,
                        steps = 70,
                        enabled = breakInDurationInteractive
                    )

                    HorizontalDivider()

                    // 24/08/2026 (editor, RONDE 125, op verzoek voor een
                    // breakout-filter dat precies omgekeerd werkt t.o.v. het
                    // break-in-filter — bovenop de gekozen basisinstelling,
                    // even sterk, in feite een omgekeerde kopie — na CareSens Air-
                    // meldingen dat sensoren de laatste dagen van hun
                    // looptijd weer instabiel worden) — zelfde
                    // kopje/toelichting/switch/duur-opzet als break-in
                    // hierboven. Enige visuele verschil: de duration-Slider
                    // is bewust rechts-naar-links getekend (RTL-
                    // CompositionLocalProvider om ALLEEN de Slider, niet de
                    // labels ernaast) — op uitdrukkelijk verzoek, zodat
                    // "langer maken" ook visueel naar links trekken is, als
                    // duidelijke aanwijzing dat deze duur vanaf het EINDE
                    // terugtelt i.p.v. vanaf het begin optelt zoals break-in.
                    val breakOutDimAlpha = if (smoothingEnabled) 1.0f else 0.38f
                    Text(
                        tr("Break-out filter for aging sensors", "Uitloopfilter voor verouderende sensoren"),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = breakOutDimAlpha)
                    )
                    Text(
                        tr(
                            "Mirrors the break-in filter above, but counts down " +
                                "to a sensor's estimated end of life instead of " +
                                "up from its start — filtering builds up over " +
                                "the duration below, right before the estimated " +
                                "end. Filters both rises and suspicious-looking " +
                                "dips (an isolated drop not yet confirmed by " +
                                "further readings); a sustained real decline is " +
                                "never delayed.",
                            "Spiegelbeeld van het inloopfilter hierboven, maar " +
                                "telt af naar het geschatte einde van de " +
                                "looptijd van een sensor in plaats van op te " +
                                "tellen vanaf de start — filtering bouwt op " +
                                "over de duur hieronder, vlak voor het " +
                                "geschatte einde. Filtert zowel stijgingen als " +
                                "verdacht uitziende dips (een geïsoleerde daling " +
                                "die nog niet bevestigd is door verdere " +
                                "metingen); een aanhoudende echte daling wordt " +
                                "nooit vertraagd."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary.copy(alpha = breakOutDimAlpha)
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        Switch(
                            checked = breakOutFilterEnabled,
                            enabled = smoothingEnabled,
                            onCheckedChange = { enabled ->
                                scope.launch { settings.setBreakOutFilterEnabled(enabled) }
                            }
                        )
                    }
                    val breakOutDurationInteractive = smoothingEnabled && breakOutFilterEnabled
                    val breakOutDurationAlpha = if (breakOutDurationInteractive) 1.0f else 0.38f
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            tr("Duration", "Duur"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = breakOutDurationAlpha)
                        )
                        Text(
                            "${breakOutFilterDurationHours.roundToInt()}h",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = breakOutDurationAlpha)
                        )
                    }
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                        Slider(
                            value = breakOutFilterDurationHours.toFloat().coerceIn(1f, 96f),
                            onValueChange = { newValue ->
                                scope.launch { settings.setBreakOutFilterDurationHours(newValue.roundToInt().toDouble()) }
                            },
                            valueRange = 1f..96f,
                            steps = 94,
                            enabled = breakOutDurationInteractive
                        )
                    }

                    HorizontalDivider()

                    // 18/08/2026 (editor, RONDE 113, op verzoek voor een
                    // extra optie "toon gefilterde data op hoofdscherm", die
                    // meegrijst en uitgeschakeld wordt zodra smoothing uit
                    // staat) — zelfde
                    // uitgrijs-idioom als de break-in-Switch hierboven:
                    // `enabled = smoothingEnabled` op de Switch zelf,
                    // handmatige alpha op het label ernaast. Bewust géén
                    // eigen `breakInFilterEnabled`-afhankelijkheid: dit geldt
                    // voor de hele smoothing-pijplijn (raw/gekalibreerd/
                    // gefilterd), niet specifiek voor het break-in-filter.
                    //
                    // 18/08/2026 (editor, RONDE 114c) — kopje/toelichting/
                    // switch nu in die volgorde, zie de kdoc hierboven bij
                    // "Filtering strength".
                    Text(
                        tr("Show filtered data on main screen", "Toon gefilterde data op hoofdscherm"),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = breakInDimAlpha)
                    )
                    Text(
                        tr(
                            "Adds a row below the sensor info on the status " +
                                "screen showing raw, calibrated and filtered " +
                                "values side by side, so you can see exactly " +
                                "what each processing step changed.",
                            "Voegt een regel onder de sensorinfo op het " +
                                "statusscherm toe die ruwe, gekalibreerde en " +
                                "gefilterde waarden naast elkaar toont, zodat je " +
                                "precies ziet wat elke verwerkingsstap " +
                                "veranderde."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary.copy(alpha = breakInDimAlpha)
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        Switch(
                            checked = showFilteredPipelineOnMainScreen,
                            enabled = smoothingEnabled,
                            onCheckedChange = { enabled ->
                                scope.launch { settings.setShowFilteredPipelineOnMainScreen(enabled) }
                            }
                        )
                    }
                    }
                }
            }

            // RONDE 274 — de voorheen losse "FSL3 filter"-kaart is samengevoegd met
            // Libre3SettingsCard.kt (zie die kdoc); hier dus niet meer apart getoond.

            // 29/08/2026 (editor, RONDE 160, op verzoek voor een voorspelling
            // van waar de Bg het komende uur naartoe kan gaan, met een
            // aan/uit-schakelaar bij de settings als goede aanvulling)
            // — zelfde Card-/Switch-opzet als de Smoothing-schakelaar
            // hierboven. Geldt voor de grafiek op ELK per-slot-tabblad EN de
            // Combi-tab (zie GlucoseChart.kt/CombiScreen.kt) — één globale
            // instelling, geen per-slot-keuze, als aanvulling voor beide
            // slots tegelijk.
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    var expandedBgPrediction by remember { mutableStateOf(false) }
                    CollapsibleCardHeader(
                        tr("Bg prediction", "Bg-voorspelling"),
                        expandedBgPrediction,
                        onToggle = { expandedBgPrediction = !expandedBgPrediction }
                    )
                    if (expandedBgPrediction) {
                    Text(
                        tr(
                            "Shows a 1-hour forecast on the glucose graph: a vertical line at " +
                                "the last reading, and two diverging bounds showing the likely " +
                                "range the Bg could move into. Based only on the recent trend " +
                                "and its volatility (no IOB/meal data is available), so treat it " +
                                "as a rough indication, not a precise prediction.",
                            "Toont een 1-uursvoorspelling op de glucosegrafiek: " +
                                "een verticale lijn bij de laatste meting, en " +
                                "twee uiteenlopende grenzen die het " +
                                "waarschijnlijke bereik tonen waarin de Bg zich " +
                                "kan bewegen. Uitsluitend gebaseerd op de " +
                                "recente trend en zijn volatiliteit (geen IOB-/" +
                                "maaltijdgegevens beschikbaar), dus behandel het " +
                                "als een ruwe indicatie, niet als een precieze " +
                                "voorspelling."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(tr("Show Bg prediction", "Toon Bg-voorspelling"), style = MaterialTheme.typography.bodyMedium)
                        Switch(
                            checked = predictionEnabled,
                            onCheckedChange = { enabled ->
                                scope.launch { settings.setPredictionEnabled(enabled) }
                            }
                        )
                    }
                    }
                }
            }

            // 29/08/2026 (editor, RONDE 164, op verzoek om het kiezen van de
            // virtuele sensor (en de andere) onder een expert-modus te
            // zetten: een "expert modus"-knop bij de settings met alle
            // sensoren en een selectievakje per stuk, standaard aan maar
            // uitschakelbaar, zodat bij het kiezen per slot alleen de
            // ingestelde/geactiveerde sensoren zichtbaar zijn) — de "knop" is hier een
            // in-/uitklap-schakelaar (i.p.v. een apart navigatiescherm, om
            // geen nieuwe route in FclGlucoLinkNavHost.kt nodig te hebben
            // voor iets dat verder gewoon bij de rest van de instellingen
            // hoort): dichtgeklapt standaard, zodat de meeste gebruikers de
            // testsensor-schakelaars nooit hoeven te zien. Zie
            // ui/SensorSelectionScreen.kt voor waar dit daadwerkelijk
            // gefilterd wordt.
            var expertModeExpanded by remember { mutableStateOf(false) }
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    var expandedSensorVisibility by remember { mutableStateOf(false) }
                    CollapsibleCardHeader(
                        tr("Expert mode", "Expertmodus"),
                        expandedSensorVisibility,
                        onToggle = { expandedSensorVisibility = !expandedSensorVisibility }
                    )
                    if (expandedSensorVisibility) {
                    Text(
                        tr(
                            "Choose which sensor types show up in the sensor picker for " +
                                "each slot — e.g. hide the BG simulator (testing) once you " +
                                "no longer need it, so it can't be picked by accident.",
                            "Kies welke sensortypes verschijnen in de " +
                                "sensorkeuze per slot — bv. verberg de BG-" +
                                "simulator (testen) zodra je die niet meer " +
                                "nodig hebt, zodat hij niet per ongeluk gekozen " +
                                "kan worden."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    TextButton(onClick = { expertModeExpanded = !expertModeExpanded }) {
                        Text(
                            if (expertModeExpanded) tr("Hide sensor visibility settings", "Sensorzichtbaarheid verbergen")
                            else tr("Show sensor visibility settings", "Sensorzichtbaarheid tonen")
                        )
                    }
                    if (expertModeExpanded) {
                        SensorType.entries.forEach { sensor ->
                            val enabled by settings.isSensorTypeEnabledInPicker(sensor).collectAsState(initial = true)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(sensor.displayName, style = MaterialTheme.typography.bodyMedium)
                                Switch(
                                    checked = enabled,
                                    onCheckedChange = { checked ->
                                        scope.launch { settings.setSensorTypeEnabledInPicker(sensor, checked) }
                                    }
                                )
                            }
                        }
                    }
                    }
                }
            }

            // ============================================================
            // RONDE 271 (op verzoek: "zowel de libre data en de presoak kaart moeten natuurlijk
            // bij de algemene instellingen komen. De presoak melding moet echter alleen vervroegd
            // (volgens de schuif op de kaart) bij de libre en de caresens komen") — losgetrokken
            // van Libre3StatusScreen.kt/CareSensAirStatusScreen.kt. LibreView-koppeling is app-
            // breed (één account), dus altijd zichtbaar.
            //
            // RONDE 277 (op verzoek: "ik wil gewoon 1 kaart die voor alle sloten en alle sensoren
            // geldt") — was tot deze ronde tot 8 losse kaarten (één per slot per sensortype, zie
            // historie hieronder), nu ÉÉN kaart (PresoakReminderCard.kt) die de situatie van beide
            // sloten als een lijst [SensorEndOfWearEntry] krijgt — gebouwd hier, want hier is al
            // bekend welke sensor per slot gekozen is en (voor Libre3/CareSens Air) zijn eind-tijd.
            // ============================================================
            Libre3SettingsCard(settings = settings)

            val selectedSensorA by settings.selectedSensor(SensorSlot.A).collectAsState(initial = null)
            val selectedSensorB by settings.selectedSensor(SensorSlot.B).collectAsState(initial = null)

            // RONDE 275 — Libre3State is sinds deze ronde per slot (zie Libre3State.kt's
            // klasse-kdoc: twee losse Libre3-sensoren, één per slot, overschreven elkaar anders
            // stilletjes). Dus hier ook per slot gepold, niet meer één keer gedeeld.
            var libreStateA by remember { mutableStateOf<Libre3State?>(null) }
            var libreStateB by remember { mutableStateOf<Libre3State?>(null) }
            LaunchedEffect(Unit) {
                while (true) {
                    libreStateA = runCatching { Libre3StateStore.load(context, SensorSlot.A) }.getOrNull()
                    libreStateB = runCatching { Libre3StateStore.load(context, SensorSlot.B) }.getOrNull()
                    delay(3_000L)
                }
            }
            // RONDE 274 (op verzoek: "ik wil dat hij in de agenda het serienummer van de sensor
            // plaatst zodat ik dat altijd beschikbaar heb") — net als bij SensorEndOfWearScheduler
            // (zie performActivation() in Libre3StatusScreen.kt), gewoon in het label.
            fun libre3Label(state: Libre3State?) = "FreeStyle Libre 3" + (state?.serial?.let { " (SN $it)" } ?: "")

            // CareSens Air heeft wél een echt per-slot opgeslagen starttijd, plus een vaste,
            // bekende draagtijd (15 dagen) — zie CareSensAirStatusScreen.kt's eigen berekening.
            val careSensStartA by settings.careSensAirSensorStartedAtMs(SensorSlot.A).collectAsState(initial = null)
            val careSensStartB by settings.careSensAirSensorStartedAtMs(SensorSlot.B).collectAsState(initial = null)
            val fifteenDaysMs = 15L * 24 * 60 * 60 * 1000

            // RONDE 274 (op verzoek: "hij moet alleen de eind melding plaatsen bij alle sensoren
            // (muv de anubis g6) als die aan staat") — een Anubis-transmitter kent GEEN echt, door
            // de hardware gerapporteerd einde (alleen de gebruiker's eigen gok, zie
            // DexcomG6TransmitterType's kdoc), dus die krijgt hier helemaal geen entry — net als
            // DexcomG6Driver.kt, dat de scheduler voor Anubis sowieso nooit zelf aanroept.
            val typicalSensorDaysA by settings.dexcomG6TypicalSensorDays(SensorSlot.A).collectAsState(initial = null)
            val typicalSensorDaysB by settings.dexcomG6TypicalSensorDays(SensorSlot.B).collectAsState(initial = null)
            val isAnubisA = com.fclglucolink.app.sensor.dexcomg6.DexcomG6TransmitterType
                .fromTypicalSensorDays(typicalSensorDaysA) == com.fclglucolink.app.sensor.dexcomg6.DexcomG6TransmitterType.ANUBIS
            val isAnubisB = com.fclglucolink.app.sensor.dexcomg6.DexcomG6TransmitterType
                .fromTypicalSensorDays(typicalSensorDaysB) == com.fclglucolink.app.sensor.dexcomg6.DexcomG6TransmitterType.ANUBIS

            // `sensorEndMs` is voor Dexcom G6 (niet-Anubis)/G7/Accu-Chek SmartGuide bewust null:
            // het ECHTE einde is alleen bekend bij de driver zelf op het moment van sessie-start
            // (transmitter-/sensor-gerapporteerde waarden die niet los in AppSettings staan) — zie
            // PresoakReminderCard.kt's klasse-kdoc voor de gevolgen daarvan (de hoofdschakelaar
            // werkt nog steeds, alleen plant een druk-tijdens-het-lopen niet meteen, pas bij de
            // volgende sensorwissel).
            fun entryFor(slot: SensorSlot, sensorType: SensorType?): SensorEndOfWearEntry? = when (sensorType) {
                SensorType.JUGGLUCO_LIBRE3 -> {
                    val state = if (slot == SensorSlot.A) libreStateA else libreStateB
                    SensorEndOfWearEntry(slot, "${libre3Label(state)} (${slot.displayLabel})", state?.officialEndMs, supportsPresoak = true)
                }
                SensorType.CARESENS_AIR -> {
                    val start = if (slot == SensorSlot.A) careSensStartA else careSensStartB
                    SensorEndOfWearEntry(slot, "CareSens Air (${slot.displayLabel})", start?.let { it + fifteenDaysMs }, supportsPresoak = true)
                }
                SensorType.DEXCOM_G6 -> {
                    val isAnubis = if (slot == SensorSlot.A) isAnubisA else isAnubisB
                    if (isAnubis) null else SensorEndOfWearEntry(slot, "Dexcom G6 (${slot.displayLabel})", sensorEndMs = null, supportsPresoak = false)
                }
                SensorType.DEXCOM_G7 -> SensorEndOfWearEntry(slot, "Dexcom G7 (${slot.displayLabel})", sensorEndMs = null, supportsPresoak = false)
                SensorType.ACCUCHEK_SMARTGUIDE -> SensorEndOfWearEntry(slot, "Accu-Chek SmartGuide (${slot.displayLabel})", sensorEndMs = null, supportsPresoak = false)
                else -> null
            }
            val endOfWearEntries = listOfNotNull(
                entryFor(SensorSlot.A, selectedSensorA),
                entryFor(SensorSlot.B, selectedSensorB)
            )
            PresoakReminderCard(settings, endOfWearEntries)
        }
    }
}

/**
 * 11/09/2026 (editor, RONDE 174) — dialoog voor SettingsScreen.kt's "Send
 * log files"-knop: laat de gebruiker zelf bestaande dag-logbestanden
 * aanvinken en uploaden (zie DiagnosticFileLogger.listLogFiles()/
 * LogUploader.kt). Bewust een simpele AlertDialog met een vinklijst, zelfde
 * patroon als AboutScreen.kt's "What's new"-dialoog (heightIn +
 * verticalScroll i.p.v. een apart navigatiescherm) — dit hoort bij dit ene
 * scherm, geen eigen route nodig. Uploadt de aangevinkte bestanden één voor
 * één (i.p.v. gelijktijdig): simpeler statusbeheer per bestand, en de
 * Apps Script-kant verwerkt toch maar één upload tegelijk zinvol.
 */
@Composable
private fun SendLogFilesDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val logFiles = remember { DiagnosticFileLogger.listUploadFiles() }
    val selected = remember { mutableStateMapOf<String, Boolean>() }
    val statusByFile = remember { mutableStateMapOf<String, String>() }
    var isUploading by remember { mutableStateOf(false) }
    // 25/09/2026 (editor, RONDE 189) — de statusregels hieronder worden
    // gezet vanuit een `scope.launch { ... }`-coroutine, geen @Composable-
    // context, dus [tr] (een @Composable-functie, zie ui/Localization.kt)
    // kan daar niet rechtstreeks aangeroepen worden. `language` wordt hier,
    // WEL in @Composable-context, één keer gelezen; `trNow` is een gewone
    // (niet-@Composable) lokale functie die die vastgelegde waarde gebruikt
    // — overal in deze functie inzetbaar, ook binnen `scope.launch { ... }`.
    val language = LocalAppLanguage.current
    fun trNow(en: String, nl: String): String = if (language == AppLanguage.DUTCH) nl else en

    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(trNow("Close", "Sluiten")) }
        },
        title = { Text(trNow("Send log files", "Logbestanden verzenden")) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 400.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (logFiles.isEmpty()) {
                    Text(
                        trNow("No log files found yet.", "Nog geen logbestanden gevonden."),
                        style = MaterialTheme.typography.bodyMedium
                    )
                } else {
                    Text(
                        trNow(
                            "Pick one or more files, then tap \"Upload selected\".",
                            "Kies één of meer bestanden en tik dan op \"Geselecteerde uploaden\"."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    // RONDE 263 (op verzoek) — knop bovenaan, niet onderaan onder de hele lijst: de
                    // meest recente bestanden staan boven aan de lijst, dus dat is ook waar je meestal
                    // aanvinkt — dan hoef je niet meer helemaal naar beneden te scrollen om te
                    // uploaden. Blijft weg zolang er niets is aangevinkt (geen knop die toch niets
                    // doet).
                    if (selected.any { it.value } || isUploading) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (isUploading) {
                                CircularProgressIndicator(modifier = Modifier.padding(end = 8.dp))
                            }
                            TextButton(
                                enabled = !isUploading && selected.any { it.value },
                                onClick = {
                                    val toUpload = logFiles.filter { selected[it.name] == true }
                                    isUploading = true
                                    scope.launch {
                                        for (file in toUpload) {
                                            statusByFile[file.name] = trNow("Uploading…", "Uploaden…")
                                            when (val result = LogUploader.upload(context, file)) {
                                                is LogUploader.UploadResult.Success ->
                                                    statusByFile[file.name] = trNow("Sent as ${result.fileName}", "Verzonden als ${result.fileName}")
                                                is LogUploader.UploadResult.Error ->
                                                    statusByFile[file.name] = trNow("Failed: ${result.message}", "Mislukt: ${result.message}")
                                                LogUploader.UploadResult.NotConfigured ->
                                                    statusByFile[file.name] = trNow("Sending logs isn't set up yet.", "Logbestanden verzenden is nog niet ingesteld.")
                                            }
                                        }
                                        isUploading = false
                                    }
                                }
                            ) {
                                Text(trNow("Upload selected", "Geselecteerde uploaden"))
                            }
                        }
                    }
                    logFiles.forEach { file ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = selected[file.name] ?: false,
                                enabled = !isUploading,
                                onCheckedChange = { checked -> selected[file.name] = checked }
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(file.name, style = MaterialTheme.typography.bodyMedium)
                                val sizeKb = (file.length() / 1024).coerceAtLeast(1)
                                Text(
                                    statusByFile[file.name] ?: trNow("$sizeKb KB", "$sizeKb kB"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                        }
                    }
                }
            }
        }
    )
}

/**
 * RONDE 257 (op verzoek van een gebruiker) — "CSV-uitvoer": kies sensor (beide/A/B) en periode,
 * maak een CSV met de glucosewaarden (en de vingerprikken, op de eerstvolgende meting) en deel het
 * bestand via het Android-deelmenu. Zie export/GlucoseCsvExporter.kt.
 */
@Composable
private fun ExportCsvDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val language = LocalAppLanguage.current
    fun trNow(en: String, nl: String): String = if (language == AppLanguage.DUTCH) nl else en

    val slotLabels = listOf(
        trNow("Both sensors", "Beide sensoren"),
        trNow("Slot A", "Slot A"),
        trNow("Slot B", "Slot B")
    )
    val periodDays = listOf(1, 7, 14, 30)
    val periodLabels = listOf(
        trNow("Last 24 hours", "Laatste 24 uur"),
        trNow("Last 7 days", "Laatste 7 dagen"),
        trNow("Last 14 days", "Laatste 14 dagen"),
        trNow("Last 30 days (everything stored)", "Laatste 30 dagen (alles wat is opgeslagen)")
    )
    var slotIndex by remember { mutableStateOf(0) }
    var periodIndex by remember { mutableStateOf(3) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(trNow("CSV export", "CSV-uitvoer")) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    trNow(
                        "Creates a CSV file with one set of columns per sensor, in the unit used on screen, " +
                            "plus a column with the fingersticks (on the first reading after each fingerstick).",
                        "Maakt een CSV-bestand met per sensor een eigen set kolommen, in de eenheid van het scherm, " +
                            "plus een kolom met de vingerprikken (bij de eerste meting na elke vingerprik)."
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary
                )
                Text(trNow("Sensor", "Sensor"), style = MaterialTheme.typography.titleSmall)
                slotLabels.forEachIndexed { i, label ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = slotIndex == i, enabled = !busy, onClick = { slotIndex = i })
                        Text(label, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                Text(trNow("Period", "Periode"), style = MaterialTheme.typography.titleSmall)
                periodLabels.forEachIndexed { i, label ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = periodIndex == i, enabled = !busy, onClick = { periodIndex = i })
                        Text(label, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (busy) CircularProgressIndicator(modifier = Modifier.padding(top = 8.dp))
                if (status.isNotEmpty()) {
                    Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    busy = true
                    status = ""
                    scope.launch {
                        val slot = when (slotIndex) {
                            1 -> SensorSlot.A
                            2 -> SensorSlot.B
                            else -> null
                        }
                        val outcome = runCatching { GlucoseCsvExporter.export(context, slot, periodDays[periodIndex]) }
                        val result = outcome.getOrNull()
                        if (result?.file == null) {
                            status = if (outcome.isFailure) {
                                trNow("Failed: ${outcome.exceptionOrNull()?.message}", "Mislukt: ${outcome.exceptionOrNull()?.message}")
                            } else {
                                trNow("No readings in this period.", "Geen metingen in deze periode.")
                            }
                        } else {
                            val file = requireNotNull(result.file)
                            val shared = runCatching {
                                val uri = FileProvider.getUriForFile(context, "${BuildConfig.APPLICATION_ID}.fileprovider", file)
                                val send = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/csv"
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(
                                    Intent.createChooser(send, trNow("Share CSV file", "CSV-bestand delen"))
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                            status = if (shared.isSuccess) {
                                trNow(
                                    "${result.rows} readings, ${result.fingersticksPlaced} fingersticks.",
                                    "${result.rows} metingen, ${result.fingersticksPlaced} vingerprikken."
                                )
                            } else {
                                trNow("Could not open the share menu: ${shared.exceptionOrNull()?.message}", "Delen niet gelukt: ${shared.exceptionOrNull()?.message}")
                            }
                        }
                        busy = false
                    }
                }
            ) { Text(trNow("Create and share", "Maken en delen")) }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text(trNow("Close", "Sluiten")) }
        }
    )
}
