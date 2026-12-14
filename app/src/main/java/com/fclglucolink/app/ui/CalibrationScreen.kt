package com.fclglucolink.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.saveable.rememberSaveable
import com.fclglucolink.app.calibration.MANUAL_OFFSET_MAX_MMOL
import com.fclglucolink.app.calibration.MANUAL_SLOPE_MAX
import com.fclglucolink.app.calibration.MANUAL_SLOPE_MIN
import com.fclglucolink.app.calibration.MANUAL_SLOPE_PIVOT_MGDL
import com.fclglucolink.app.calibration.ManualCalibration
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fclglucolink.app.calibration.CalibrationEntry
import com.fclglucolink.app.calibration.CalibrationEntryOutcome
import com.fclglucolink.app.calibration.CalibrationFit
import com.fclglucolink.app.calibration.CalibrationMode
import com.fclglucolink.app.calibration.CalibrationStore
import com.fclglucolink.app.calibration.FingerstickListEntry
import com.fclglucolink.app.calibration.PendingCalibration
import com.fclglucolink.app.calibration.PendingCalibrationQueue
import com.fclglucolink.app.calibration.SplineFit
import com.fclglucolink.app.calibration.evaluateNewCalibrationEntry
import com.fclglucolink.app.calibration.fitLinearCalibration
import com.fclglucolink.app.calibration.fitSplineCalibration
import com.fclglucolink.app.calibration.selectUsableEntries
import com.fclglucolink.app.calibration.AutoSkipReason
import com.fclglucolink.app.calibration.effectiveWeight
import com.fclglucolink.app.calibration.TIME_DECAY_FLOOR
import com.fclglucolink.app.data.AppSettings
import com.fclglucolink.app.data.GlucoseReadingStore
import com.fclglucolink.app.sensor.SensorSlot
import com.fclglucolink.app.sensor.SensorType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * ============================================================================
 * FCLGlucoLink — kalibratiescherm (ronde 43)
 * ============================================================================
 *
 * 05/08/2026 (editor, RONDE 43 — op verzoek, vergelijkbaar met AAPS's eigen
 * spline-kalibratiescherm) — bewust GEEN
 * ViewModel-laag (dit project gebruikt die nergens, zie SettingsScreen.kt/
 * SimulatorSetupScreen.kt: gewoon `remember`/`collectAsState`/`scope.launch`
 * rechtstreeks in de Composable) — en bewust ÉÉN scherm voor zowel lineair
 * als spline (geen twee losse schermen/plugins), met een modus-schakelaar
 * bovenin die precies bepaalt welke van CalibrationEngine's twee paden
 * gebruikt wordt. Geen "Log sensor change"-knop (op expliciet verzoek).
 *
 * 11/08/2026 (editor, RONDE 90, CORRECTIE op de kdoc-zin hierboven die tot
 * deze ronde nog stond) — de kalibratiedata van de vorige sensor wordt NIET
 * meer automatisch GEWIST bij een nieuwe sensor-sessie (CalibrationStore.
 * clearAll() wordt sindsdien nergens meer automatisch aangeroepen, zie dat
 * bestand's eigen Ronde-90-kdoc) — in plaats daarvan wordt oudere data
 * simpelweg niet meer OPGEHAALD voor de nieuwe sessie, via [sinceMs]
 * hieronder (blijft intact voor eventuele toekomstige historie/de andere
 * slot). 22/08/2026 (editor, RONDE 122) — zie
 * AppSettings.effectiveSensorSessionStartedAtMs()'s kdoc voor een kritieke
 * fix van [sinceMs] zelf: tot die ronde gebruikte dit scherm de generieke,
 * NOOIT-per-fysieke-sensor-herziene getOrInitSensorStartedAtMs(), waardoor
 * vingerprikken van een VORIGE fysieke sensor (van hetzelfde type) na een
 * nieuwe-sensor-start gewoon bleven meetellen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CalibrationScreen(onBack: () -> Unit, slot: SensorSlot = SensorSlot.A) {
    val context = LocalContext.current
    val settings = remember { AppSettings(context) }
    val calibrationStore = remember { CalibrationStore(context) }
    val readingStore = remember { GlucoseReadingStore(context) }
    val scope = rememberCoroutineScope()
    // 26/09/2026 (editor, RONDE 189) — addWarningText/addErrorText hieronder
    // worden gezet vanuit `scope.launch { ... }` (geen @Composable-context),
    // dus [tr] kan daar niet rechtstreeks aangeroepen worden — zelfde
    // patroon als SettingsScreen.kt's SendLogFilesDialog: [language] hier
    // WEL in @Composable-context lezen, `trNow` gebruikt die vastgelegde
    // waarde overal in deze functie, ook binnen `scope.launch { ... }`.
    val language = LocalAppLanguage.current
    fun trNow(en: String, nl: String): String = if (language == AppLanguage.DUTCH) nl else en

    // 10/08/2026 (editor, RONDE 79 — 2-sensoren-architectuur) — kalibratie is
    // nu VERPLICHT gescoped op het SensorType dat in [slot] draait (zie
    // CalibrationStore.kt's kdoc) — zonder gekozen sensor is er simpelweg
    // niets om te kalibreren, vandaar de lege-lijst-fallback hieronder i.p.v.
    // een crash/early-return (Composables mogen niet voorwaardelijk stoppen
    // vóór andere hooks/state, zie de rest van deze functie).
    val sensorType by settings.selectedSensor(slot).collectAsState(initial = null)

    // 11/08/2026 (editor, RONDE 90 — gedeelde vingerprik-database) — "Bij de
    // sensoren moeten uiteraard alleen die vingerprikken getoond worden die
    // kwa tijd na de sensor start liggen" — deze sessie's eigen sensor-
    // start-tijd, opgehaald zodra [sensorType] verandert (dus ook bij het
    // eerste tekenen van dit scherm).
    //
    // 22/08/2026 (editor, RONDE 122, CRITICAL FIX — zie
    // AppSettings.effectiveSensorSessionStartedAtMs()'s kdoc) — was
    // `settings.getOrInitSensorStartedAtMs(slot)`: de generieke sleutel die
    // alleen bij een sensor-TYPE-wissel gewist wordt, niet bij een nieuwe
    // FYSIEKE sensor van hetzelfde type. `effectiveSensorSessionStartedAtMs`
    // geeft voorrang aan de sensortype-specifieke, wél-per-fysieke-sensor
    // herziene waarde (Dexcom G6/CareSens Air), en valt alleen terug op de
    // generieke sleutel voor types zonder eigen tracking — nog steeds veilig
    // als suspend-aanroep, om dezelfde reden als voorheen (dit scherm is
    // alleen bereikbaar vanuit een tab MET een actieve sensor).
    var sinceMs by remember { mutableStateOf(0L) }
    LaunchedEffect(sensorType) {
        sinceMs = sensorType?.let { settings.effectiveSensorSessionStartedAtMs(slot, it) } ?: 0L
    }

    // remember() geeft één stabiele Flow-referentie i.p.v. bij elke
    // recompositie een nieuwe (calibrationStore.entries() is een
    // functie-aanroep, geen property) — voorkomt onnodige her-collects.
    //
    // 11/08/2026 (editor, RONDE 90) — [entries] blijft de AANGEVINKTE
    // deelverzameling (voedt de fit-wiskunde/grafiek, ongewijzigde vorm);
    // [listEntries] hieronder is nieuw en voedt de rijlijst met
    // aan/uitvinkjes (toont ELKE relevante rij, aangevinkt of niet).
    val entriesFlow = remember(calibrationStore, sensorType, sinceMs) {
        sensorType?.let { calibrationStore.entries(it, sinceMs) } ?: flowOf(emptyList())
    }
    val entries by entriesFlow.collectAsState(initial = emptyList())

    val listEntriesFlow = remember(calibrationStore, sensorType, sinceMs) {
        sensorType?.let { calibrationStore.listEntries(it, sinceMs) } ?: flowOf(emptyList())
    }
    val listEntries by listEntriesFlow.collectAsState(initial = emptyList())
    // 10/08/2026 (editor, RONDE 80, op verzoek na live-test — de offset moet
    // per slot gescheiden blijven i.p.v. gedeeld tussen slot A en B) — mode/offset zijn
    // nu per-slot (zie AppSettings.kt's kdoc), i.p.v. de oude globale
    // settings.calibrationMode/calibrationManualOffsetMmol properties.
    val mode by settings.calibrationMode(slot).collectAsState(initial = CalibrationMode.SPLINE)
    val manualFlow = remember(settings, slot, sinceMs) { settings.calibrationManual(slot, sinceMs) }
    val manual by manualFlow.collectAsState(initial = ManualCalibration())
    val manualOffsetMmol = manual.offsetMmol
    var manualTab by rememberSaveable { mutableStateOf(0) }
    // 13/08/2026 (editor, RONDE 104, Fase 1) — zie ui/Units.kt's
    // [GlucoseUnit]-kdoc. In Ronde 104 alleen gebruikt voor het invoerveld/
    // de rijlijst (AddCalibrationDialog/CalibrationEntryRow); in RONDE 105
    // uitgebreid naar de rest van dit scherm — OffsetSlider,
    // CalibrationScatterChart's as-labels, StatusCard's spline-melding, en
    // de delta-validatiemeldingen hieronder tonen nu ook allemaal de
    // gekozen eenheid. De OPSLAG blijft overal ongewijzigd mg/dL resp.
    // mmol/L (manualOffsetMmol, CalibrationValidation.kt's drempels) — zie
    // de kdoc's bij OffsetSlider/formatRatePer5Min voor waarom dat
    // bewust NIET meeverandert. README Ronde 104/105 voor de volledige
    // scope-afweging.
    val displayUnit by settings.displayUnit.collectAsState(initial = GlucoseUnit.MMOL)
    // 06/08/2026 (editor, RONDE 47, op verzoek om het invulscherm bij het
    // toevoegen van een calibratie alvast met de actuele sensorwaarde voor
    // te vullen) — de actuele ruwe sensorwaarde, voor het invoerscherm
    // hieronder. Zelfde `remember()`-reden als entriesFlow hierboven
    // (latestReading() is ook een functie-aanroep, geen property).
    //
    // 10/08/2026 (editor, RONDE 80, BUGFIX na live-melding over een
    // inconsistente delta/waarde-combinatie) — was ONGEFILTERD (`readingStore.
    // latestReading()`), dus de gecombineerde stream van BEIDE slots — zie
    // StatusScreen.kt's SlotStatusContent() kdoc voor de volledige uitleg
    // van dit type bug. Met Slot A (Dexcom, ~8,8 mmol/L) en Slot B
    // (simulator, ~6,8 mmol/L) allebei gelijktijdig actief pakte het
    // invoerscherm hier soms de LAATSTE binnengekomen meting van de ANDERE
    // slot als startwaarde, en zag de delta-validatie hieronder (regel 297)
    // hetzelfde mengsel — geen mg/dl-vs-mmol-eenheidsbug (CalibrationValidation.kt's
    // wiskunde is nagerekend en correct), gewoon twee sensoren door elkaar.
    //
    // 10/08/2026 (editor, RONDE 81, tweede BUGFIX, live-melding — als een
    // slot op geen sensor stond ingesteld toonde dit scherm alsnog data) —
    // `sensorType = sensorType` loste de EERSTE fix hierboven op (twee
    // gekozen sensoren door elkaar), maar liet een tweede, verwante staart
    // over: als `sensorType` zelf `null` is (deze slot heeft nog GEEN sensor
    // gekozen), behandelt GlucoseReadingStore `sensorType = null` als "geen
    // filter" — dus weer de VOLLE, gecombineerde stream van beide slots
    // i.p.v. terecht niets. Nu expliciet: alleen bij een echt gekozen
    // sensorType een query doen, anders een vaste lege/`null`-flow.
    // 28/08/2026 (editor, RONDE 153, CRITIEKE FIX) — was `sensorType = it`:
    // zie GlucoseReadingStore.kt's kdoc bij latestReading() voor de volledige
    // analyse. De null-guard op sensorType blijft ongewijzigd nodig.
    val latestReadingFlow = remember(readingStore, sensorType) {
        sensorType?.let { readingStore.latestReading(slot = slot) } ?: flowOf(null)
    }
    val latestReading by latestReadingFlow.collectAsState(initial = null)

    var selectedEntryId by remember { mutableStateOf<Long?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }
    // 06/08/2026 (editor, RONDE 47) — vastgezet op het moment dat de dialoog
    // OPENT (in de FAB's onClick hieronder), niet reactief herberekend
    // terwijl de dialoog al open staat — anders zou het startpunt onder de
    // vingers van de gebruiker kunnen verspringen als er precies dan een
    // nieuwe meting binnenkomt.
    // 13/08/2026 (editor, RONDE 104) — mg/dL i.p.v. mmol/L (99 mg/dL ≈ het
    // oude default van 5,5 mmol/L), zie AddCalibrationDialog()'s kdoc.
    var addDialogInitialMgdl by remember { mutableStateOf(99.0) }
    var addErrorText by remember { mutableStateOf<String?>(null) }
    // RONDE 292 (op verzoek: "ik wil de lijst kunnen sorteren op invoerdatum en op Bg waarde") —
    // 0 = datum (nieuwste eerst, het oude vaste gedrag), 1 = BG-waarde (oplopend). Puur de
    // weergave-volgorde van de "Automatisch"-lijst hieronder; raakt de fit/grafiek niet.
    var sortByValue by rememberSaveable { mutableStateOf(false) }
    // RONDE 297 — zie het oog-icoon in de topbalk hieronder: standaard (`false`) verbergen de
    // lijst EN de grafiek punten die onder de 10%-tijdvervalgrens zijn gezakt (zie kdoc verderop
    // bij [decayEligibleListEntries]); aangezet tonen beide weer alles.
    var showAllCalibrationPoints by rememberSaveable { mutableStateOf(false) }

    // Houd de selectie geldig — als de geselecteerde entry verwijderd is,
    // val terug op de meest recente (zelfde gedrag als AAPS's
    // SplineCalibrationViewModel.recomputeSuspend()).
    // 11/08/2026 (editor, RONDE 90) — tegen [listEntries] (ALLE relevante
    // rijen) i.p.v. alleen de aangevinkte [entries] — anders zou het
    // selecteren van een uitgevinkte rij in de lijst hieronder de selectie
    // meteen weer terugzetten naar de laatste aangevinkte.
    LaunchedEffect(listEntries) {
        if (selectedEntryId == null || listEntries.none { it.id == selectedEntryId }) {
            selectedEntryId = listEntries.lastOrNull()?.id
        }
    }

    val now = System.currentTimeMillis()
    // RONDE 241 — afwijkende punten worden automatisch overgeslagen (niet
    // opgeslagen, bij elke berekening opnieuw bepaald), zie
    // CalibrationEntrySelection.kt. De fits gebruiken alleen [usedEntries];
    // de rijlijst toont ook de overgeslagen punten, met de reden.
    val forcedIds by settings.calibrationForcedEntryIds.collectAsState(initial = emptySet())
    val selection = remember(entries, now, forcedIds) { selectUsableEntries(entries, now, forcedIds) }
    val usedEntries = selection.used
    val linearFit = remember(usedEntries, now) { fitLinearCalibration(usedEntries, now) }
    val splineResult = remember(usedEntries, now, mode) {
        if (mode == CalibrationMode.SPLINE) fitSplineCalibration(usedEntries, now) else null
    }
    val splineFit = splineResult?.fit

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(tr("Calibration", "Kalibratie")) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = tr("Back", "Terug"))
                    }
                },
                // 06/08/2026 (editor, RONDE 51, na live-melding dat de add-
                // calibration-knop over de rij met vingerprik-entries heen
                // stond) — was een Scaffold-`floatingActionButton` (vast
                // rechtsonder): de LazyColumn hieronder krijgt GEEN eigen
                // padding om ruimte voor zo'n FAB vrij te houden, dus zodra
                // de lijst lang genoeg was om de onderkant te raken, viel de
                // laatste rij letterlijk ONDER de FAB — precies het
                // gerapporteerde symptoom. Nu een gewone actie-knop in de
                // TopAppBar zelf (naast/na de terug-pijl, standaard
                // actions-plek rechtsboven) — daar is nooit scroll-inhoud
                // overheen te leggen, dus dit soort overlap kan hier
                // structureel niet meer voorkomen.
                actions = {
                    // RONDE 297 — zie [showAllCalibrationPoints]'s kdoc hierboven.
                    IconButton(onClick = { showAllCalibrationPoints = !showAllCalibrationPoints }) {
                        Icon(
                            if (showAllCalibrationPoints) Icons.Filled.Visibility else Icons.Filled.VisibilityOff,
                            contentDescription = if (showAllCalibrationPoints) {
                                tr("Hide faded-out points", "Vervaagde punten verbergen")
                            } else {
                                tr("Show all points", "Alle punten tonen")
                            }
                        )
                    }
                    IconButton(onClick = {
                        addErrorText = null
                        // 06/08/2026 (editor, RONDE 47) — startpunt van de
                        // dialoog: de actuele ruwe sensorwaarde (mmol), of de
                        // vorige waarde als er nog nooit een meting was — zie
                        // addDialogInitialMgdl's kdoc hierboven.
                        addDialogInitialMgdl = latestReading?.rawSensorMgdl ?: addDialogInitialMgdl
                        showAddDialog = true
                    }) {
                        Icon(Icons.Filled.Add, contentDescription = tr("Add calibration", "Kalibratie toevoegen"))
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = mode == CalibrationMode.LINEAR,
                    onClick = { scope.launch { settings.setCalibrationMode(slot, CalibrationMode.LINEAR) } },
                    shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2)
                ) { Text(tr("Linear", "Lineair")) }
                SegmentedButton(
                    selected = mode == CalibrationMode.SPLINE,
                    onClick = { scope.launch { settings.setCalibrationMode(slot, CalibrationMode.SPLINE) } },
                    shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2)
                ) { Text("Spline") }
            }

            // RONDE 245 — status is nu één regel i.p.v. een eigen kaart (meer ruimte voor de lijst).
            StatusLine(
                mode = mode,
                entries = entries,
                linearFit = linearFit,
                splineFit = splineFit,
                unit = displayUnit,
                splineFailureReason = splineResult?.reason
            )

            // RONDE 292 (BUGFIX, gevonden tijdens het bouwen van de vertraagde koppeling) —
            // [addWarningText] werd sinds RONDE 189 wel gezet maar nergens getoond (de dialoog sluit
            // meteen bij Accepted, dus er was geen zichtbare plek meer voor over). RONDE 292 loste dit
            // eerst op met een banner die na 5 seconden vanzelf verdween — op verzoek ("was te snel
            // weg om te lezen... ik denk dat de tekst moet blijven staan, of hij moet al in de lijst
            // staan") vervangen door RONDE 293's permanente pending-rij in de "Automatisch"-lijst
            // hieronder (zie [PendingCalibrationRow]) — die verdwijnt pas zodra de koppeling echt
            // klaar is, niet na een vaste tijd, en staat (via [PendingCalibrationQueue.pendingFlowFor])
            // vanzelf ook op de andere sensor's scherm als die kant nog bezig is.

            // 06/08/2026 (editor, RONDE 44, op verzoek om de grafiek iets
            // kleiner te maken zodat de lijst met waarden eronder iets groter
            // kan worden) — was 260.dp; nu 190.dp, samen met de nieuwe
            // .weight(1f) hieronder op de LazyColumn (die er voorheen niet
            // was — zonder weight kreeg de lijst gewoon zoveel ruimte als
            // 'm content nodig had, niet de daadwerkelijk resterende ruimte,
            // dus werd 'm nooit groter dan zijn eigen inhoud én kon 'm bij
            // veel entries buiten beeld vallen zonder zelf te scrollen).
            // RONDE 297 (op melding: tabtitel toonde 41 punten, de lijst eronder maar 14, de
            // grafiek liet de "verdwenen" 27 gewoon vervaagd zien) — hier eenmalig berekend (i.p.v.
            // verderop binnen de "Automatisch"-tak) zodat de tabtitel, de grafiek EN de lijst altijd
            // hetzelfde aantal/dezelfde punten tonen. [showAllCalibrationPoints] (oog-icoon in de
            // topbalk) is de enige uitzondering: zet 'm tijdelijk allemaal terug, inclusief de
            // vervaagde grafiekpunten — het vervalgedrag zelf (RONDE 292) blijft ongewijzigd, dit is
            // puur een weergavefilter.
            val weightContext = remember(listEntries) {
                listEntries.map { CalibrationEntry(it.id, it.timestampMs, it.fingerstickMgdl, it.sensorMgdlAtPairing) }
            }
            val decayEligibleListEntries = remember(listEntries, weightContext, now) {
                listEntries.filter { le ->
                    val asEntry = weightContext.first { it.id == le.id }
                    effectiveWeight(asEntry, weightContext, now) >= TIME_DECAY_FLOOR - 1e-9
                }
            }
            val countedListEntries = if (showAllCalibrationPoints) listEntries else decayEligibleListEntries

            CalibrationScatterChart(
                entries = entries,
                selectedEntryId = selectedEntryId,
                mode = mode,
                linearFit = linearFit,
                splineFit = splineFit,
                manualOffsetMgdl = manualOffsetMmol.mmolToMgdl(),
                manual = manual,
                inactive = listEntries.filter { !it.checked },
                skippedIds = selection.skipped.keys,
                now = now,
                unit = displayUnit,
                showDecayedPoints = showAllCalibrationPoints,
                decayEligibleIds = remember(decayEligibleListEntries) { decayEligibleListEntries.map { it.id }.toSet() },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(190.dp)
            )

            // RONDE 245 — twee tabbladen onder de grafiek: de vingerprikken
            // (automatisch) en de handmatige correcties bovenop die fit.
            TabRow(selectedTabIndex = manualTab) {
                Tab(
                    selected = manualTab == 0,
                    onClick = { manualTab = 0 },
                    text = { Text(tr("Automatic (${countedListEntries.size})", "Automatisch (${countedListEntries.size})")) }
                )
                Tab(
                    selected = manualTab == 1,
                    onClick = { manualTab = 1 },
                    text = { Text(tr("Manual", "Handmatig")) }
                )
            }

            if (manualTab == 1) {
                ManualCorrectionPanel(
                    mode = mode,
                    manual = manual,
                    unit = displayUnit,
                    onChange = { value -> scope.launch { settings.setCalibrationManual(slot, sinceMs, value) } },
                    modifier = Modifier.weight(1f)
                )
            } else {
            // RONDE 292 — punten waarvan het (eventueel door redundantie versneld) tijdverval onder
            // de vaste 10%-ondergrens is gezakt, worden hier niet meer getoond — optie (a): puur een
            // weergavefilter, de rij blijft intact in de database en komt vanzelf terug zodra het
            // gewicht weer boven de 10% zou komen (bv. als een nieuwer punt in hetzelfde gebied wordt
            // uitgevinkt). Punten die nog gewoon op de normale 10%-ondergrens staan (oud maar niet
            // overbodig) blijven zichtbaar — vandaar de kleine marge in de vergelijking hieronder.
            // RONDE 297 — [decayEligibleListEntries]/[countedListEntries] hierboven berekend, hier
            // alleen nog de weergavevolgorde toepassen.
            val visibleListEntries = remember(countedListEntries, sortByValue) {
                if (sortByValue) countedListEntries.sortedBy { it.sensorMgdlAtPairing }
                else countedListEntries.sortedByDescending { it.timestampMs }
            }
            // RONDE 293 (op verzoek: "de tekst over een pending vingerprik moet blijven staan, of
            // hij moet al in de lijst staan... bij beide sloten") — reactieve lijst van nog niet
            // afgeronde vingerprikken die DEZE slot raken, als herkomst- óf als andere-kant. Blijft
            // dus ook zichtbaar op dit scherm als de vingerprik op de ANDERE slot is ingevoerd maar
            // hier nog op een koppelmoment wacht.
            val pendingForSlot by remember(slot) { PendingCalibrationQueue.pendingFlowFor(slot) }
                .collectAsState(initial = emptyList())
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = !sortByValue,
                    onClick = { sortByValue = false },
                    shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                    label = { Text(tr("Date", "Datum")) }
                )
                SegmentedButton(
                    selected = sortByValue,
                    onClick = { sortByValue = true },
                    shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                    label = { Text(tr("BG value", "BG-waarde")) }
                )
            }
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                items(pendingForSlot, key = { "pending-${it.id}" }) { pending ->
                    PendingCalibrationRow(pending = pending, slot = slot, unit = displayUnit)
                }
                items(visibleListEntries, key = { it.id }) { entry ->
                    // 06/08/2026 (editor, RONDE 44, op verzoek om naast de
                    // stick- en sensorwaarde ook de gekalibreerde waarde in
                    // de lijst te tonen) — dezelfde
                    // curve-selectielogica als de grafiek hieronder
                    // (activeCalibratedMgdl(), gedeeld zodat de grafieklijn
                    // en deze kolom nooit uit elkaar kunnen lopen), toegepast
                    // op de RUWE sensorwaarde die bij deze entry hoort.
                    val calibratedMgdl = activeCalibratedMgdl(
                        sensorMgdl = entry.sensorMgdlAtPairing,
                        mode = mode,
                        linearFit = linearFit,
                        splineFit = splineFit,
                        manualOffsetMgdl = manualOffsetMmol.mmolToMgdl(),
                        manual = manual
                    )
                    CalibrationEntryRow(
                        entry = entry,
                        calibratedMgdl = calibratedMgdl,
                        selected = entry.id == selectedEntryId,
                        autoSkipReason = if (entry.checked) selection.skipped[entry.id] else null,
                        unit = displayUnit,
                        onSelect = { selectedEntryId = entry.id },
                        onToggleChecked = { checked ->
                            scope.launch {
                                if (checked && entry.checked) {
                                    // RONDE 243 — het punt staat in de database al aan
                                    // maar wordt automatisch overgeslagen (het vinkje
                                    // werd daarom leeg getoond): nu verplicht meetellen.
                                    settings.setCalibrationEntryForced(entry.id, true)
                                } else {
                                    if (!checked) settings.setCalibrationEntryForced(entry.id, false)
                                    calibrationStore.setIncluded(entry.id, isOrigin = entry.enteredOnThisSensor, included = checked)
                                }
                            }
                        },
                        onDelete = { scope.launch { calibrationStore.delete(entry.id) } }
                    )
                }
            }
            }
        }
    }

    if (showAddDialog) {
        AddCalibrationDialog(
            initialMgdl = addDialogInitialMgdl,
            unit = displayUnit,
            onDismiss = { showAddDialog = false },
            onConfirm = { fingerstickMgdl ->
                scope.launch {
                    val since = System.currentTimeMillis() - 15L * 60_000L
                    // 10/08/2026 (editor, RONDE 80, BUGFIX — zelfde bugklasse
                    // als latestReadingFlow hierboven) — was ongefilterd,
                    // moet gescoped zijn op deze slot's eigen sensor, anders
                    // wordt de delta-validatie hieronder gevoed met een
                    // mengsel van twee sensoren's onafhankelijke waarden.
                    //
                    // 10/08/2026 (editor, RONDE 81, tweede BUGFIX) — zelfde
                    // null-staart als latestReadingFlow hierboven: `sensorType
                    // = sensorType` loste het EERSTE mengsel-probleem op, maar
                    // als [sensorType] zelf `null` is (geen sensor gekozen
                    // voor deze slot) behandelde GlucoseReadingStore dat nog
                    // steeds als "geen filter" — nu expliciet leeg bij een
                    // niet-gekozen sensor (kan in de praktijk sowieso niet
                    // gebeuren dat de dialoog hier open staat zonder gekozen
                    // sensor, zie de sensorType?.let hieronder bij Accepted,
                    // maar defensief consistent met latestReadingFlow).
                    // 28/08/2026 (editor, RONDE 153, CRITIEKE FIX) — was
                    // `sensorType = type`: zie GlucoseReadingStore.kt's kdoc
                    // bij recentReadings() voor de volledige analyse.
                    val recentRaw = sensorType?.let {
                        readingStore.recentReadings(hours = 1, slot = slot).first()
                    }.orEmpty()
                        .filter { it.timestampMs >= since }
                        .map { it.timestampMs to it.rawSensorMgdl }
                    // 11/08/2026 (editor, RONDE 90 — gedeelde vingerprik-database), herzien RONDE 293
                    // (op verzoek: "ik denk dat het beter is om... de waarde bij beide sensoren...
                    // direct te koppelen") — de ANDERE, gelijktijdig actieve slot's sensortype wordt
                    // hier nog opgezocht (nodig om straks te weten OF er een tweede sensor is), maar
                    // zijn sensorwaarde wordt niet meer hier, opportunistisch, gegrepen. In plaats
                    // daarvan loopt die kant voortaan door PRECIES dezelfde vertraagde koppeling als
                    // de herkomst-sensor (zie [PendingCalibrationResolver]'s kdoc) — elke kant zijn
                    // eigen cadans, eigen delta-poort, eigen eventuele doorschuif-poging.
                    val otherSlot = if (slot == SensorSlot.A) SensorSlot.B else SensorSlot.A
                    val otherSensorType = settings.selectedSensor(otherSlot).first()
                    // RONDE 292 (op verzoek: vertraagde koppeling i.p.v. direct aan de huidige
                    // meting koppelen) — deze controle dient nu ALLEEN nog om vast te stellen of de
                    // sensor recent genoeg iets heeft gestuurd om straks iets aan te kunnen koppelen
                    // (anders is wachten zinloos). De eigenlijke delta-poort (BG veranderde op dat
                    // moment te snel) wordt niet meer HIER getoetst — dat gebeurt pas bij het
                    // daadwerkelijke koppelmoment, een paar minuten later, in
                    // [PendingCalibrationResolver] (zie dat bestand's kdoc). Zo kan een vingerprik nu
                    // ook tijdens een iets grotere stijging/daling ingevoerd worden: de poort wordt
                    // pas toegepast op het LATERE, echte koppelmoment, niet op dit invoermoment.
                    val outcome = evaluateNewCalibrationEntry(
                        now = System.currentTimeMillis(),
                        recentRawReadings = recentRaw,
                        activeFit = splineFit?.linearFallback ?: linearFit
                    )
                    when (outcome) {
                        is CalibrationEntryOutcome.Accepted, is CalibrationEntryOutcome.RejectedDeltaTooHigh -> {
                            // 10/08/2026 (editor, RONDE 79) — geen sensor gekozen voor
                            // deze slot -> er is niets om aan te koppelen, negeer stil
                            // (kan in de praktijk niet gebeuren: dit scherm is alleen
                            // bereikbaar vanuit een tab met een actieve sensor).
                            sensorType?.let { type ->
                                PendingCalibrationQueue.enqueue(
                                    slot = slot,
                                    createdAtMs = System.currentTimeMillis(),
                                    fingerstickMgdl = fingerstickMgdl,
                                    sensorType = type,
                                    otherSlot = otherSensorType?.let { otherSlot },
                                    otherSensorType = otherSensorType
                                )
                            }
                            // RONDE 293 — geen losse bevestigingstekst meer hier: de vingerprik
                            // verschijnt meteen zelf als pending-rij in de "Automatisch"-lijst (zie
                            // [PendingCalibrationRow]), op BEIDE sloten als er een tweede sensor is.
                            showAddDialog = false
                        }
                        CalibrationEntryOutcome.RejectedNoRecentReading -> {
                            addErrorText = trNow(
                                "No sensor reading in the last 10 minutes to pair this with — try again once a fresh value has come in.",
                                "Geen sensormeting in de laatste 10 minuten om dit aan te koppelen — probeer opnieuw zodra er een nieuwe waarde is binnengekomen."
                            )
                        }
                    }
                }
            },
            errorText = addErrorText
        )
    }
}

@Composable
private fun StatusLine(
    mode: CalibrationMode,
    entries: List<CalibrationEntry>,
    linearFit: com.fclglucolink.app.calibration.CalibrationFit?,
    splineFit: SplineFit?,
    splineFailureReason: com.fclglucolink.app.calibration.SplineFailureReason?,
    // 13/08/2026 (editor, RONDE 105, op verzoek om ook de kalibratiewaarden
    // op het scherm in mg/dL weer te geven) — de
    // "knot at 6.0 mmol/L"-tekst is een vaste, niet-instelbare parameter van
    // SplineCalibrationMath.kt (het knikpunt van de spline-fit), maar de
    // MELDING zelf hoort net als al het andere op-het-scherm-getal de
    // gekozen weergave-eenheid te volgen — 6.0 mmol/L is hardcoded hier
    // omdat het de spline-wiskunde zelf is (die blijft ongewijzigd), alleen
    // de tekst zet 'm nu om naar mg/dL indien gekozen.
    unit: GlucoseUnit
) {
    val splineKnotMmol = 6.0
    val statusText = when {
        entries.isEmpty() -> tr(
            "No calibration entries yet — only the manual offset (if any) is applied.",
            "Nog geen kalibratiewaarden — alleen de handmatige offset (indien ingesteld) wordt toegepast."
        )
        mode == CalibrationMode.SPLINE && splineFit != null ->
            tr(
                "Spline calibration applied (knot at ${splineKnotMmol.mmolToMgdl().formatForDisplayWithUnit(unit)}).",
                "Spline-kalibratie toegepast (knikpunt bij ${splineKnotMmol.mmolToMgdl().formatForDisplayWithUnit(unit)})."
            )
        mode == CalibrationMode.SPLINE && splineFit == null ->
            tr(
                "Spline not available yet (${splineFailureReason?.let { reasonText(it) } ?: "not enough data"}) — using linear.",
                "Spline nog niet beschikbaar (${splineFailureReason?.let { reasonText(it) } ?: "onvoldoende data"}) — lineair wordt gebruikt."
            )
        linearFit != null && linearFit.isApplicable -> tr("Linear calibration applied.", "Lineaire kalibratie toegepast.")
        else -> tr(
            "Not enough data for a reliable fit yet — using the manual offset only.",
            "Nog onvoldoende data voor een betrouwbare curve — alleen de handmatige offset wordt gebruikt."
        )
    }
    Text(statusText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
}

@Composable
private fun reasonText(reason: com.fclglucolink.app.calibration.SplineFailureReason): String = when (reason) {
    com.fclglucolink.app.calibration.SplineFailureReason.TOO_FEW_ENTRIES -> tr("need at least 4 entries", "minstens 4 waarden nodig")
    com.fclglucolink.app.calibration.SplineFailureReason.NOT_MONOTONE -> tr("curve would not be monotone", "curve zou niet monotoon zijn")
}

// 13/08/2026 (editor, RONDE 105) — de OPSLAG (manualOffsetMmol, via
// settings.calibrationManualOffsetMmol) blijft bewust mmol-gebaseerd, exact
// zoals ervoor — dat voedt rechtstreeks activeCalibratedMgdl() en dus wat
// er via AAPS gedoseerd wordt, en die opslag-representatie hoort niet
// stilzwijgend te wijzigen met een UI-instelling. Alleen de WEERGAVE (het
// getal naast "Manual offset" én de Slider's zichtbare bereik/stapgrootte/
// positie) wordt hier omgezet naar de gekozen eenheid, precies aan de
// randen van deze Composable — [onChange] levert nog steeds gewoon mmol op.
private fun formatOffsetLabel(manualOffsetMmol: Double, unit: GlucoseUnit): String {
    val sign = if (manualOffsetMmol >= 0) "+" else ""
    return when (unit) {
        GlucoseUnit.MGDL -> "%s%.1f mg/dL".format(sign, manualOffsetMmol.mmolToMgdl())
        GlucoseUnit.MMOL -> "%s%.2f mmol/L".format(sign, manualOffsetMmol)
    }
}

@Composable
private fun ManualCorrectionPanel(
    mode: CalibrationMode,
    manual: ManualCalibration,
    unit: GlucoseUnit,
    onChange: (ManualCalibration) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        val rangeMmol = MANUAL_OFFSET_MAX_MMOL
        val rangeDisplay = if (unit == GlucoseUnit.MGDL) rangeMmol.mmolToMgdl().toFloat() else rangeMmol.toFloat()
        val stepDisplay = if (unit == GlucoseUnit.MGDL) 1.0f else 0.05f
        val offsetDisplay = if (unit == GlucoseUnit.MGDL) manual.offsetMmol.mmolToMgdl().toFloat() else manual.offsetMmol.toFloat()
        ManualSliderRow(
            label = tr("Offset (shift)", "Offset (verschuiving)"),
            valueText = formatOffsetLabel(manual.offsetMmol, unit),
            value = offsetDisplay,
            range = -rangeDisplay..rangeDisplay,
            steps = (((2f * rangeDisplay) / stepDisplay).roundToInt() - 1),
            onChange = { newDisplay ->
                val newMmol = if (unit == GlucoseUnit.MGDL) newDisplay.toDouble().mgdlToMmol() else newDisplay.toDouble()
                onChange(manual.copy(offsetMmol = newMmol))
            }
        )
        if (mode == CalibrationMode.LINEAR) {
            ManualSliderRow(
                label = tr("Slope", "Helling"),
                valueText = formatSlope(manual.slope),
                value = manual.slope.toFloat(),
                range = MANUAL_SLOPE_MIN.toFloat()..MANUAL_SLOPE_MAX.toFloat(),
                steps = 39,
                onChange = { onChange(manual.copy(slope = it.toDouble())) }
            )
        } else {
            ManualSliderRow(
                label = tr("Slope, low part", "Helling, laag deel"),
                valueText = formatSlope(manual.slopeLow),
                value = manual.slopeLow.toFloat(),
                range = MANUAL_SLOPE_MIN.toFloat()..MANUAL_SLOPE_MAX.toFloat(),
                steps = 39,
                onChange = { onChange(manual.copy(slopeLow = it.toDouble())) }
            )
            ManualSliderRow(
                label = tr("Slope, high part", "Helling, hoog deel"),
                valueText = formatSlope(manual.slopeHigh),
                value = manual.slopeHigh.toFloat(),
                range = MANUAL_SLOPE_MIN.toFloat()..MANUAL_SLOPE_MAX.toFloat(),
                steps = 39,
                onChange = { onChange(manual.copy(slopeHigh = it.toDouble())) }
            )
        }
        Text(
            if (mode == CalibrationMode.LINEAR) {
                tr(
                    "Applied on top of the fingerstick fit, also without fingersticks. The slope turns around 100 mg/dL. Everything resets when a new sensor starts.",
                    "Komt bovenop de vingerprik-fit, ook zonder vingerprikken. De helling draait om 5,6 mmol/L (100 mg/dL). Alles wordt gereset bij een nieuwe sensor."
                )
            } else {
                tr(
                    "Applied on top of the fingerstick fit, also without fingersticks. Low and high slope turn around the knot of the curve. Everything resets when a new sensor starts.",
                    "Komt bovenop de vingerprik-fit, ook zonder vingerprikken. Lage en hoge helling draaien om het knikpunt van de curve. Alles wordt gereset bij een nieuwe sensor."
                )
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.secondary
        )
        TextButton(onClick = { onChange(ManualCalibration()) }) { Text(tr("Reset all", "Alles terugzetten")) }
    }
}

private fun formatSlope(slope: Double): String = "%.2f×".format(slope)

@Composable
private fun ManualSliderRow(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    onChange: (Float) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(valueText, style = MaterialTheme.typography.bodyMedium)
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
            steps = steps
        )
    }
}

/**
 * 06/08/2026 (editor, RONDE 44) — [calibratedMgdl]: de waarde die de op dit
 * moment ACTIEVE curve (zie activeCalibratedMgdl() hieronder — dezelfde
 * functie als de grafiek gebruikt) teruggeeft voor de ruwe sensorwaarde van
 * deze entry. Nuttig om te zien hoe goed de huidige fit deze specifieke
 * historische vingerprik nog benadert.
 *
 * 11/08/2026 (editor, RONDE 90 — gedeelde vingerprik-database) — [entry] is
 * nu een [FingerstickListEntry] (i.p.v. [CalibrationEntry]): toont ELKE
 * relevante rij, aangevinkt of niet, met een expliciet vinkje
 * ([onToggleChecked]) i.p.v. impliciet "aanwezig = meegeteld". "Entered
 * here" verschijnt bij een herkomst-rij (ter info, verandert niets aan de
 * bediening — ook die rij kan uitgevinkt worden).
 */
@Composable
private fun CalibrationEntryRow(
    entry: FingerstickListEntry,
    calibratedMgdl: Double,
    selected: Boolean,
    // RONDE 241 — null = de waarde telt mee; anders de reden dat ze automatisch
    // wordt overgeslagen (het vinkje van de gebruiker blijft ongemoeid).
    autoSkipReason: AutoSkipReason?,
    // 13/08/2026 (editor, RONDE 104) — zie ui/Units.kt's [GlucoseUnit]-kdoc.
    unit: GlucoseUnit,
    onSelect: () -> Unit,
    onToggleChecked: (Boolean) -> Unit,
    onDelete: () -> Unit
) {
    val timeFormat = remember { SimpleDateFormat("MM/dd HH:mm", Locale.getDefault()) }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect),
        colors = CardDefaults.cardColors(
            containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // RONDE 243 — een automatisch overgeslagen punt toont een leeg vinkje (het telt immers niet mee);
            // aanvinken dwingt het er toch in.
            Checkbox(checked = entry.checked && autoSkipReason == null, onCheckedChange = onToggleChecked)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 4.dp)
                    .alpha(if (autoSkipReason != null) 0.5f else 1f)
            ) {
                Text(
                    timeFormat.format(Date(entry.timestampMs)) + if (entry.enteredOnThisSensor) "" else tr("  (also seen on other sensor)", "  (ook gezien op andere sensor)"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary
                )
                Text(
                    "stick ${entry.fingerstickMgdl.formatForDisplay(unit)}   " +
                        "sensor ${entry.sensorMgdlAtPairing.formatForDisplay(unit)}   " +
                        "cal ${calibratedMgdl.formatForDisplay(unit)}",
                    style = MaterialTheme.typography.bodyMedium
                )
                if (autoSkipReason != null) {
                    Text(
                        when (autoSkipReason) {
                            AutoSkipReason.OUTLIER -> tr("Skipped automatically: does not fit the other values (tick to include anyway)", "Automatisch overgeslagen: past niet bij de andere waarden (vink aan om toch mee te nemen)")
                            AutoSkipReason.BEFORE_SHIFT -> tr("Skipped automatically: newer values show a different curve (tick to include anyway)", "Automatisch overgeslagen: nieuwere waarden wijzen op een andere curve (vink aan om toch mee te nemen)")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Filled.Delete, contentDescription = tr("Delete", "Verwijderen"))
            }
        }
    }
}

/**
 * RONDE 293 (op verzoek: "de tekst over een pending vingerprik moet blijven staan, of hij moet
 * al in de lijst staan met een andere kleur en de tekst dat hij pending is. Hou zoudan denk ik
 * gelijk bij beide slots moeten staan als pending") — toont een nog niet afgeronde vingerprik
 * bovenaan de "Automatisch"-lijst, met een duidelijk afwijkende kleur (tertiaryContainer i.p.v.
 * de normale surface/primaryContainer van [CalibrationEntryRow]) zolang [PendingCalibrationQueue]
 * 'm nog vasthoudt. [slot] bepaalt alleen welke KANT ([pending].origin of [pending].other) van
 * toepassing is op dit scherm — bij een tweede sensor staat dezelfde pending-vingerprik dus op
 * beide sloten, elk met zijn eigen voortgang.
 */
@Composable
private fun PendingCalibrationRow(pending: PendingCalibration, slot: SensorSlot, unit: GlucoseUnit) {
    val timeFormat = remember { SimpleDateFormat("MM/dd HH:mm", Locale.getDefault()) }
    val mySide = if (pending.origin.slot == slot) pending.origin else pending.other
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            Text(
                timeFormat.format(Date(pending.createdAtMs)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer
            )
            Text(
                tr("Pending", "In behandeling") + " — stick ${pending.fingerstickMgdl.formatForDisplay(unit)}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onTertiaryContainer
            )
            Text(
                if (mySide.shiftAttempted) {
                    tr(
                        "Waiting for a slightly later reading (BG changed too fast just now)",
                        "Wacht op een iets latere meting (BG veranderde net te snel)"
                    )
                } else {
                    tr(
                        "Waiting a few minutes for a sensor reading to pair with",
                        "Wacht een paar minuten op een sensormeting om aan te koppelen"
                    )
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer
            )
        }
    }
}

/**
 * 06/08/2026 (editor, RONDE 47, op verzoek om het invulscherm bij het
 * toevoegen van een calibratie alvast met de sensorwaarde voor te vullen,
 * met een plus/min-knop om die naar de vingerprikwaarde bij te stellen om
 * typefouten te voorkomen) — [initialMmol] (de
 * actuele ruwe sensorwaarde, zie CalibrationScreen()'s FAB-onClick) staat
 * meteen in het veld, en de +/− knoppen tikken in stappen van 0,1 mmol/L
 * (dezelfde precisie als elders in de app, zie formatMmol()) naar de
 * werkelijke meterwaarde toe — typen vanaf nul (en dus élk cijfer zelf
 * moeten invoeren) is foutgevoeliger dan een paar keer bijstellen vanaf een
 * al-bijna-juist startpunt. Het tekstveld blijft ook gewoon direct
 * bewerkbaar (bv. voor een grotere sprong).
 */
@Composable
private fun AddCalibrationDialog(
    initialMgdl: Double,
    // 13/08/2026 (editor, RONDE 104, op verzoek om de eenheidtoggle ook te
    // laten gelden voor invoervelden zoals vingerprik) — het veld toont/parseert nu
    // in de gekozen eenheid; intern werkt deze dialoog nog steeds in mg/dL
    // (net als de rest van de app na deze ronde), [onConfirm] levert dus nu
    // meteen mg/dL op i.p.v. het vroegere mmol/L + een aparte mmolToMgdl()-
    // omzetting bij de aanroeper (CalibrationScreen()'s onConfirm-blok).
    unit: GlucoseUnit,
    onDismiss: () -> Unit,
    onConfirm: (fingerstickMgdl: Double) -> Unit,
    errorText: String?
) {
    var text by remember { mutableStateOf(initialMgdl.formatForDisplay(unit)) }
    // Stapgrootte in de weergave-eenheid: 0,1 mmol/L (ongewijzigd) resp.
    // 2 mg/dL (vergelijkbare fijnheid — 0,1 mmol/L ≈ 1,8 mg/dL).
    val step = if (unit == GlucoseUnit.MGDL) 2.0 else 0.1
    val minValue = if (unit == GlucoseUnit.MGDL) 2.0 else 0.1
    fun adjust(delta: Double) {
        val current = text.trim().replace(',', '.').toDoubleOrNull() ?: initialMgdl.formatForDisplay(unit).toDouble()
        val next = (current + delta).coerceAtLeast(minValue)
        text = if (unit == GlucoseUnit.MGDL) "%.0f".format(next) else "%.1f".format(next)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Add calibration", "Kalibratie toevoegen")) },
        text = {
            Column {
                Text(tr("Fingerstick value (${unit.suffix})", "Vingerprikwaarde (${unit.suffix})"), style = MaterialTheme.typography.bodySmall)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    IconButton(onClick = { adjust(-step) }) {
                        Icon(Icons.Filled.Remove, contentDescription = tr("Decrease", "Verlagen"))
                    }
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = { adjust(step) }) {
                        Icon(Icons.Filled.Add, contentDescription = tr("Increase", "Verhogen"))
                    }
                }
                if (errorText != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(errorText, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val mgdl = text.parseToMgdl(unit)
                if (mgdl != null && mgdl > 0) onConfirm(mgdl)
            }) { Text(tr("Add", "Toevoegen")) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(tr("Cancel", "Annuleren")) }
        }
    )
}

/**
 * 06/08/2026 (editor, RONDE 44) — de curve-selectielogica die zowel de
 * grafiek (CalibrationScatterChart, bemonsterd over het hele venster) als de
 * "cal"-kolom in de entry-lijst (CalibrationEntryRow, één punt) gebruiken —
 * één functie zodat die twee weergaves nooit uit elkaar kunnen lopen.
 * Zelfde beslisboom als CalibrationEngine.computeCalibration(): spline
 * eerst (alleen in SPLINE-modus, als er een fit is), anders lineair (als
 * toepasbaar), anders puur de handmatige offset — precies zoals hier al
 * impliciet stond in de vorige, alleen-in-de-grafiek-levende curveFn, nu
 * verplaatst zodat 'm ook buiten de Canvas bruikbaar is. Geeft (i.t.t. de
 * oude curveFn) altijd een waarde terug, nooit null — bij géén bruikbare fit
 * gewoon identiteit + offset, zoals CalibrationEngine dat ook doet.
 */
// 13/08/2026 (editor, RONDE 105) — de delta-validatie (CalibrationValidation.kt,
// evaluateNewCalibrationEntry()) rekent intern in mmol/L per 5 min (die
// wiskunde/drempel wordt hier NIET aangeraakt) — deze functie zet alleen de
// gemelde snelheid om naar de gekozen weergave-eenheid; het is een pure
// schaalfactor-omzetting (geen offset, zoals bij een absolute BG-waarde),
// dus mmolToMgdl()/mgdlToMmol() zijn hier net zo geldig op een snelheid als
// op een concentratie.
private fun formatRatePer5Min(rateMmolPer5Min: Double, unit: GlucoseUnit): String = when (unit) {
    GlucoseUnit.MGDL -> "%.1f mg/dL per 5 min".format(rateMmolPer5Min.mmolToMgdl())
    GlucoseUnit.MMOL -> "%.2f mmol/L per 5 min".format(rateMmolPer5Min)
}

private fun activeCalibratedMgdl(
    sensorMgdl: Double,
    mode: CalibrationMode,
    linearFit: CalibrationFit?,
    splineFit: SplineFit?,
    manualOffsetMgdl: Double,
    manual: ManualCalibration
): Double {
    val base = when {
        mode == CalibrationMode.SPLINE && splineFit != null -> splineFit.apply(sensorMgdl, manualOffsetMgdl)
        linearFit != null && linearFit.isApplicable -> linearFit.slope * sensorMgdl + linearFit.offset + manualOffsetMgdl
        else -> sensorMgdl + manualOffsetMgdl
    }
    // RONDE 245 — zelfde stap als CalibrationEngine.computeCalibration().
    val pivot = if (mode == CalibrationMode.SPLINE) splineFit?.knotY ?: MANUAL_SLOPE_PIVOT_MGDL else MANUAL_SLOPE_PIVOT_MGDL
    return manual.applySlopes(base, mode, pivot)
}

/**
 * 05/08/2026 (editor, RONDE 43) — Canvas-scatterplot: vingerprik-vs-
 * sensorwaarde-punten, de diagonale referentielijn (y=x), en de actief
 * gefitte curve (lineair of spline, afhankelijk van [mode]). Bewust een
 * lichte, zelfgetekende Canvas i.p.v. MPAndroidChart's CombinedChart hier
 * (dat project gebruikt MPAndroidChart specifiek voor de tijd-as-BG-grafiek,
 * zie GlucoseChart.kt — dit is een andere soort plot, X/Y allebei BG-
 * waarden, geen tijd-as, dus geen van MPAndroidChart's tijd-as-voordelen
 * gelden hier).
 *
 * 06/08/2026 (editor, RONDE 44, op verzoek om in de kalibratiegrafiek ook
 * assen en rasterlijnen te tonen, met stippen die qua kleur verlopen naar
 * ouderdom (hoe ouder de waarde, hoe lager het gewicht in de kalibratie),
 * zonder dat een enkele kalibratiesessie na verloop van tijd onderling uit
 * elkaar gaat lopen doordat alles gelijkmatig ouder wordt) — drie toevoegingen:
 * (a) een dun kader + genummerde raster-/aslijnen (ronde mmol-stappen,
 * automatisch 1/2/4 afhankelijk van de spreiding) met tekstlabels via
 * nativeCanvas — de plot-inhoud (referentielijn/curve/punten) is nu
 * ingesprongen binnen [leftMarginPx]/[bottomMarginPx] i.p.v. de volle
 * Canvas te vullen, zodat de labels ruimte hebben; (b) de kleur van elk punt
 * (behalve het geselecteerde, dat blijft de volle accentkleur voor
 * vindbaarheid) is nu een lineaire menging tussen een "vers" en een "oud"
 * kleur, gestuurd door [now] via dezelfde `effectiveWeight()` uit
 * CalibrationMath.kt die de FIT zelf ook gebruikt om oudere punten minder
 * te laten meetellen — dus expliciet NIET genormaliseerd op de
 * min/max-leeftijd binnen de huidige puntenset (dat zou bij een groot gat
 * tussen twee kalibratiesessies de kleuren van een oude, onderling
 * gelijktijdige cluster punten uit elkaar trekken, puur omdat ze toevallig
 * de "oudste in beeld" zijn) — een enkele kalibratiesessie van bv. 1 dag
 * blijft daardoor, ook 14 dagen later, onderling ÉÉN gelijkmatige tint
 * behouden (ze zijn allemaal even oud t.o.v. `now`, dus krijgen allemaal
 * hetzelfde, inmiddels lagere gewicht) — precies het gevraagde gedrag.
 */
@Composable
private fun CalibrationScatterChart(
    entries: List<CalibrationEntry>,
    selectedEntryId: Long?,
    mode: CalibrationMode,
    linearFit: CalibrationFit?,
    splineFit: SplineFit?,
    manualOffsetMgdl: Double,
    manual: ManualCalibration,
    inactive: List<FingerstickListEntry>,
    skippedIds: Set<Long>,
    now: Long,
    // RONDE 297 (op melding: tabtitel toonde 41 punten, de lijst eronder maar 14 — de grafiek liet
    // de "verdwenen" 27 dus gewoon zien, alleen vervaagd) — standaard (`false`) laat de grafiek
    // dezelfde punten weg als de lijst (effectiveWeight onder de TIME_DECAY_FLOOR-drempel), zodat
    // beide altijd hetzelfde aantal tonen. `true` (via het oog-icoon in de topbalk) toont ze weer
    // allemaal, inclusief de vervaging — puur een weergavefilter, [entries] blijft ONGEWIJZIGD de
    // volledige lijst (nodig als context voor zowel de fit-curve als effectiveWeight()'s eigen
    // redundantie-berekening hieronder, die juist de volledige set als vergelijkingsmateriaal nodig
    // heeft).
    showDecayedPoints: Boolean,
    // RONDE 298 (op melding: "laat in de grafiek nog steeds de uitgevinkte verlopen punten zien
    // als ster") — [entries]/effectiveWeight() dekt alleen de AANGEVINKTE punten; de grijze
    // kruisjes (uitgevinkt of auto-overgeslagen) komen uit [inactive]/[skippedIds], een andere
    // bron met een ander type. Dit is de id-set van de kant van CalibrationScreen (afgeleid van
    // [decayEligibleListEntries], die WEL alle ids dekt, uitgevinkt of niet) — hiermee kunnen
    // zowel de kruisjes als de stippen met dezelfde 10%-drempel gefilterd worden.
    decayEligibleIds: Set<Long>,
    // 13/08/2026 (editor, RONDE 105) — zelfde "plot altijd in mg/dL, alleen
    // de as-TEKST zet om" patroon als GlucoseChart.kt's yAxisValueFormatter:
    // xPx()/yPx()/de gefitte curve/de scatterpunten hieronder blijven
    // ONGEWIJZIGD rekenen in mg/dL — alleen de rasterstap/-labels (voorheen
    // altijd mmol) worden nu in de gekozen eenheid bepaald en getekend.
    unit: GlucoseUnit,
    modifier: Modifier = Modifier
) {
    val gridColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.15f)
    val axisTextColor = MaterialTheme.colorScheme.secondary
    val axisTextColorArgb = axisTextColor.toArgb()
    val frameColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f)
    // 06/08/2026 (editor, RONDE 45, op verzoek om alle meetellende punten
    // dezelfde kleur te geven en ze langzaam te laten vervagen naarmate ze
    // ouder worden, i.p.v. te verkleuren) — was een lerp()
    // tussen twee losse Color-objecten (freshPointColor/oldPointColor);
    // functioneel bijna hetzelfde (beide waren dezelfde onSurface-kleur met
    // alleen een andere alpha, dus de lerp bleef al binnen dezelfde tint),
    // maar nu expliciet ÉÉN vaste basiskleur ([pointBaseColor]) met alleen
    // een per-punt `.copy(alpha = ...)` — geen kleurmenging meer, puur
    // transparantie. De alpha-mapping hieronder gebruikt bovendien niet meer
    // rechtstreeks het lineaire genormaliseerde gewicht, maar een vierde-
    // macht daarvan: bij τ=2 dagen ligt het gewicht van entries die een paar
    // uur uit elkaar liggen nog zeer dicht bij elkaar (exp(-uren/48u) daalt
    // traag), dus een lineaire mapping liet ze in de praktijk bijna
    // identiek ondoorzichtig ogen — geen zichtbaar "vervagen". De vierde
    // macht drukt normalized-waarden die niet dicht bij 1 liggen sneller
    // omlaag, wat de spreiding tussen bv. "2 uur oud" en "14 uur oud"
    // duidelijk zichtbaar maakt, terwijl de volgorde (en dus welk punt
    // uiteindelijk het meest vervaagd is) nog steeds zuiver op het echte
    // tijd-vervalgewicht (effectiveWeight(), absoluut t.o.v. `now`) gebaseerd
    // blijft — zie de klasse-kdoc hierboven voor waarom dat NIET
    // genormaliseerd wordt op de min/max-leeftijd binnen de huidige set.
    val pointBaseColor = MaterialTheme.colorScheme.onSurface
    // RONDE 245 — punten waren nauwelijks te zien (alpha 0,12 en macht 4).
    val pointMinAlpha = 0.6f
    val pointMaxAlpha = 1.0f
    val selectedColor = MaterialTheme.colorScheme.primary
    val pointRingColor = MaterialTheme.colorScheme.surface
    val inactiveColor = Color(0xFFD0D3D9).copy(alpha = 0.8f)
    val inactiveSelectedRing = Color(0xFFE6E8EC)
    val curveColor = MaterialTheme.colorScheme.primary
    val refLineColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f)

    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Canvas(modifier = Modifier.fillMaxSize().padding(8.dp)) {
            // Ruimte voor de as-labels — links (Y, vingerprik) breder dan
            // onder (X, sensor) omdat getallen zoals "12,0" links horizontaal
            // getekend worden, tegen de klok in vanaf de plotrand.
            val leftMarginPx = 34.dp.toPx()
            val bottomMarginPx = 18.dp.toPx()
            val plotLeft = leftMarginPx
            val plotRight = size.width
            val plotTop = 4.dp.toPx()
            val plotBottom = size.height - bottomMarginPx
            val plotWidth = (plotRight - plotLeft).coerceAtLeast(1f)
            val plotHeight = (plotBottom - plotTop).coerceAtLeast(1f)

            val allValues = (entries.flatMap { listOf(it.sensorMgdlAtPairing, it.fingerstickMgdl) } +
                inactive.flatMap { listOf(it.sensorMgdlAtPairing, it.fingerstickMgdl) })
                .ifEmpty { listOf(72.0, 216.0) } // 4.0 - 12.0 mmol default venster
            val loMgdl = (allValues.min() - 36.0).coerceAtLeast(36.0)
            val hiMgdl = allValues.max() + 36.0
            val span = (hiMgdl - loMgdl).coerceAtLeast(18.0)

            fun xPx(mgdl: Double) = (plotLeft + ((mgdl - loMgdl) / span) * plotWidth).toFloat()
            fun yPx(mgdl: Double) = (plotBottom - ((mgdl - loMgdl) / span) * plotHeight).toFloat()

            // Kader om het plotgebied.
            drawRect(
                color = frameColor,
                topLeft = Offset(plotLeft, plotTop),
                size = androidx.compose.ui.geometry.Size(plotWidth, plotHeight),
                style = Stroke(width = 1.5f)
            )

            // Rasterlijnen + as-labels op ronde stappen in de gekozen
            // weergave-eenheid — 1/2/4 mmol resp. 25/50/100 mg/dL bij
            // toenemende spreiding, zodat het er nooit te druk (te veel
            // lijnen) of te leeg (te weinig) uitziet, in beide eenheden.
            val spanDisplay = if (unit == GlucoseUnit.MGDL) span else span.mgdlToMmol()
            val stepDisplay = if (unit == GlucoseUnit.MGDL) {
                when {
                    spanDisplay <= 100.0 -> 25.0
                    spanDisplay <= 200.0 -> 50.0
                    else -> 100.0
                }
            } else {
                when {
                    spanDisplay <= 6.0 -> 1.0
                    spanDisplay <= 12.0 -> 2.0
                    else -> 4.0
                }
            }
            val loDisplay = if (unit == GlucoseUnit.MGDL) loMgdl else loMgdl.mgdlToMmol()
            val hiDisplay = if (unit == GlucoseUnit.MGDL) hiMgdl else hiMgdl.mgdlToMmol()
            val labelPaint = android.graphics.Paint().apply {
                color = axisTextColorArgb
                textSize = 10.sp.toPx()
                isAntiAlias = true
            }
            var tickDisplay = ceil(loDisplay / stepDisplay) * stepDisplay
            while (tickDisplay <= hiDisplay) {
                val tickMgdl = if (unit == GlucoseUnit.MGDL) tickDisplay else tickDisplay.mmolToMgdl()
                val vx = xPx(tickMgdl)
                val vy = yPx(tickMgdl)
                // Verticale rasterlijn (constante sensorwaarde = X) + label onderaan.
                drawLine(gridColor, Offset(vx, plotTop), Offset(vx, plotBottom), strokeWidth = 1f)
                // Horizontale rasterlijn (constante vingerprikwaarde = Y) + label links.
                drawLine(gridColor, Offset(plotLeft, vy), Offset(plotRight, vy), strokeWidth = 1f)
                drawContext.canvas.nativeCanvas.apply {
                    val label = "%.0f".format(tickDisplay)
                    labelPaint.textAlign = android.graphics.Paint.Align.CENTER
                    drawText(label, vx, size.height, labelPaint)
                    labelPaint.textAlign = android.graphics.Paint.Align.RIGHT
                    drawText(label, leftMarginPx - 4.dp.toPx(), vy + 4.dp.toPx(), labelPaint)
                }
                tickDisplay += stepDisplay
            }

            // Referentielijn y = x (gestippeld)
            drawLine(
                color = refLineColor,
                start = Offset(xPx(loMgdl), yPx(loMgdl)),
                end = Offset(xPx(hiMgdl), yPx(hiMgdl)),
                strokeWidth = 2f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 10f))
            )

            // Gefitte curve — bemonsterd over het venster, geldt voor zowel
            // lineair als spline (SplineFit.apply werkt ook lineair buiten
            // zijn segmenten, zie SplineCalibrationMath.kt) én voor
            // "alleen de handmatige offset" (activeCalibratedMgdl() geeft
            // altijd een waarde terug, zie kdoc daar) — dus de curve wordt nu
            // ook getekend als er nog helemaal geen kalibratie-entries zijn.
            val steps = 40
            var prev: Offset? = null
            for (i in 0..steps) {
                val x = loMgdl + span * i / steps
                val y = activeCalibratedMgdl(x, mode, linearFit, splineFit, manualOffsetMgdl, manual)
                val point = Offset(xPx(x), yPx(y))
                if (prev != null) {
                    drawLine(curveColor, prev, point, strokeWidth = 4f, cap = StrokeCap.Round)
                }
                prev = point
            }

            // Scatterpunten — alle niet-geselecteerde punten delen dezelfde
            // basiskleur ([pointBaseColor]); alleen de TRANSPARANTIE
            // verandert met het tijd-vervalgewicht (effectiveWeight(), zie kdoc
            // hierboven), niet hun relatieve positie in de huidige lijst.
            // Het geselecteerde punt als laatste, zodat het bovenop ligt.
            // RONDE 245 — uitgevinkte en automatisch overgeslagen punten ook tonen, in grijs
            // (ze tellen niet mee in de curve). Volgorde: grijs, actief, geselecteerde als laatste.
            // RONDE 298 — zelfde drempel als [activePoints] hieronder, nu ook op de kruisjes: een
            // uitgevinkt of auto-overgeslagen punt dat onder de 10%-ondergrens is gezakt, verdwijnt
            // standaard mee; het oog-icoon (showDecayedPoints) toont ze weer allemaal.
            val greyPoints = (inactive.map { it.id to (it.sensorMgdlAtPairing to it.fingerstickMgdl) } +
                entries.filter { it.id in skippedIds }.map { it.id to (it.sensorMgdlAtPairing to it.fingerstickMgdl) })
                .filter { (id, _) -> showDecayedPoints || id in decayEligibleIds }
            // RONDE 297 — [entries] blijft de volledige lijst (zie de parameter-kdoc hierboven),
            // hier pas de weergave filteren zodat effectiveWeight() verderop nog steeds de volle set
            // als context krijgt.
            val activePoints = entries.filter { entry ->
                entry.id !in skippedIds &&
                    (showDecayedPoints || effectiveWeight(entry, entries, now) >= TIME_DECAY_FLOOR - 1e-9)
            }
            for ((id, xy) in greyPoints.sortedBy { it.first == selectedEntryId }) {
                val isSelected = id == selectedEntryId
                val center = Offset(xPx(xy.first), yPx(xy.second))
                // Een kruisje (×) i.p.v. een stip: de vorm valt op, ook als de kleur op wit lijkt.
                val half = if (isSelected) 13f else 8f
                val width = if (isSelected) 4f else 3f
                if (isSelected) {
                    drawCircle(color = inactiveSelectedRing, radius = half + 5f, center = center, style = Stroke(width = 2f))
                }
                drawLine(inactiveColor, Offset(center.x - half, center.y - half), Offset(center.x + half, center.y + half), strokeWidth = width, cap = StrokeCap.Round)
                drawLine(inactiveColor, Offset(center.x - half, center.y + half), Offset(center.x + half, center.y - half), strokeWidth = width, cap = StrokeCap.Round)
            }
            for (entry in activePoints.sortedBy { it.id == selectedEntryId }) {
                val isSelected = entry.id == selectedEntryId
                val color = if (isSelected) {
                    selectedColor
                } else {
                    val weight = effectiveWeight(entry, entries, now)
                    val normalized = (weight / 0.90).coerceIn(0.0, 1.0)
                    val alpha = (pointMinAlpha + (pointMaxAlpha - pointMinAlpha) * normalized).toFloat()
                    pointBaseColor.copy(alpha = alpha)
                }
                val center = Offset(xPx(entry.sensorMgdlAtPairing), yPx(entry.fingerstickMgdl))
                drawCircle(color = color, radius = if (isSelected) 13f else 9f, center = center)
                if (!isSelected) {
                    // Dunne rand in de achtergrondkleur, zodat punten ook op de lijn of het raster te zien zijn.
                    drawCircle(color = pointRingColor, radius = 9f, center = center, style = Stroke(width = 2f))
                }
            }
        }
    }
}
