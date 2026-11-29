package com.fclglucolink.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.fclglucolink.app.data.AppSettings
import com.fclglucolink.app.sensor.libre3.Libre3LibreViewLogin
import com.fclglucolink.app.smoothing.Libre3Filter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * ============================================================================
 * FCLGlucoLink — "FreeStyle Libre 3"-LibreView-koppelingskaart (RONDE 269/270, Task A fase 2)
 * ============================================================================
 *
 * 29/11/2026 (editor, RONDE 269, op verzoek: "ik denk dat het goed is om een fsl kaart te hebben
 * waarop je een vink moet plaatsen om de data naar libreview te sturen... als dat uitstaat dan
 * moet hij gewoon een fake id gebruiken").
 *
 * 29/11/2026 (editor, RONDE 270, op verzoek: "die presoak kaart wil ik bij iedere sensor kunnen
 * gebruiken die een presoak mogelijk heeft, dus de fsl en de caresens") — de presoak-helft van
 * deze kaart is LOSGETROKKEN naar het generieke `PresoakReminderCard.kt` (CareSens Air kent ook
 * een presoak, maar heeft natuurlijk geen LibreView-koppeling — i-SENS, niet Abbott). Deze kaart
 * bevat nu alleen nog de LibreView-koppeling, specifiek voor FreeStyle Libre (Abbott's eigen
 * cloud). SettingsScreen.kt toont beide kaarten los naast elkaar (niet Libre3StatusScreen.kt).
 *
 * LibreView-koppeling: AAN -> e-mail/wachtwoord invoeren en het ECHTE LibreView-account-ID
 * ophalen via `Libre3LibreViewLogin` (RONDE 270 — uitgezocht uit JugglucoNG's eigen bronbestanden,
 * zie die kdoc voor de 3-staps-inlogflow en de account-ID-hash). UIT (standaard) -> een lokaal
 * gegenereerd fake-ID (AppSettings.getOrCreateLibre3FakeAccountIdOnce()) volstaat voor de
 * NFC-activering zelf, zie dp_activation.hpp's kdoc: de sensor controleert dat getal niet bij een
 * server.
 *
 * 29/11/2026 (editor, RONDE 274, op verzoek: "ik bedoel de fsl3-filter (TEST) kaart en de
 * freestyle Libre 3 instellingen kaart [die moeten worden samengevoegd]") — de losse "FSL3 filter"
 * -kaart (1-minuut-gladstrijkfilter, zie smoothing/Libre3Filter.kt) stond hiervoor los in
 * SettingsScreen.kt; nu een tweede sectie in DEZE kaart, onder dezelfde ingeklapte kop. Ook op
 * verzoek: de hele kaart staat nu standaard ingeklapt (CollapsibleCardHeader, net als de andere
 * instellingenkaarten) i.p.v. altijd open.
 */
@Composable
fun Libre3SettingsCard(settings: AppSettings, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()

    val libreViewEnabled by settings.libre3LibreViewEnabled.collectAsState(initial = false)
    val libreViewAccountId by settings.libre3LibreViewAccountId.collectAsState(initial = null)
    val libre3FilterEnabled by settings.libre3FilterEnabled.collectAsState(initial = false)
    val libre3FilterAlpha by settings.libre3FilterAlpha.collectAsState(initial = Libre3Filter.DEFAULT_ALPHA)
    val libre3FilterLead by settings.libre3FilterLeadMinutes.collectAsState(initial = Libre3Filter.DEFAULT_LEAD_MINUTES)
    val libre3FilterMaxLead by settings.libre3FilterMaxLeadMgdl.collectAsState(initial = Libre3Filter.DEFAULT_MAX_LEAD_MGDL)
    val displayUnit by settings.displayUnit.collectAsState(initial = GlucoseUnit.MMOL)
    var expanded by remember { mutableStateOf(false) }

    // [tr] is @Composable (leest LocalAppLanguage.current) en kan dus niet rechtstreeks binnen
    // scope.launch {} of een niet-composable callback aangeroepen worden (RONDE 271-bugfix: de
    // live-build faalde hierop — "Functions which invoke @Composable functions must be marked
    // with the @Composable annotation"). [trNow] leest de taal hier, nog in composable-context,
    // en is daarna een gewone functie die overal verderop in dit bestand mag.
    val isDutch = LocalAppLanguage.current == AppLanguage.DUTCH
    fun trNow(en: String, nl: String): String = if (isDutch) nl else en

    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    // 29/11/2026 (editor, RONDE 271, live-melding: "ik heb 3 keer het wachtwoord ingevoerd en dat
    // is 100% zeker correct maar het zou fijn zijn als je het ook zichtbaar kunt maken") — toggle
    // om het ingevoerde wachtwoord even leesbaar te maken, standaard nog verborgen.
    var passwordVisible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        email = settings.getLibre3LibreViewEmailOnce() ?: ""
        // Wachtwoord bewust NIET terug in het tekstveld laden — zie Libre3LibreViewLogin.kt's
        // kdoc: eenmaal opgeslagen, alleen opnieuw gebruikt, nooit getoond.
    }
    var loginBusy by remember { mutableStateOf(false) }
    var loginMessage by remember { mutableStateOf<String?>(null) }

    Card(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            CollapsibleCardHeader(
                tr("FreeStyle Libre 3 settings", "FreeStyle Libre 3-instellingen"),
                expanded,
                { expanded = !expanded }
            )
            if (!expanded) return@Column

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(tr("Send to LibreView", "Zenden naar LibreView"), modifier = Modifier.padding(top = 12.dp))
                Switch(
                    checked = libreViewEnabled,
                    onCheckedChange = { enabled -> scope.launch { settings.setLibre3LibreViewEnabled(enabled) } }
                )
            }
            if (libreViewEnabled) {
                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it },
                    label = { Text(tr("LibreView e-mail", "LibreView e-mailadres")) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text(tr("LibreView password", "LibreView-wachtwoord")) },
                    visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        IconButton(onClick = { passwordVisible = !passwordVisible }) {
                            Icon(
                                if (passwordVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                contentDescription = tr("Show/hide password", "Wachtwoord tonen/verbergen")
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        enabled = !loginBusy && email.isNotBlank() && password.isNotBlank(),
                        onClick = {
                            loginBusy = true
                            loginMessage = null
                            scope.launch {
                                settings.setLibre3LibreViewEmail(email)
                                settings.setLibre3LibreViewPassword(password)
                                // RONDE 270 — echte LibreView-inlog, zie Libre3LibreViewLogin.kt's
                                // kdoc voor de 3-staps-flow en de account-ID-hash.
                                val result = withContext(Dispatchers.IO) {
                                    Libre3LibreViewLogin.login(email, password)
                                }
                                when (result) {
                                    is Libre3LibreViewLogin.LoginResult.Success -> {
                                        settings.setLibre3LibreViewAccountId(result.accountIdNumber)
                                        loginMessage = trNow(
                                            "Account linked successfully.",
                                            "Account gekoppeld."
                                        )
                                    }
                                    is Libre3LibreViewLogin.LoginResult.Failed -> {
                                        loginMessage = trNow(
                                            "Login failed: ${result.reason}",
                                            "Inloggen mislukt: ${result.reason}"
                                        )
                                    }
                                }
                                loginBusy = false
                            }
                        }
                    ) { Text(tr("Save & fetch account", "Opslaan & account ophalen")) }
                    if (loginBusy) {
                        CircularProgressIndicator(modifier = Modifier.padding(start = 12.dp))
                    }
                }
                loginMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                val accountIdText = libreViewAccountId?.toString() ?: tr("not yet fetched", "nog niet opgehaald")
                Text(
                    tr("LibreView account ID: $accountIdText", "LibreView-account-ID: $accountIdText"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary
                )
            } else {
                Text(
                    tr(
                        "Off: a local, made-up account ID is used — sensors still activate fine, but nothing is sent to LibreView.",
                        "Uit: er wordt een lokaal verzonnen account-ID gebruikt — sensoren activeren nog gewoon, maar er gaat niets naar LibreView."
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary
                )
            }

            // RONDE 274 (op verzoek, zie klasse-kdoc) — tweede sectie in dezelfde kaart: de
            // voorheen losse "FSL3 filter"-kaart uit SettingsScreen.kt (1-minuut-gladstrijkfilter,
            // zie smoothing/Libre3Filter.kt). Eigen schakelaar, hangt niet af van de LibreView-
            // schakelaar hierboven.
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(tr("FSL3 filter", "FSL3-filter"), modifier = Modifier.padding(top = 12.dp))
                Switch(
                    checked = libre3FilterEnabled,
                    onCheckedChange = { enabled -> scope.launch { settings.setLibre3FilterEnabled(enabled) } }
                )
            }
            Text(
                tr(
                    "Filter for the 1-minute readings of a Libre 3 (sensor \"FreeStyle Libre 3\"). " +
                        "It smooths the readings and moves the value a little forward along the " +
                        "trend, so a rise or fall shows up sooner. In the chart, an open circle is " +
                        "the raw reading and the line is the filtered value. The raw readings are " +
                        "always saved, so other filters can be tried later. These readings are not " +
                        "sent to AAPS.",
                    "Filter voor de 1-minuut metingen van een Libre 3 (sensor \"FreeStyle Libre 3\"). " +
                        "Het maakt de metingen gladder en schuift de waarde een stukje vooruit langs " +
                        "de trend, zodat een stijging of daling eerder zichtbaar is. In de grafiek is " +
                        "een open cirkel de ruwe meting en de lijn de gefilterde waarde. De ruwe " +
                        "metingen worden altijd bewaard, zodat later andere filters geprobeerd kunnen " +
                        "worden. Deze metingen gaan niet naar AAPS."
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary
            )

            // RONDE 274 — rest van de voorheen losse "FSL3 filter"-kaart: de drie sterkte-sliders,
            // letterlijk verplaatst uit SettingsScreen.kt (zelfde gedrag/instellingen, nu gewoon in
            // deze samengevoegde kaart).
            val libre3Alpha = if (libre3FilterEnabled) 1.0f else 0.38f

            HorizontalDivider()
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    tr("Smoothing (weight of a new reading per minute)", "Gladstrijken (gewicht nieuwe meting per minuut)"),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = libre3Alpha)
                )
                Text(
                    "%.2f".format(libre3FilterAlpha),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = libre3Alpha)
                )
            }
            Text(
                tr(
                    "Low = calmer but slower. High = follows the sensor closely. Default 0.15. " +
                        "About 0.10 is as calm as the Dexcom G6.",
                    "Laag = rustiger maar trager. Hoog = volgt de sensor dicht. Standaard 0,15. " +
                        "Rond 0,10 is even rustig als de Dexcom G6."
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary.copy(alpha = libre3Alpha)
            )
            Slider(
                value = libre3FilterAlpha.toFloat().coerceIn(0.05f, 1.0f),
                onValueChange = { v ->
                    scope.launch { settings.setLibre3FilterAlpha((v * 20f).roundToInt() / 20.0) }
                },
                valueRange = 0.05f..1.0f,
                steps = 18,
                enabled = libre3FilterEnabled
            )

            HorizontalDivider()
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    tr("Lead (minutes forward)", "Vooruitschuiven (minuten)"),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = libre3Alpha)
                )
                Text(
                    "%.1f min".format(libre3FilterLead),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = libre3Alpha)
                )
            }
            Text(
                tr(
                    "0 = no lead. A higher lead shows a rise sooner, but overshoots more near a peak. " +
                        "Default 0 (a lead makes the value less calm).",
                    "0 = niet vooruitschuiven. Hoger toont een stijging eerder, maar schiet bij een piek " +
                        "meer door. Standaard 0 (vooruitschuiven maakt de waarde onrustiger)."
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary.copy(alpha = libre3Alpha)
            )
            Slider(
                value = libre3FilterLead.toFloat().coerceIn(0f, 4f),
                onValueChange = { v ->
                    scope.launch { settings.setLibre3FilterLeadMinutes((v * 2f).roundToInt() / 2.0) }
                },
                valueRange = 0f..4f,
                steps = 7,
                enabled = libre3FilterEnabled
            )

            HorizontalDivider()
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    tr("Largest lead", "Grootste voorsprong"),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = libre3Alpha)
                )
                Text(
                    libre3FilterMaxLead.formatForDisplayWithUnit(displayUnit),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = libre3Alpha)
                )
            }
            Text(
                tr(
                    "The value is never moved forward by more than this. Default 15 mg/dL (0.8 mmol/L).",
                    "De waarde schuift nooit verder vooruit dan dit. Standaard 15 mg/dL (0,8 mmol/L)."
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary.copy(alpha = libre3Alpha)
            )
            Slider(
                value = libre3FilterMaxLead.toFloat().coerceIn(0f, 30f),
                onValueChange = { v ->
                    scope.launch { settings.setLibre3FilterMaxLeadMgdl(v.roundToInt().toDouble()) }
                },
                valueRange = 0f..30f,
                steps = 29,
                enabled = libre3FilterEnabled
            )

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(
                    onClick = {
                        scope.launch {
                            settings.setLibre3FilterAlpha(Libre3Filter.DEFAULT_ALPHA)
                            settings.setLibre3FilterLeadMinutes(Libre3Filter.DEFAULT_LEAD_MINUTES)
                            settings.setLibre3FilterMaxLeadMgdl(Libre3Filter.DEFAULT_MAX_LEAD_MGDL)
                        }
                    },
                    enabled = libre3FilterEnabled
                ) { Text(tr("Reset to defaults", "Standaardwaarden")) }
            }
        }
    }
}
