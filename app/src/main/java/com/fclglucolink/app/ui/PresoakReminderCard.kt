package com.fclglucolink.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.core.content.ContextCompat
import com.fclglucolink.app.data.AppSettings
import com.fclglucolink.app.sensor.SensorEndOfWearScheduler
import com.fclglucolink.app.sensor.SensorPresoakScheduler
import com.fclglucolink.app.sensor.SensorSlot
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * ============================================================================
 * FCLGlucoLink — generieke "sensor-eind-agendaherinnering"-kaart (RONDE 270/271/274/277, Task A fase 4)
 * ============================================================================
 *
 * 29/11/2026 (editor, RONDE 277, op verzoek: "ik wil gewoon 1 kaart die voor alle sloten en alle
 * sensoren geldt. Met dus 1 keuze voor aan/uit en 1 instelling voor de presoak melding" / "het
 * hoeft niet heel complex want de meeste gebruikers hebben toch maar 1 soort sensor en die zetten
 * hem 1 keer aan of uit") — VOLLEDIGE herschrijving t.o.v. de vorige versie (Ronde 274, nog
 * hieronder als historie): die toonde één kaart PER SLOT PER SENSORTYPE (tot 8 losse kaarten in
 * SettingsScreen.kt), met voor elke kaart zijn eigen aan/uit + presoak-instelling — verwarrend
 * zodra iemand twee sloten gebruikt (zie de live-melding: "de kaart staat er 2 keer in... ik weet
 * niet naar welke kaart de code kijkt"). Nu is er precies ÉÉN kaart, met precies twee instellingen,
 * allebei APP-BREED (zie AppSettings.kt's `endOfWearReminderEnabled`/`presoakEnabled`/
 * `presoakHours` — niet meer per slot):
 *  - de hoofdschakelaar: aan/uit voor de generieke "sensor loopt af"-melding, geldt voor ELKE
 *    actieve sensor in beide sloten tegelijk (behalve Dexcom G6 met een Anubis-transmitter — die
 *    kent geen echt, door de hardware gerapporteerd einde, zie DexcomG6Driver.kt, dat deze
 *    scheduler voor Anubis simpelweg nooit aanroept);
 *  - de geneste presoak-sub-instelling (schakelaar + 0-72u-schuif): geldt voor ELKE actieve
 *    FreeStyle Libre 3/CareSens Air-sensor in beide sloten (de enige twee typen die je zelf vooraf
 *    "weekt"/vervangt) — bij Dexcom G6/G7/Accu-Chek SmartGuide toont de kaart alleen uitleg
 *    waarom er geen presoak-melding voor komt.
 *
 * De kaart krijgt de huidige situatie van beide sloten binnen als [entries] (zie
 * [SensorEndOfWearEntry]) — gebouwd door SettingsScreen.kt, dat al weet welke sensor per slot
 * geselecteerd is en (voor Libre3/CareSens Air) zijn eind-tijd. Agenda-ITEMS blijven natuurlijk wel
 * per sensor/slot (elke fysieke sensor heeft zijn eigen einddatum) — alleen de AAN/UIT-keuze is nu
 * gedeeld.
 */
data class SensorEndOfWearEntry(
    val slot: SensorSlot,
    val label: String,
    /** Bekende eind-tijd (Libre3/CareSens Air hebben 'm meteen; Dexcom G6/G7/Accu-Chek SmartGuide
     *  pas via hun eigen driver, zie SettingsScreen.kt's kdoc bij de aanroep) — null als nog
     *  onbekend; de rij toont dan "nog onbekend" i.p.v. een datum. */
    val sensorEndMs: Long?,
    val supportsPresoak: Boolean
)

@Composable
fun PresoakReminderCard(
    settings: AppSettings,
    entries: List<SensorEndOfWearEntry>,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val endOfWearEnabled by settings.endOfWearReminderEnabled.collectAsState(initial = true)
    val presoakEnabled by settings.presoakEnabled.collectAsState(initial = false)
    val presoakHoursSaved by settings.presoakHours.collectAsState(initial = 24)

    fun hasCalendarPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED

    suspend fun scheduleAllEndOfWear() {
        entries.forEach { entry ->
            entry.sensorEndMs?.let {
                SensorEndOfWearScheduler.scheduleIfNeeded(context, settings, entry.slot, entry.label, it)
            }
        }
    }

    suspend fun scheduleAllPresoak(hours: Int) {
        entries.filter { it.supportsPresoak }.forEach { entry ->
            entry.sensorEndMs?.let {
                SensorPresoakScheduler.scheduleIfNeeded(context, settings, entry.slot, entry.label, it, hours)
            }
        }
    }

    val calendarPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) {
            scope.launch {
                scheduleAllEndOfWear()
                if (presoakEnabled) scheduleAllPresoak(settings.getPresoakHoursOnce())
            }
        } else {
            scope.launch { settings.setEndOfWearReminderEnabled(false) }
        }
    }

    // RONDE 274 (bugfix, live-melding: "de presoak melding in de agenda klopt niet meer na een
    // nieuwe activering, de einddatum staat wel goed") — root cause: scheduleIfNeeded() werd
    // hiervoor ALLEEN aangeroepen vanuit een schakelaar/slider-druk, dus een nieuwe sensorEndMs
    // (bijv. na een verse NFC-activering) liet een al geplande herinnering stilzwijgend staan op
    // het OUDE sensor-einde. Nu ook opnieuw plannen zodra de situatie (entries) zelf verandert —
    // beide scheduleIfNeeded-functies zijn al idempotent, dus dit doet niets zolang het berekende
    // moment ongewijzigd blijft.
    // RONDE 301 (bugfix na live-melding: "er komt nooit een melding, ook al staat de schakelaar
    // aan") — root cause: [AppSettings.endOfWearReminderEnabled] staat standaard al op `true`
    // (opt-out, geen eigen toggle-druk nodig), maar de permissie-aanvraag zat tot nu toe ALLEEN
    // in de Switch's `onCheckedChange` hieronder. Een gebruiker die de schakelaar nooit zelf hoeft
    // om te zetten (want al aan) kreeg de systeemprompt voor WRITE_CALENDAR dus ook nooit te zien —
    // deze LaunchedEffect sloeg stil over zodra de permissie ontbrak, voor altijd. Nu: alsnog de
    // launcher starten als de permissie ontbreekt terwijl de functie (al dan niet standaard)
    // aanstaat, zodat het openen van dit scherm zelf al om de permissie vraagt.
    LaunchedEffect(entries, endOfWearEnabled, presoakEnabled, presoakHoursSaved) {
        if (!hasCalendarPermission()) {
            if (endOfWearEnabled || presoakEnabled) {
                calendarPermissionLauncher.launch(
                    arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
                )
            }
            return@LaunchedEffect
        }
        if (endOfWearEnabled) scheduleAllEndOfWear()
        if (presoakEnabled) scheduleAllPresoak(presoakHoursSaved)
    }

    // RONDE 274 (op verzoek: "zowel de fsl als de presoak kaart moet standaard ingeklapt staan") —
    // zelfde CollapsibleCardHeader-patroon als de andere instellingenkaarten, default dicht.
    var expanded by remember { mutableStateOf(false) }

    Card(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // RONDE 279 (op verzoek: "de knop die op de agenda kaart staat niet zichtbaar hebben
            // op het scherm maar pas zien als de kaart opent") — `trailing` alleen meegeven als
            // de kaart al open is; dicht toont dus nu alleen de titel + pijltje, net als een kaart
            // zonder hoofdschakelaar (bv. de losse sensor-instellingenkaarten).
            CollapsibleCardHeader(
                tr("Sensor-end calendar reminder", "Sensor-eind-agendaherinnering"),
                expanded,
                { expanded = !expanded },
                trailing = if (expanded) {
                    {
                        Switch(
                            checked = endOfWearEnabled,
                            onCheckedChange = { enabled ->
                                scope.launch { settings.setEndOfWearReminderEnabled(enabled) }
                                if (enabled) {
                                    if (hasCalendarPermission()) {
                                        scope.launch { scheduleAllEndOfWear() }
                                    } else {
                                        calendarPermissionLauncher.launch(
                                            arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
                                        )
                                    }
                                } else {
                                    scope.launch { entries.forEach { SensorEndOfWearScheduler.cancel(context, settings, it.slot) } }
                                }
                            }
                        )
                    }
                } else null
            )
            if (expanded) {
                Text(
                    tr(
                        "Puts a silent calendar reminder at the moment a sensor reaches the end of its wear time. Applies to every active sensor — for a Dexcom G6 with an Anubis transmitter, this uses the average wear time you set below instead of a real sensor-reported one.",
                        "Plaatst een stille agendaherinnering op het moment dat een sensor het einde van zijn draagtijd bereikt. Geldt voor elke actieve sensor — bij een Dexcom G6 met een Anubis-transmitter gebeurt dit op basis van de gemiddelde draagtijd die je hieronder instelt, in plaats van een door de sensor zelf gerapporteerde."
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary
                )
                if (endOfWearEnabled) {
                    if (entries.isEmpty()) {
                        Text(
                            tr("No active sensor known right now.", "Nog geen actieve sensor bekend."),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    } else {
                        entries.forEach { entry -> EndOfWearRow(settings, entry) }
                    }

                    // RONDE 274 — geneste presoak-sub-sectie, alleen zichtbaar zolang de
                    // hoofdschakelaar hierboven aan staat (zie klasse-kdoc).
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(tr("Presoak reminder", "Presoak-melding"), modifier = Modifier.padding(top = 12.dp))
                        Switch(
                            checked = presoakEnabled,
                            onCheckedChange = { enabled ->
                                scope.launch { settings.setPresoakEnabled(enabled) }
                                if (enabled) {
                                    if (hasCalendarPermission()) {
                                        scope.launch { scheduleAllPresoak(presoakHoursSaved) }
                                    } else {
                                        calendarPermissionLauncher.launch(
                                            arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
                                        )
                                    }
                                } else {
                                    scope.launch {
                                        entries.forEach { SensorPresoakScheduler.cancel(context, settings, it.slot) }
                                    }
                                }
                            }
                        )
                    }
                    Text(
                        tr(
                            "Only placed for FreeStyle Libre 3 and CareSens Air — the only sensors you insert/replace yourself ahead of time.",
                            "Wordt alleen geplaatst bij FreeStyle Libre 3 en CareSens Air — de enige sensoren die je zelf vooraf plaatst/vervangt."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    if (presoakEnabled) {
                        val presoakCapableEntries = entries.filter { it.supportsPresoak }
                        if (presoakCapableEntries.isEmpty()) {
                            Text(
                                tr(
                                    "No FreeStyle Libre 3 or CareSens Air active right now.",
                                    "Nog geen FreeStyle Libre 3 of CareSens Air actief."
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        } else {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(tr("Presoak time", "Presoak-tijd"), style = MaterialTheme.typography.bodyMedium)
                                Text("${presoakHoursSaved}h", style = MaterialTheme.typography.bodyMedium)
                            }
                            Slider(
                                value = presoakHoursSaved.toFloat().coerceIn(0f, 72f),
                                onValueChange = { newValue ->
                                    val hours = newValue.roundToInt()
                                    scope.launch {
                                        settings.setPresoakHours(hours)
                                        if (hasCalendarPermission()) scheduleAllPresoak(hours.coerceIn(0, 72))
                                    }
                                },
                                valueRange = 0f..72f,
                                steps = 71
                            )
                            presoakCapableEntries.forEach { entry -> PresoakRow(settings, entry) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EndOfWearRow(settings: AppSettings, entry: SensorEndOfWearEntry) {
    val nextAtMs by settings.endOfWearReminderAtMs(entry.slot).collectAsState(initial = null)
    val text = when {
        entry.sensorEndMs == null -> tr("Unknown yet (no sensor end date known yet)", "Nog onbekend (nog geen sensor-einddatum bekend)")
        nextAtMs != null -> SimpleDateFormat("dd-MM-yyyy HH:mm", Locale.getDefault()).format(Date(nextAtMs!!))
        else -> tr("Not scheduled yet", "Nog niet gepland")
    }
    Text(
        "${entry.label}: " + tr("next reminder $text", "volgende melding $text"),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.secondary
    )
}

@Composable
private fun PresoakRow(settings: AppSettings, entry: SensorEndOfWearEntry) {
    val nextAtMs by settings.nextPresoakReminderAtMs(entry.slot).collectAsState(initial = null)
    val text = when {
        entry.sensorEndMs == null -> tr("Unknown yet (no sensor end date known yet)", "Nog onbekend (nog geen sensor-einddatum bekend)")
        nextAtMs != null -> SimpleDateFormat("dd-MM-yyyy HH:mm", Locale.getDefault()).format(Date(nextAtMs!!))
        else -> tr("Not scheduled yet", "Nog niet gepland")
    }
    Text(
        "${entry.label}: " + tr("next reminder $text", "volgende melding $text"),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.secondary
    )
}
