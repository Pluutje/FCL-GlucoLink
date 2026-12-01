package com.fclglucolink.app.sensor.libre3

import android.os.Build
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * ============================================================================
 * Libre3LibreViewLogin — echte LibreView-inlog (RONDE 270, Task A fase 2)
 * ============================================================================
 *
 * 29/11/2026 (editor, RONDE 270, op verzoek "eerst LibreView-login uitzoeken en bouwen") —
 * uitgezocht door JugglucoNG's eigen bronbestanden te lezen, NIET door webresearch (dit keer stond
 * de complete inlogflow gewoon lokaal beschikbaar in `Libreview.java` + `javasettings.cpp`). Drie
 * stappen, elke stap levert iets op dat de volgende nodig heeft:
 *
 * 1. GET [CONFIG_DISCOVERY_URL] (een vast adres, géén login nodig) -> JSON met veld
 *    `"Configuration"`: een URL naar het échte config-bestand.
 * 2. GET die `Configuration`-URL -> JSON met `"newYuUrl"` (de echte API-basis-URL, verandert
 *    kennelijk af en toe server-kant, vandaar deze twee ontdekkingsstappen) en `"newYuApiKey"`
 *    (nodig als `x-api-key`-header bij stap 3).
 * 3. POST naar `<newYuUrl>/api/nisperson/getauthentication` met e-mail/wachtwoord -> JSON met
 *    `"result".AccountId` (een string, bij LibreView een UUID) en `"result".UserToken`.
 *
 * Belangrijkste vondst: de 32-bit "account-ID" die `dp_activation.hpp`'s NFC-activeringscommando
 * nodig heeft, is NIET de AccountId-string zelf (die past niet in 32 bit) en ook niet een simpele
 * string->int-omzetting — het is een FNV-1a-variant-hash die JugglucoNG zelf berekent
 * (`javasettings.cpp`'s `getlibreaccountidnumber()`), over een VAST 36-bytes-groot, met nullen
 * opgevuld buffer (de AccountId-string plus opvulnullen tot 36 bytes — niet alleen de
 * string-bytes!). [accountIdNumberFromAccountId] repliceert dat exact: zelfde 36-byte buffer,
 * zelfde vermenigvuldiger `0x811C9DC5`, zelfde volgorde. Zonder deze exacte replicatie zou een
 * via LibreView gekoppeld account toch een ANDER getal opleveren dan de sensor straks bij
 * activering ziet, en zou de koppeling zinloos zijn.
 *
 * Wachtwoord nooit loggen (zelfde regel als Dexcom G6-transmitter-ID): [login]'s eigen logging
 * bevat nooit het wachtwoord, alleen de lengte.
 */
object Libre3LibreViewLogin {

    private const val CONFIG_DISCOVERY_URL =
        "https://fsll3.freestyleserver.com/Payloads/Mobile/FSLibre3/Android/Assets/3.3.0/DE.json"
    private const val GATEWAY_TYPE = "FSLibreLink3.Android"
    private const val ABBOTT_PLATFORM_HEADER = "Android/%s/FSL3/3.3.0.9092"
    private const val APP_VERSION = "3.3.0"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 15_000

    /** Vaste grootte van JugglucoNG's `libreviewAccountID`-buffer (`settings.hpp`'s
     *  `std::array<char, 36>`) — zie de kdoc hierboven, dit MOET exact matchen. */
    private const val ACCOUNT_ID_BUFFER_SIZE = 36

    sealed interface LoginResult {
        data class Success(
            val accountId: String,
            /** Het getal dat de NFC-activering straks nodig heeft, zie kdoc hierboven. */
            val accountIdNumber: Long,
            val userToken: String,
            // RONDE 280 (Task A fase 3) — tot nu toe alleen gebruikt binnen deze login-call en
            // daarna weggegooid; de upload-stap (Libre3LibreViewUploader.kt) heeft ze allebei
            // zelf ook nodig (x-api-key-header, basis-URL voor /api/measurements) en logt dus
            // niet opnieuw in voor elke upload-poging als deze twee al bekend zijn.
            val apiKey: String,
            val baseUrl: String
        ) : LoginResult
        data class Failed(val reason: String) : LoginResult
    }

    /**
     * Voert de volledige 3-staps-inlog uit. Blocking I/O (zelfde stijl als `GitHubApi.kt`) — de
     * aanroeper zorgt voor `withContext(Dispatchers.IO)`.
     */
    fun login(email: String, password: String): LoginResult {
        if (email.isBlank() || password.isBlank()) {
            return LoginResult.Failed("E-mailadres of wachtwoord is leeg")
        }
        val configUrl = runCatching { fetchConfigUrl() }.getOrElse {
            return LoginResult.Failed("Configuratie-adres ophalen mislukt: ${it.message}")
        } ?: return LoginResult.Failed("Configuratie-adres ophalen mislukt (geen 'Configuration'-veld)")

        val (baseUrl, apiKey) = runCatching { fetchBaseUrlAndApiKey(configUrl) }.getOrElse {
            return LoginResult.Failed("LibreView-serveradres ophalen mislukt: ${it.message}")
        } ?: return LoginResult.Failed("LibreView-serveradres ophalen mislukt (geen 'newYuUrl'-veld)")

        return runCatching { authenticate(baseUrl, apiKey, email, password) }.getOrElse {
            LoginResult.Failed("Inloggen bij LibreView mislukt: ${it.message}")
        }
    }

    private fun fetchConfigUrl(): String? {
        val connection = URL(CONFIG_DISCOVERY_URL).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            return JSONObject(body).optString("Configuration").takeIf { it.isNotBlank() }
        } finally {
            connection.disconnect()
        }
    }

    private fun fetchBaseUrlAndApiKey(configUrl: String): Pair<String, String>? {
        val connection = URL(configUrl).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val baseUrl = json.optString("newYuUrl").takeIf { it.isNotBlank() } ?: return null
            val apiKey = json.optString("newYuApiKey")
            return baseUrl to apiKey
        } finally {
            connection.disconnect()
        }
    }

    /**
     * 29/11/2026 (editor, RONDE 271, live-melding: "LibreView wees de inlog af (status=20,
     * reden=wrongDeviceForUser)" met een door de gebruiker 3x geverifieerd correct wachtwoord) —
     * root cause: dit is GEEN login-fout. `Libreview.java`'s `postgetauth()` kent dit exacte geval
     * (status=20, reason="wrongDeviceForUser") en behandelt het als verwacht, niet als mislukking:
     * LibreView herkent het willekeurig gegenereerde [deviceId] van dit (nieuwe) toestel niet als
     * horend bij het account, en wil dat eerst expliciet bevestigd zien via een tweede aanvraag met
     * `"SetDevice": true`. De oorspronkelijke implementatie stuurde die tweede aanvraag nooit —
     * elke login op een nog onbekend toestel zou dus altijd falen, wachtwoord correct of niet.
     * Nu: bij precies dit geval één keer opnieuw proberen met `setDevice = true` (zelfde als
     * `Libreview.java`'s `continue` in zijn `while(true)`-lus, maar hier begrensd tot één extra
     * poging in plaats van een onbegrensde lus — één keer volstaat, LibreView's eigen gedrag
     * verandert niet meer na die bevestiging).
     */
    private fun authenticate(baseUrl: String, apiKey: String, email: String, password: String): LoginResult {
        val locale = Locale.getDefault()
        val culture = "${locale.language}-${locale.country}"
        val deviceId = java.util.UUID.randomUUID().toString()

        val first = performAuthRequest(baseUrl, apiKey, email, password, culture, deviceId, setDevice = false)
        val (code, responseBody) = first
        if (code != HttpURLConnection.HTTP_OK) {
            return LoginResult.Failed("LibreView antwoordde met HTTP $code")
        }
        var response = JSONObject(responseBody)
        var status = response.optInt("status", -1)
        if (status == 20 && response.optString("reason") == "wrongDeviceForUser") {
            // Zie kdoc hierboven — dit is LibreView's normale "nieuw toestel, bevestig"-stap.
            val (retryCode, retryBody) = performAuthRequest(baseUrl, apiKey, email, password, culture, deviceId, setDevice = true)
            if (retryCode != HttpURLConnection.HTTP_OK) {
                return LoginResult.Failed("LibreView antwoordde met HTTP $retryCode (na SetDevice-herhaling)")
            }
            response = JSONObject(retryBody)
            status = response.optInt("status", -1)
        }
        if (status != 0) {
            val reason = response.optString("reason", null)
                ?: response.optJSONObject("data")?.optString("message", "onbekend")
                ?: "onbekend"
            return LoginResult.Failed("LibreView wees de inlog af (status=$status, reden=$reason)")
        }
        val result = response.optJSONObject("result")
            ?: return LoginResult.Failed("LibreView-antwoord mist 'result'-veld")
        val accountId = result.optString("AccountId").takeIf { it.isNotBlank() }
            ?: return LoginResult.Failed("LibreView-antwoord mist 'AccountId'")
        val userToken = result.optString("UserToken", "")
        return LoginResult.Success(
            accountId = accountId,
            accountIdNumber = accountIdNumberFromAccountId(accountId),
            userToken = userToken,
            apiKey = apiKey,
            baseUrl = baseUrl
        )
    }

    /** Eén POST naar `getauthentication`, met of zonder `SetDevice` — zie [authenticate]'s kdoc
     *  voor waarom dit soms twee keer nodig is. Retourneert (HTTP-code, ruwe response-body). */
    private fun performAuthRequest(
        baseUrl: String,
        apiKey: String,
        email: String,
        password: String,
        culture: String,
        deviceId: String,
        setDevice: Boolean
    ): Pair<Int, String> {
        val requestJson = JSONObject().apply {
            put("Culture", culture)
            put("DeviceId", deviceId)
            put("Password", password)
            put("SetDevice", setDevice)
            put("UserName", email)
            put("Domain", "Libreview")
            put("GatewayType", GATEWAY_TYPE)
        }
        val bodyBytes = requestJson.toString().toByteArray(Charsets.UTF_8)

        val connection = URL("$baseUrl/api/nisperson/getauthentication").openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Platform", "Android")
            connection.setRequestProperty("Version", APP_VERSION)
            connection.setRequestProperty(
                "Abbott-ADC-App-Platform",
                String.format(ABBOTT_PLATFORM_HEADER, Build.VERSION.RELEASE)
            )
            connection.setRequestProperty("Accept-Language", culture)
            connection.setRequestProperty("x-api-key", apiKey)
            connection.setRequestProperty("x-newyu-token", "")
            connection.setRequestProperty("Content-Length", bodyBytes.size.toString())

            connection.outputStream.use { it.write(bodyBytes) }

            val code = connection.responseCode
            val stream = if (code == HttpURLConnection.HTTP_OK) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
            return code to body
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Repliceert `javasettings.cpp`'s `getlibreaccountidnumber()` exact: een FNV-1a-achtige hash
     * over een VAST 36-bytes-groot, met nullen opgevuld buffer (zie kdoc bovenaan het bestand).
     * Levert hetzelfde 32-bit getal op dat de echte JugglucoNG-app bij NFC-activering zou
     * gebruiken voor hetzelfde LibreView-account.
     */
    fun accountIdNumberFromAccountId(accountId: String): Long {
        val buffer = ByteArray(ACCOUNT_ID_BUFFER_SIZE)
        val idBytes = accountId.toByteArray(Charsets.UTF_8)
        idBytes.copyInto(buffer, 0, 0, minOf(idBytes.size, ACCOUNT_ID_BUFFER_SIZE))
        var res = 0
        for (byteVal in buffer) {
            // Plain `char` is UNSIGNED by default on Android/ARM (AAPCS) — JugglucoNG builds
            // arm64-v8a as its main ABI and sets no -fsigned-char, so `el` in the C++ loop is a
            // value 0..255, not -128..127. Must mask with 0xFF here or every byte >=0x80 in the
            // AccountId (hex digits in a UUID are never that high, but the XOR runs over the
            // zero-padding tail too — those are always 0, so this mostly matters for correctness
            // in principle, not for today's actual UUID format) would XOR the wrong bit pattern.
            res = (res * 0x811C9DC5.toInt()) xor (byteVal.toInt() and 0xFF)
        }
        return res.toLong() and 0xFFFFFFFFL
    }
}
