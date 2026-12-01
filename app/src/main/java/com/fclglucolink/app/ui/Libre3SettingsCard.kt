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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.fclglucolink.app.data.AppSettings
import com.fclglucolink.app.sensor.libre3.Libre3LibreViewLogin
import com.fclglucolink.app.smoothing.Libre3FilterStrength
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
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Libre3SettingsCard(settings: AppSettings, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()

    val libreViewEnabled by settings.libre3LibreViewEnabled.collectAsState(initial = false)
    val libreViewAccountId by settings.libre3LibreViewAccountId.collectAsState(initial = null)
    val libre3FilterEnabled by settings.libre3FilterEnabled.collectAsState(initial = false)
    val libre3FilterStrength by settings.libre3FilterStrength.collectAsState(initial = Libre3FilterStrength.MEDIUM)
    val libre3BreakInEnabled by settings.libre3BreakInFilterEnabled.collectAsState(initial = false)
    val libre3BreakInDurationHours by settings.libre3BreakInFilterDurationHours.collectAsState(initial = 24.0)
    val libre3BreakOutEnabled by settings.libre3BreakOutFilterEnabled.collectAsState(initial = false)
    val libre3BreakOutDurationHours by settings.libre3BreakOutFilterDurationHours.collectAsState(initial = 48.0)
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
                                        // RONDE 280 (Task A fase 3) — apiKey/baseUrl/userToken nu ook
                                        // bewaren, zodat de upload-stap (Libre3LibreViewUploader.kt)
                                        // niet voor elke meting opnieuw hoeft in te loggen.
                                        settings.setLibre3LibreViewSession(result.apiKey, result.baseUrl, result.userToken)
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
                        "It smooths the readings, damps a fall a bit more heavily than a rise " +
                        "(safe for dosing: FCLvNext never doses on a fall), and moves the value a " +
                        "little forward along the trend on a rise so it shows up sooner. In the " +
                        "chart, an open circle is the raw reading and the line is the filtered " +
                        "value. The raw readings are always saved, so other filters can be tried " +
                        "later. When this slot is set as \"Send BG to AAPS from\" (Settings), the " +
                        "5-minute snapshot sent to AAPS is this filtered value, not the raw one.",
                    "Filter voor de 1-minuut metingen van een Libre 3 (sensor \"FreeStyle Libre 3\"). " +
                        "Het maakt de metingen gladder, dempt een daling wat zwaarder dan een " +
                        "stijging (veilig voor de dosering: FCLvNext doseert nooit op een daling), " +
                        "en schuift de waarde bij een stijging een stukje vooruit langs de trend " +
                        "zodat die eerder zichtbaar is. In de grafiek is een open cirkel de ruwe " +
                        "meting en de lijn de gefilterde waarde. De ruwe metingen worden altijd " +
                        "bewaard, zodat later andere filters geprobeerd kunnen worden. Staat dit " +
                        "slot bij \"Zend BG naar AAPS vanaf\" (Instellingen), dan is de " +
                        "5-minuten-momentopname die naar AAPS gaat deze gefilterde waarde, niet de " +
                        "ruwe."
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary
            )

            // RONDE 283 (op verzoek: "ipv de schuiven er een 3 knoppen systeem moet komen met
            // weak/medium/strong") — vervangt de drie losse sliders (alpha/lead/max-lead) door
            // één Libre3FilterStrength-keuze, zelfde SegmentedButton-opzet als de algemene
            // "Filtersterkte" in SettingsScreen.kt. Weak = bijna geen filtering (hoog alpha, de
            // meeste lead), Strong = de sterkste filtering (rustigst/vlakst) — zie
            // Libre3Filter.kt's kdoc bij de enum.
            val libre3Alpha = if (libre3FilterEnabled) 1.0f else 0.38f

            HorizontalDivider()
            Text(
                tr("Filtering strength", "Filtersterkte"),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = libre3Alpha)
            )
            Text(
                tr(
                    "Weak = barely any filtering (follows the sensor closely). Strong = the " +
                        "most filtering (calmest, flattest) — separate from the break-in/break-" +
                        "out filters below.",
                    "Weak = bijna geen filtering (volgt de sensor dicht). Strong = de meeste " +
                        "filtering (rustigst, vlakst) — los van het inloop-/uitloopfilter hieronder."
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary.copy(alpha = libre3Alpha)
            )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                Libre3FilterStrength.entries.forEachIndexed { index, option ->
                    SegmentedButton(
                        selected = libre3FilterStrength == option,
                        enabled = libre3FilterEnabled,
                        onClick = { scope.launch { settings.setLibre3FilterStrength(option) } },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = Libre3FilterStrength.entries.size)
                    ) {
                        Text(option.displayLabel)
                    }
                }
            }

            // RONDE 283 (op verzoek: "daarnaast moet denk ik ook op deze kaart een eigen inloop en
            // uitloop filter instelbaar zijn. De uitleg van met name de in en uitloop kan
            // verwijzen naar het algemene filter en kan heel beknopt") — eigen Libre3-instellingen
            // (LIBRE3_FILTER_BREAK_IN/OUT_*), losgekoppeld van de algemene inloop-/uitloopkaart in
            // Instellingen; uitleg hier bewust kort, verwijst naar die kaart voor het volledige
            // mechanisme. Zie BleConnectionService.kt's computeLibre3BreakInDecayFactor/
            // computeLibre3BreakOutDecayFactor voor hoe dit op alpha/lead inwerkt.
            HorizontalDivider()
            val libre3BreakInAlpha = if (libre3FilterEnabled) 1.0f else 0.38f
            Text(
                tr("Break-in filter", "Inloopfilter"),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = libre3BreakInAlpha)
            )
            Text(
                tr(
                    "Extra damping right after a new sensor starts, same idea as the break-in " +
                        "filter in Settings (see there for details).",
                    "Extra demping vlak na het starten van een nieuwe sensor, zelfde idee als het " +
                        "inloopfilter in Instellingen (zie daar voor de volledige uitleg)."
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary.copy(alpha = libre3BreakInAlpha)
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Switch(
                    checked = libre3BreakInEnabled,
                    enabled = libre3FilterEnabled,
                    onCheckedChange = { enabled -> scope.launch { settings.setLibre3BreakInFilterEnabled(enabled) } }
                )
            }
            val libre3BreakInDurationInteractive = libre3FilterEnabled && libre3BreakInEnabled
            val libre3BreakInDurationAlpha = if (libre3BreakInDurationInteractive) 1.0f else 0.38f
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    tr("Duration", "Duur"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = libre3BreakInDurationAlpha)
                )
                Text(
                    "${libre3BreakInDurationHours.roundToInt()}h",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = libre3BreakInDurationAlpha)
                )
            }
            Slider(
                value = libre3BreakInDurationHours.toFloat().coerceIn(1f, 72f),
                onValueChange = { v -> scope.launch { settings.setLibre3BreakInFilterDurationHours(v.roundToInt().toDouble()) } },
                valueRange = 1f..72f,
                steps = 70,
                enabled = libre3BreakInDurationInteractive
            )

            HorizontalDivider()
            val libre3BreakOutAlpha = if (libre3FilterEnabled) 1.0f else 0.38f
            Text(
                tr("Break-out filter", "Uitloopfilter"),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = libre3BreakOutAlpha)
            )
            Text(
                tr(
                    "Extra damping right before a sensor's end of life, mirrors the break-in " +
                        "filter above — uses the exact end from the NFC activation when known, " +
                        "see the break-out filter in Settings for the full idea.",
                    "Extra demping vlak voor het einde van de looptijd, spiegelbeeld van het " +
                        "inloopfilter hierboven — gebruikt het exacte einde uit de NFC-activering " +
                        "als dat bekend is; zie het uitloopfilter in Instellingen voor de volledige " +
                        "uitleg."
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary.copy(alpha = libre3BreakOutAlpha)
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Switch(
                    checked = libre3BreakOutEnabled,
                    enabled = libre3FilterEnabled,
                    onCheckedChange = { enabled -> scope.launch { settings.setLibre3BreakOutFilterEnabled(enabled) } }
                )
            }
            val libre3BreakOutDurationInteractive = libre3FilterEnabled && libre3BreakOutEnabled
            val libre3BreakOutDurationAlpha = if (libre3BreakOutDurationInteractive) 1.0f else 0.38f
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    tr("Duration", "Duur"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = libre3BreakOutDurationAlpha)
                )
                Text(
                    "${libre3BreakOutDurationHours.roundToInt()}h",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = libre3BreakOutDurationAlpha)
                )
            }
            // RONDE 283 — zelfde RTL-trucje als het algemene uitloopfilter in SettingsScreen.kt:
            // alleen de Slider wordt gespiegeld, zodat "langer maken" ook visueel naar links trekt
            // (duidelijke aanwijzing dat deze duur vanaf het EINDE terugtelt, niet vanaf de start).
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                Slider(
                    value = libre3BreakOutDurationHours.toFloat().coerceIn(1f, 96f),
                    onValueChange = { v -> scope.launch { settings.setLibre3BreakOutFilterDurationHours(v.roundToInt().toDouble()) } },
                    valueRange = 1f..96f,
                    steps = 94,
                    enabled = libre3BreakOutDurationInteractive
                )
            }
        }
    }
}
