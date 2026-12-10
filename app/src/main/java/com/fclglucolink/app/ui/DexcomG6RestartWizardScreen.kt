package com.fclglucolink.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.fclglucolink.app.data.AppSettings
import com.fclglucolink.app.sensor.SensorSlot
import com.fclglucolink.app.startBleConnectionService
import com.fclglucolink.app.stopBleConnectionService
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * ============================================================================
 * FCLGlucoLink — Dexcom G6: begeleide herstart van dezelfde sensor
 * ============================================================================
 *
 * 10/12/2026 (editor, RONDE 296, op verzoek na een live-melding — "herstart
 * lukte niet", zie het gesprek dat tot deze ronde leidde voor de volledige
 * analyse) — vervangt de vroegere platte "Stop sensor"-knop+uitlegtekst op
 * DexcomG6StatusScreen.kt door een stappenplan. Dat loste zelf niet het
 * achterliggende probleem op (dat bleek Samsungs eigen "apps laten slapen"-
 * achtergrondbeperking te zijn, los van deze app), maar de twee losstaande
 * dingen die gebruikers wél in de weg konden zitten:
 *  1. Onduidelijk of de stop al "echt" verwerkt was vóór het fysiek
 *     loskoppelen — nu wacht stap 2 expliciet op [AppSettings.dexcomG6StopConfirmedAtMs]
 *     (gezet door DexcomG6Driver.kt zodra de transmitter de stop bevestigt),
 *     i.p.v. de gebruiker meteen na het indrukken van de knop te laten
 *     loskoppelen.
 *  2. De ~2 uur opwarmtijd ná een geslaagde herstart werd aangezien voor een
 *     mislukking — die uitleg staat nu in stap 4.
 *
 * BELANGRIJK: de app kan nooit controleren of de gebruiker de transmitter
 * ook daadwerkelijk heeft losgekoppeld/teruggeplaatst — dit scherm is een
 * begeleide CHECKLIST met een tijdklok, geen hardware-detectie. De teksten
 * zijn er bewust op gericht dat niet te suggereren.
 *
 * Ontwerp van de aftelling: [AppSettings.dexcomG6TransmitterDetachedAtMs] slaat
 * een WANDKLOK-tijdstip op zodra de gebruiker "Losgekoppeld" bevestigt. De
 * resterende tijd wordt bij elke tik herberekend uit dat tijdstip (huidige
 * tijd min opgeslagen tijd), niet bijgehouden met een lopende
 * timer/coroutine-wachttijd — dat overleeft dus probleemloos een gesloten
 * scherm, een geminimaliseerde app of zelfs een door Android gekild proces,
 * precies het soort onbetrouwbaarheid dat in RONDE 295/296 al naar boven
 * kwam bij de achtergronddienst zelf. Alle wizard-stappen zijn op dezelfde
 * manier herleidbaar uit alleen-maar-opgeslagen AppSettings-velden (zie de
 * lokale `step`-berekening hieronder), dus het scherm kan ook midden in een stap
 * opnieuw geopend worden (bv. na het sluiten van de app) en pakt dan gewoon
 * de juiste stap weer op.
 *
 * Uitzondering: "sensor was al vanzelf gestopt" (stap 1 overslaan) is bewust
 * NIET persistent gemaakt — dat is een eenmalige keuze vlak vóór de
 * aftelling zelf begint, en hoeft dus niet tegen een procesherstart bestand
 * te zijn.
 *
 * @OptIn(ExperimentalMaterial3Api::class) — zie kdoc bij PairingScreen.kt,
 * puur vanwege TopAppBar.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DexcomG6RestartWizardScreen(
    onBack: () -> Unit,
    onReadyForNewSensorCode: () -> Unit,
    slot: SensorSlot = SensorSlot.A
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings = remember { AppSettings(context) }

    val pendingStop by settings.dexcomG6PendingStopSensorOnly(slot).collectAsState(initial = false)
    val stopAttemptAtMs by settings.dexcomG6StopAttemptStartedAtMs(slot).collectAsState(initial = null)
    val stopConfirmedAtMs by settings.dexcomG6StopConfirmedAtMs(slot).collectAsState(initial = null)
    val detachedAtMs by settings.dexcomG6TransmitterDetachedAtMs(slot).collectAsState(initial = null)

    // Alleen voor "sensor was al vanzelf gestopt" (zie klasse-kdoc: bewust
    // niet persistent) en voor de live aftelling (wél uit een persistent
    // tijdstip herberekend, zie hieronder).
    var skippedStop by remember { mutableStateOf(false) }
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }

    // RONDE 296 — eerst naar lokale `val`s kopiëren: Kotlin kan een `by collectAsState()`-
    // gedelegeerde property niet smart-casten (compilerfout "Smart cast ... impossible, because
    // ... is a delegated property"), ook niet ná een expliciete null-check in dezelfde expressie.
    val stopConfirmed = stopConfirmedAtMs
    val stopAttempt = stopAttemptAtMs
    val detached = detachedAtMs

    val elapsedSinceDetachMs = detached?.let { nowMs - it }
    val remainingMs = elapsedSinceDetachMs?.let { (WAIT_AFTER_DETACH_MS - it).coerceAtLeast(0L) }

    val step = when {
        detached != null && (remainingMs ?: 0L) > 0L -> WizardStep.COUNTING_DOWN
        detached != null -> WizardStep.READY_TO_REATTACH
        skippedStop -> WizardStep.READY_TO_DETACH
        pendingStop -> WizardStep.STOPPING
        stopConfirmed != null && stopAttempt != null && stopConfirmed >= stopAttempt ->
            WizardStep.READY_TO_DETACH
        stopAttempt != null && !pendingStop -> WizardStep.STOP_FAILED
        else -> WizardStep.INTRO
    }

    fun requestStop() {
        scope.launch {
            val now = System.currentTimeMillis()
            // RONDE 72 (zie de vroegere showStopSensorConfirm-dialoog in DexcomG6StatusScreen.kt,
            // nu vervangen door dit scherm) — een "Stop sensor" moet een ECHTE schone-lei-actie
            // zijn: wist elke klaarstaande start-poging VOORDAT de stop verstuurd wordt, anders
            // blijft dexcomG6StatusText() "Sending sensor start…" tonen (hoogste prioriteit zodra
            // pendingSensorStartCode non-null is) en overheerst dat de echte stop-status.
            settings.clearDexcomG6PendingNewSensorCode(slot)
            settings.consumeDexcomG6PendingStopBeforeStart(slot)
            settings.resetDexcomG6SessionStartFailCount(slot)
            settings.setDexcomG6StopAttemptStartedAtMs(slot, now)
            settings.setDexcomG6PendingStopSensorOnly(slot, true)
            stopBleConnectionService(context)
            startBleConnectionService(context)
        }
    }

    fun confirmDetached() {
        scope.launch { settings.setDexcomG6TransmitterDetachedAtMs(slot, System.currentTimeMillis()) }
    }

    fun finishAndGoToNewSensor() {
        scope.launch { settings.clearDexcomG6TransmitterDetachedAtMs(slot) }
        onReadyForNewSensorCode()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Restart sensor") },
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
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                "Step ${step.stepNumber} of 4",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.secondary
            )

            when (step) {
                WizardStep.INTRO -> {
                    Text(
                        "This restarts the SAME physical sensor by briefly disconnecting " +
                            "the transmitter — not a brand new sensor. Use this only if you " +
                            "want to try to keep the current sensor going.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Button(onClick = { requestStop() }, modifier = Modifier.fillMaxWidth()) {
                        Text("Stop sensor")
                    }
                    TextButton(
                        onClick = { skippedStop = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Sensor already stopped on its own? Skip to detaching")
                    }
                }

                WizardStep.STOPPING -> {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(
                        "Stopping the sensor…",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        "Don't disconnect the transmitter yet — wait for the confirmation " +
                            "below. This can take a few minutes if the connection is weak.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }

                WizardStep.STOP_FAILED -> {
                    Text(
                        "The transmitter didn't confirm the stop.",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                    Text(
                        "This can happen with a weak connection. You can try again, or — " +
                            "if you're confident the sensor isn't running anymore — skip " +
                            "ahead and detach the transmitter yourself.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Button(onClick = { requestStop() }, modifier = Modifier.fillMaxWidth()) {
                        Text("Try again")
                    }
                    TextButton(
                        onClick = { skippedStop = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Skip to detaching anyway")
                    }
                }

                WizardStep.READY_TO_DETACH -> {
                    Icon(
                        Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = Color(0xFF4CAF50)
                    )
                    Text(
                        "Sensor stopped. You can disconnect the transmitter now.",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        "Detach the transmitter from the sensor, then confirm below. " +
                            "FCLGlucoLink can't detect this itself — this just starts the " +
                            "10-minute wait.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Button(onClick = { confirmDetached() }, modifier = Modifier.fillMaxWidth()) {
                        Text("Transmitter detached")
                    }
                }

                WizardStep.COUNTING_DOWN -> {
                    val totalRemainingSec = ((remainingMs ?: 0L) / 1000L).coerceAtLeast(0L)
                    val minutes = totalRemainingSec / 60
                    val seconds = totalRemainingSec % 60
                    CircularProgressIndicator()
                    Text(
                        "Keep the transmitter detached",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        "%d:%02d remaining".format(minutes, seconds),
                        style = MaterialTheme.typography.headlineMedium
                    )
                    Text(
                        "At least 10 minutes detached guarantees a full transmitter cycle " +
                            "passes in between — you can close this screen, the wait " +
                            "continues on its own and this screen picks up where it left " +
                            "off when you come back.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }

                WizardStep.READY_TO_REATTACH -> {
                    Icon(
                        Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = Color(0xFF4CAF50)
                    )
                    Text(
                        "You can reattach the transmitter now.",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        "Place the transmitter back in the sensor, then continue — you'll " +
                            "be asked for the sensor code next, same as for a new sensor. " +
                            "Afterwards the sensor normally needs about 2 hours to warm up " +
                            "again before real readings return — that's expected, not a " +
                            "failure.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Button(
                        onClick = { finishAndGoToNewSensor() },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Transmitter reattached")
                    }
                }
            }
        }
    }
}

private const val WAIT_AFTER_DETACH_MS = 10L * 60 * 1000

private enum class WizardStep(val stepNumber: Int) {
    INTRO(1),
    STOPPING(1),
    STOP_FAILED(1),
    READY_TO_DETACH(2),
    COUNTING_DOWN(3),
    READY_TO_REATTACH(4)
}
