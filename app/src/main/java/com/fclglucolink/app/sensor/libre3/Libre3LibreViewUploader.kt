package com.fclglucolink.app.sensor.libre3

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import com.fclglucolink.app.data.AppSettings
import com.fclglucolink.app.data.GlucoseReadingStore
import com.fclglucolink.app.logging.DiagnosticFileLogger
import com.fclglucolink.app.sensor.GlucoseReading
import com.fclglucolink.app.sensor.SensorSlot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/**
 * ============================================================================
 * Libre3LibreViewUploader — metingen naar LibreView zenden (RONDE 280/281, Task A fase 3)
 * ============================================================================
 *
 * 30/11/2026 (editor, RONDE 280, op verzoek "kun je het zenden naar libreview implementeren",
 * na eerst gezamenlijk JugglucoNG's eigen bron te hebben gelezen: `Libreview.java`,
 * `libreview.cpp`, `newlibre3.cpp`, `libreview.hpp`, `serial.hpp`) — poort van JugglucoNG's
 * Libre3-upload-pad, met dezelfde drie bouwstenen:
 *
 * 1. Eén keer per sensor: `PUT /api/nisperson` ([registerSensor]) — zonder dit weigert LibreView
 *    de metingen (JugglucoNG's `putwhenneeded()`).
 * 2. Eén `POST /api/measurements` per batch ([postMeasurements]) met het grote JSON-document dat
 *    [buildBody] opbouwt — zelfde velden als `newlibre3.cpp`'s sjabloon, nu met
 *    `org.json.JSONObject` i.p.v. handmatige string-opbouw (de volgorde van JSON-velden maakt
 *    voor een server niets uit, dus dat hoeft niet byte-exact te matchen).
 * 3. Record-nummer: [historForSerial]/[unalf] repliceren `newlibre3.cpp`'s hash over het
 *    sensor-serienummer (hoeft geen byte-exacte match met Abbotts eigen app te zijn — LibreView
 *    gebruikt dit alleen om te herkennen welke metingen bij welke sensor horen en dubbele
 *    uploads te negeren; zolang elke fysieke sensor een eigen stabiele waarde krijgt, werkt dit
 *    net zo goed).
 *
 * 30/11/2026 (editor, RONDE 281, op verzoek: "ik wil wel een inhaalslag. De gehele sensor moet
 * uiteraard in libreview komen... of het niet slimmer is om 1 keer per uur te connecten met
 * libreview en dan 60 waarden in 1 keer sturen", en vervolgens "LibreView mag geen gaten
 * vertonen maar het moet ook niet zo zijn dat iedere poging te zenden de telefoon iedere minuut
 * een tijdje blokkeert") — volledig herschreven van "stuur de nieuwste meting bij elke nieuwe
 * minuut" naar batch-upload:
 *
 * - FCLGlucoLink slaat toch al ELKE 1-minuut-meting lokaal op (GlucoseReadingStore, Room) — die
 *   tabel IS de backlog, er is geen apart in-memory "nog te versturen"-lijstje meer nodig. Een
 *   simpele cursor per slot ([AppSettings.getLibre3LibreViewLastSentAtMsOnce]/
 *   `setLibre3LibreViewLastSentAtMs`, "tot en met dit tijdstip al verstuurd") bepaalt bij elke
 *   poging precies welke rijen nog moeten: `readingStore.readingsSince(slot, cursor, limit)`.
 * - Die cursor overleeft een app-herstart EN een offline-periode van willekeurige lengte: de
 *   eerstvolgende geslaagde poging stuurt gewoon alles wat sindsdien lokaal is opgeslagen, in
 *   batches van max [BATCH_LIMIT] regels per POST (zodat één poging nooit een onbegrensd grote
 *   JSON probeert te versturen) — zie [attemptBatchUpload]'s binnenste lus. Dat is de "geen
 *   gaten"-garantie.
 * - [BleConnectionService.libreViewUploadLoopForLibre3] (in `sensor/ble/`) roept
 *   [attemptBatchUpload] maar op drie momenten aan: bij het starten van de verbinding (vangt een
 *   net teruggekeerd netwerk/een nieuwe sensor meteen op), elk uur via
 *   [Libre3LibreViewUploadAlarm] (dezelfde Doze-vrije AlarmManager-wekker-architectuur als de
 *   bestaande 5-minuten-AAPS-poort), en éénmalig bij het stoppen van die lus (flush vóór een
 *   sensorwissel/-loskoppeling). Dat is de "niet elke minuut de telefoon belasten"-kant: normaal
 *   gesproken dus hooguit 1 netwerkverbinding per uur per slot, niet 60.
 * - [ensureNetworkCallback]/[connectedSlots]: zonder netwerk doet een poging simpelweg niets (de
 *   data staat toch al veilig lokaal) — maar zodra Android's eigen `ConnectivityManager` een
 *   netwerk-event geeft, wordt voor elke op dat moment verbonden Libre3-slot meteen een extra
 *   poging gedaan, in plaats van tot de volgende volle uur-tik te wachten. Zelfde event-gedreven
 *   aanpak als JugglucoNG's `networkpresent()`-JNI-functie, geen eigen polling-timer.
 */
object Libre3LibreViewUploader {

    private const val GATEWAY_TYPE = "FSLibreLink3.Android"
    private const val APP_VERSION = "3.3.0"
    private const val ABBOTT_PLATFORM_HEADER = "Android/%s/FSL3/3.3.0.9092"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 20_000

    /** Max aantal metingen per POST — bij een lange offline-periode stuurt [attemptBatchUpload]
     *  er dan meerdere achter elkaar binnen dezelfde poging, in plaats van één onbegrensd grote
     *  JSON op te bouwen. 360 = 6 uur aan 1-minuut-data, ruim boven de normale ~60/uur. */
    private const val BATCH_LIMIT = 360

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val uploadMutex = Mutex()

    /** Welke slots momenteel een actieve Libre3-verbinding hebben — alleen gebruikt om te weten
     *  wie te hervatten zodra het netwerk teruggekomen is, zie [ensureNetworkCallback]. */
    private val connectedSlots = ConcurrentHashMap<SensorSlot, Context>()
    private var networkCallbackRegistered = false

    /** Aanroepen vanuit BleConnectionService.kt's `libreViewUploadLoopForLibre3()` zodra die lus
     *  start, zodat een netwerk-terugkeer-event weet welke slot(s) te hervatten. */
    fun onLoopStarted(context: Context, slot: SensorSlot) {
        val appContext = context.applicationContext
        connectedSlots[slot] = appContext
        ensureNetworkCallback(appContext)
    }

    fun onLoopStopped(slot: SensorSlot) {
        connectedSlots.remove(slot)
    }

    /** De daadwerkelijke poging: logt in/registreert waar nodig, stuurt alles sinds de laatst
     *  bewaarde cursor, in batches van max [BATCH_LIMIT]. Geeft `true` terug als er niets te doen
     *  was of alles gelukt is, `false` bij een fout (netwerk of LibreView). Nooit een exception
     *  naar de aanroeper — die vangt zelf al met `runCatching` af, maar dit object logt zelf al
     *  de reden, zie de losse `DiagnosticFileLogger.log(...)`-regels hieronder. */
    suspend fun attemptBatchUpload(context: Context, slot: SensorSlot): Boolean {
        val appContext = context.applicationContext
        val settings = AppSettings(appContext)
        if (!settings.isLibre3LibreViewEnabledOnce()) return true
        if (!hasInternet(appContext)) {
            DiagnosticFileLogger.log("LibreView (slot=${slot.suffix}): geen netwerk, poging overgeslagen (data staat al lokaal, volgt later alsnog)")
            return false
        }
        val state = Libre3StateStore.load(appContext, slot) ?: return true
        val readingStore = GlucoseReadingStore(appContext)
        return uploadMutex.withLock {
            var ok = true
            while (ok) {
                val afterMs = settings.getLibre3LibreViewLastSentAtMsOnce(slot) ?: (state.sensorStartMs - 1L)
                val batch = readingStore.readingsSince(slot, afterMs, BATCH_LIMIT)
                if (batch.isEmpty()) break
                ok = runCatching { uploadBatch(settings, slot, state.serial, state.sensorStartMs, batch) }
                    .onFailure {
                        DiagnosticFileLogger.log(
                            "LibreView (slot=${slot.suffix}): upload mislukt: ${it.javaClass.simpleName}: ${it.message}"
                        )
                    }
                    .getOrDefault(false)
                if (ok) {
                    settings.setLibre3LibreViewLastSentAtMs(slot, batch.last().timestampMs)
                    DiagnosticFileLogger.log(
                        "LibreView (slot=${slot.suffix}): ${batch.size} meting(en) verstuurd, cursor nu " +
                            java.text.SimpleDateFormat("dd-MM HH:mm", Locale.US).format(Date(batch.last().timestampMs))
                    )
                    // Minder dan de limiet terug = er was geen backlog meer te halen, dus klaar.
                    if (batch.size < BATCH_LIMIT) break
                }
            }
            ok
        }
    }

    // ---------------------------------------------------------------- netwerk (event-gedreven, zie klasse-kdoc)

    private fun ensureNetworkCallback(context: Context) {
        if (networkCallbackRegistered) return
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val registered = runCatching {
            cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val slots = connectedSlots.entries.toList()
                    if (slots.isEmpty()) return
                    DiagnosticFileLogger.log("LibreView: netwerk terug, ${slots.size} verbonden slot(s) meteen proberen in te halen")
                    slots.forEach { (slot, ctx) ->
                        scope.launch { runCatching { attemptBatchUpload(ctx, slot) } }
                    }
                }
            })
        }
        if (registered.isSuccess) {
            networkCallbackRegistered = true
        } else {
            DiagnosticFileLogger.log("LibreView: netwerk-callback registreren mislukt: ${registered.exceptionOrNull()?.message}")
        }
    }

    private fun hasInternet(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    // ---------------------------------------------------------------- upload pijplijn (één batch)

    private suspend fun uploadBatch(
        settings: AppSettings,
        slot: SensorSlot,
        serial: String,
        sensorStartMs: Long,
        batch: List<GlucoseReading>,
        isRetryAfterReauth: Boolean = false
    ): Boolean {
        val session = settings.getLibre3LibreViewSessionOnce() ?: login(settings) ?: run {
            DiagnosticFileLogger.log("LibreView (slot=${slot.suffix}): geen sessie en inloggen mislukt (e-mail/wachtwoord ingevuld?)")
            return false
        }
        val registeredSerial = settings.getLibre3LibreViewRegisteredSerialOnce(slot)
        val needsSensorStart = registeredSerial != serial
        if (needsSensorStart) {
            if (!registerSensor(session, serial)) {
                if (!isRetryAfterReauth) {
                    settings.clearLibre3LibreViewSession()
                    login(settings) ?: return false
                    return uploadBatch(settings, slot, serial, sensorStartMs, batch, isRetryAfterReauth = true)
                }
                DiagnosticFileLogger.log("LibreView (slot=${slot.suffix}): sensor registreren (putsensor) mislukt")
                return false
            }
            settings.setLibre3LibreViewRegisteredSerial(slot, serial)
        }
        val deviceId = settings.getOrCreateLibre3LibreViewDeviceIdOnce()
        val body = buildBody(session, serial, sensorStartMs, batch, deviceId, sendSensorStart = needsSensorStart)
        val (code, responseBody) = postMeasurements(session, body)
        if (code != HttpURLConnection.HTTP_OK) {
            DiagnosticFileLogger.log("LibreView (slot=${slot.suffix}): postmeasurements HTTP $code")
            return false
        }
        val json = runCatching { JSONObject(responseBody) }.getOrNull()
        val status = json?.optInt("status", -1) ?: -1
        if (status != 0) {
            val reason = json?.optString("reason")?.takeIf { it.isNotBlank() } ?: "onbekend"
            DiagnosticFileLogger.log("LibreView (slot=${slot.suffix}): status=$status reden=$reason")
            // Zelfde geval als Libreview.java's postmeasurements(): het token is niet (meer)
            // geldig voor dit toestel — eenmalig opnieuw inloggen en de batch herhalen.
            if (status == 20 && reason == "wrongDeviceInToken" && !isRetryAfterReauth) {
                settings.clearLibre3LibreViewSession()
                login(settings) ?: return false
                return uploadBatch(settings, slot, serial, sensorStartMs, batch, isRetryAfterReauth = true)
            }
            return false
        }
        return true
    }

    private suspend fun login(settings: AppSettings): Libre3LibreViewSession? {
        val email = settings.getLibre3LibreViewEmailOnce()
        val password = settings.getLibre3LibreViewPasswordOnce()
        if (email.isNullOrBlank() || password.isNullOrBlank()) return null
        return when (val result = Libre3LibreViewLogin.login(email, password)) {
            is Libre3LibreViewLogin.LoginResult.Success -> {
                settings.setLibre3LibreViewAccountId(result.accountIdNumber)
                settings.setLibre3LibreViewSession(result.apiKey, result.baseUrl, result.userToken)
                Libre3LibreViewSession(result.apiKey, result.baseUrl, result.userToken)
            }
            is Libre3LibreViewLogin.LoginResult.Failed -> {
                DiagnosticFileLogger.log("LibreView: (her)inloggen mislukt: ${result.reason}")
                null
            }
        }
    }

    /** `PUT /api/nisperson` — Libreview.java's `putsensor()`/`getputtext()`. */
    private fun registerSensor(session: Libre3LibreViewSession, serial: String): Boolean {
        val domainData = JSONObject().put("activeSensor", serial).toString()
        val bodyJson = JSONObject().apply {
            put("DomainData", domainData)
            put("UserToken", session.userToken)
            put("Domain", "Libreview")
            put("GatewayType", GATEWAY_TYPE)
        }
        val bytes = bodyJson.toString().toByteArray(Charsets.UTF_8)
        val connection = URL("${session.baseUrl}/api/nisperson").openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "PUT"
            connection.doOutput = true
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            connection.outputStream.use { it.write(bytes) }
            val code = connection.responseCode
            val stream = if (code == HttpURLConnection.HTTP_OK) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code != HttpURLConnection.HTTP_OK) return false
            runCatching { JSONObject(body).optInt("status", -1) }.getOrDefault(-1) == 0
        } catch (t: Throwable) {
            DiagnosticFileLogger.log("LibreView: putsensor mislukt: ${t.message}")
            false
        } finally {
            connection.disconnect()
        }
    }

    /** `POST /api/measurements` — Libreview.java's `postmeasurements()`. */
    private fun postMeasurements(session: Libre3LibreViewSession, body: String): Pair<Int, String> {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val connection = URL("${session.baseUrl}/api/measurements").openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Platform", "Android")
            connection.setRequestProperty("Version", APP_VERSION)
            connection.setRequestProperty("Abbott-ADC-App-Platform", String.format(ABBOTT_PLATFORM_HEADER, Build.VERSION.RELEASE))
            val locale = Locale.getDefault()
            connection.setRequestProperty("Accept-Language", "${locale.language}-${locale.country}")
            connection.setRequestProperty("x-api-key", session.apiKey)
            connection.setRequestProperty("x-newyu-token", session.userToken)
            connection.outputStream.use { it.write(bytes) }
            val code = connection.responseCode
            val stream = if (code == HttpURLConnection.HTTP_OK) connection.inputStream else connection.errorStream
            val respBody = stream?.bufferedReader()?.use { it.readText() } ?: ""
            code to respBody
        } finally {
            connection.disconnect()
        }
    }

    // ---------------------------------------------------------------- JSON-body (poort van newlibre3.cpp)

    private val LIBRE3_CAPABILITIES = JSONArray(
        listOf(
            "scheduledContinuousGlucose", "unscheduledContinuousGlucose", "currentGlucose",
            "insulin", "food",
            "generic-com.abbottdiabetescare.informatics.exercise",
            "generic-com.abbottdiabetescare.informatics.ondemandalarm.low",
            "generic-com.abbottdiabetescare.informatics.ondemandalarm.high",
            "generic-com.abbottdiabetescare.informatics.ondemandalarm.projectedlow",
            "generic-com.abbottdiabetescare.informatics.ondemandalarm.projectedhigh",
            "generic-com.abbottdiabetescare.informatics.customnote",
            "generic-com.abbottdiabetescare.informatics.sensorstart",
            "generic-com.abbottdiabetescare.informatics.sensorEnd",
            "generic-com.abbottdiabetescare.informatics.isfGlucoseAlarm",
            "generic-com.abbottdiabetescare.informatics.alarmSetting",
            "generic-com.abbottdiabetescare.informatics.bleDisconnect",
            "generic-com.abbottdiabetescare.informatics.bleReconnect",
            "generic-com.abbottdiabetescare.informatics.error"
        )
    )

    private fun buildBody(
        session: Libre3LibreViewSession,
        serial: String,
        sensorStartMs: Long,
        batch: List<GlucoseReading>,
        deviceId: String,
        sendSensorStart: Boolean
    ): String {
        val locale = Locale.getDefault()
        val now = Date()
        val deviceData = JSONObject().apply {
            put(
                "deviceSettings",
                JSONObject().apply {
                    // "UOM" is zuiver cosmetisch (LibreView's eigen weergave-eenheid) — de
                    // verzonden waarde zelf (valueInMgPerDl) is altijd mg/dL, ongeacht de
                    // weergave-instelling van de gebruiker in FCLGlucoLink zelf (zie
                    // ManualScreen.kt's "Display unit"-sectie), dus hier altijd mg/dL.
                    put("factoryConfig", JSONObject().put("UOM", "mg/dL"))
                    put("firmwareVersion", APP_VERSION)
                    put(
                        "miscellaneous",
                        JSONObject().apply {
                            put("selectedLanguage", locale.language)
                            put("valueGlucoseTargetRangeLowInMgPerDl", 70)
                            put("valueGlucoseTargetRangeHighInMgPerDl", 180)
                            put("selectedTimeFormat", "24hr")
                            put("selectedCarbType", "grams of carbs")
                        }
                    )
                    put("timestamp", localTimestamp(now))
                }
            )
            put(
                "header",
                JSONObject().put(
                    "device",
                    JSONObject().apply {
                        put("hardwareDescriptor", Build.MODEL)
                        put("hardwareName", Build.MANUFACTURER)
                        put("modelName", "com.freestylelibre3.app.${locale.country.lowercase(Locale.US)}")
                        put("osType", "Android")
                        put("osVersion", Build.VERSION.SDK_INT.toString())
                        put("uniqueIdentifier", deviceId)
                    }
                )
            )
            put(
                "measurementLog",
                JSONObject().apply {
                    put("capabilities", LIBRE3_CAPABILITIES)
                    // RONDE 282 (bugfix na live-melding: sensor + periode zichtbaar bij LibreView,
                    // maar 0,0/0%/lege grafiek, ondanks status=0 op elke POST — zie
                    // Libre3LibreViewUploader.kt's klasse-kdoc) — stond hiervoor VOLLEDIG in
                    // currentGlucoseEntries, voor elke regel van de batch. JugglucoNG's eigen
                    // newlibre3.cpp's `sendallcurrent()` zoekt expliciet maar ÉÉN waarde op (de
                    // allerlaatste "huidige" meting) voor die array — alles wat al verstreken is
                    // (een inhaalslag, exact ons geval na het inschakelen van deze functie) hoort
                    // in `scheduledContinuousGlucoseEntries`, in het eenvoudigere
                    // `historyformat()`-schema (geen trendArrow/isViewed/isActionable, wel
                    // `canMerge`). LibreView accepteerde oude timestamps in currentGlucoseEntries
                    // blijkbaar stilzwijgend (status=0) maar negeerde ze verder — vandaar de lege
                    // rapportage ondanks "geslaagde" uploads in het diagnoselog.
                    val mostRecent = batch.last()
                    val history = batch.subList(0, batch.size - 1)
                    put("currentGlucoseEntries", JSONArray().put(currentEntryJson(serial, mostRecent)))
                    put("foodEntries", JSONArray())
                    val genericEntries = JSONArray()
                    if (sendSensorStart) genericEntries.put(sensorStartEntryJson(serial, sensorStartMs, now))
                    put("genericEntries", genericEntries)
                    put("insulinEntries", JSONArray())
                    put(
                        "scheduledContinuousGlucoseEntries",
                        JSONArray().apply { history.forEach { put(historyEntryJson(serial, it)) } }
                    )
                    put("unscheduledContinuousGlucoseEntries", JSONArray())
                }
            )
        }
        return JSONObject().apply {
            put("DeviceData", deviceData)
            put("UserToken", session.userToken)
            put("Domain", "Libreview")
            put("GatewayType", GATEWAY_TYPE)
        }.toString()
    }

    private fun currentEntryJson(serial: String, reading: GlucoseReading): JSONObject {
        val histor = historForSerial(serial)
        val id = lifeCountFrom(reading)
        val date = Date(reading.timestampMs)
        return JSONObject().apply {
            put(
                "extendedProperties",
                JSONObject().apply {
                    put("trendArrow", trendArrow(reading.trendMgdlPerMin))
                    put("isActionable", true)
                    put("isViewed", true)
                    put("factoryTimestamp", gmtTimestamp(date))
                    put("isFirstAfterTimeChange", false)
                }
            )
            put("recordNumber", recordNumber(histor, id))
            put("timestamp", localTimestamp(date))
            put("valueInMgPerDl", reading.glucoseMgdl)
        }
    }

    /** RONDE 282 — `newlibre3.cpp`'s `historyformat()`: het schema voor een AL VERSTREKEN meting
     *  (`scheduledContinuousGlucoseEntries`), niet de allerlaatste live waarde. Bewust zonder
     *  trendArrow/isViewed/isActionable (die velden horen alleen bij [currentEntryJson]) en MET
     *  `canMerge` (laat LibreView deze met een eerder ontvangen naburige meting samenvoegen/
     *  ontdubbelen i.p.v. als twee losse punten te tonen). */
    private fun historyEntryJson(serial: String, reading: GlucoseReading): JSONObject {
        val histor = historForSerial(serial)
        val id = lifeCountFrom(reading)
        val date = Date(reading.timestampMs)
        return JSONObject().apply {
            put(
                "extendedProperties",
                JSONObject().apply {
                    put("canMerge", true)
                    put("isFirstAfterTimeChange", false)
                    put("factoryTimestamp", gmtTimestamp(date))
                }
            )
            put("recordNumber", recordNumber(histor, id))
            put("timestamp", localTimestamp(date))
            put("valueInMgPerDl", reading.glucoseMgdl)
        }
    }

    private fun sensorStartEntryJson(serial: String, sensorStartMs: Long, now: Date): JSONObject {
        val histor = historForSerial(serial)
        val startDate = Date(sensorStartMs)
        return JSONObject().apply {
            put("type", "com.abbottdiabetescare.informatics.sensorstart")
            put(
                "extendedProperties",
                JSONObject().apply {
                    put("factoryTimestamp", gmtTimestamp(startDate))
                    put("puckGen", 0)
                    put("wearDuration", 21600) // minuten; ruim genoeg voor elke Libre3-variant (14/15 dagen)
                    put("warmupTime", 60)
                    put("productType", 4)
                }
            )
            put("recordNumber", recordNumber(histor, 0))
            put("timestamp", localTimestamp(now))
        }
    }

    /** Minuten sinds deze fysieke sensor startte — dient als [recordNumber]'s "id", net als
     *  Abbotts eigen lifeCount. Gebruikt het al bestaande `sensorStartedAtMs`-veld (zie
     *  BleConnectionService.kt's `effectiveSensorSessionStartedAtMs()`) i.p.v. een nieuw,
     *  apart bij te houden teller. */
    private fun lifeCountFrom(reading: GlucoseReading): Int {
        val startedAt = reading.sensorStartedAtMs
        if (startedAt <= 0L) return 0
        val minutes = (reading.timestampMs - startedAt) / 60_000L
        return minutes.coerceIn(0L, 0x7FFFFL).toInt()
    }

    // ---------------------------------------------------------------- record-number hash (newlibre3.cpp)

    /** Zie klasse-kdoc: hash over het sensor-serienummer, 19 bits naar links geschoven zodat de
     *  onderste 19 bits vrij blijven voor [lifeCountFrom]'s "id" in [recordNumber]. */
    private fun historForSerial(serial: String): Long {
        var value = 0L
        for (ch in serial) {
            value = (value shl 5) or unalf(ch).toLong()
        }
        return value shl 19
    }

    private fun recordNumber(histor: Long, id: Int): Long = histor or (id.toLong() and 0x7FFFFL)

    /** `serial.hpp`'s `unalf()` — Crockford-achtig alfabet waarin B/I/O/S herschreven worden naar
     *  8/1/0/5 om verwarring met cijfers te voorkomen. */
    private fun unalf(chRaw: Char): Int {
        var ch = chRaw.uppercaseChar()
        when (ch) {
            'B' -> ch = '8'
            'I' -> ch = '1'
            'O' -> ch = '0'
            'S' -> ch = '5'
        }
        return when {
            ch <= '9' -> ch - '0'
            ch == 'A' -> 10
            ch <= 'H' -> ch - 'A' + 9
            ch <= 'N' -> ch - 'A' + 8
            ch <= 'R' -> ch - 'A' + 7
            else -> ch - 'A' + 6
        }
    }

    // ---------------------------------------------------------------- trend + tijdstempels

    /** Abbotts vaste namen (`libreview.hpp`'s `trendName[]`). FCLGlucoLink kent geen losse
     *  trendbyte van de sensor zelf hier (zie Libre3Session.Reading) — afgeleid uit de
     *  mg/dL-per-minuut-snelheid met dezelfde grove drempels die de rest van de app al voor een
     *  trendpijl gebruikt. */
    private fun trendArrow(rateMgdlPerMin: Float): String = when {
        rateMgdlPerMin >= 3f -> "RisingQuickly"
        rateMgdlPerMin >= 1f -> "Rising"
        rateMgdlPerMin <= -3f -> "FallingQuickly"
        rateMgdlPerMin <= -1f -> "Falling"
        else -> "Stable"
    }

    private fun gmtTimestamp(date: Date): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(date)
    }

    private fun localTimestamp(date: Date): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US)
        return fmt.format(date)
    }
}

/** Sessiegegevens van een gelukte LibreView-login — zie AppSettings.kt's
 *  `setLibre3LibreViewSession()`/`getLibre3LibreViewSessionOnce()`. */
data class Libre3LibreViewSession(val apiKey: String, val baseUrl: String, val userToken: String)
