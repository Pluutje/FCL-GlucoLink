package com.fclglucolink.app.sensor.libre3

import android.content.Context
import android.util.Base64
import com.fclglucolink.app.sensor.SensorSlot
import org.json.JSONObject
import java.io.File

/**
 * RONDE 263 — what FCLGlucoLink keeps about the Libre 3 sensor it talks to.
 *
 * It starts from the file that JugglucoNG exports (`libre3_import.json`, put in the folder
 * `Android/data/com.fclglucolink.app/files/`). After that the app keeps its own copy in its private
 * folder and updates it (new `kAuth` after a handshake, last life counts). The file holds secrets
 * (kAuth, PIN): it is private to this app and is not part of any export or log.
 */
data class Libre3State(
    val serial: String,
    val address: String,
    val sensorStartMs: Long,
    val pin: ByteArray,
    /** Null = no stored key: the sensor needs a full (certificate) handshake. */
    val kAuth: ByteArray?,
    val lastLifeCount: Int,
    val lastHistoricLifeCount: Int,
    val updatedAtMs: Long,
    // RONDE 263 — last moment the notifications were fully on (Libre3Session), so the status
    // screen can show the same "last connected" info as the other sensors. Not in the JugglucoNG
    // export (that app never connects), only set and saved by GlucoLink itself.
    val lastConnectedAtMs: Long? = null,
    // RONDE 263 — the real wear duration (14 vs 15 days, Libre 3 vs Libre 3 Plus) that JugglucoNG
    // learned at NFC activation. GlucoLink cannot determine this itself (see Libre3StatusScreen.kt's
    // kdoc), so it is carried along in the export/import file. Null for a sensor exported before
    // this field existed; the status screen then falls back to an estimate.
    val officialEndMs: Long? = null,
    // RONDE 274 (op verzoek: "tijdens het opwarmen moet hij dat ook tonen zodat de gebruiker weet
    // waar hij aan toe is") — de sensor meldt zijn eigen opwarmduur al bij het info-/activerings-
    // commando (Libre3NfcReader.PatchInfo.warmupMinutes), maar dat moment is voorbij tegen de tijd
    // dat het statusscherm weer geopend wordt — dus hier bewaard, net als officialEndMs. Alleen
    // gezet bij een ECHTE native activering (fase 1b); een sensor overgenomen uit JugglucoNG's
    // export kent dit veld niet (null), dan wordt simpelweg geen opwarm-aftelling getoond.
    val warmupMinutes: Int? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("version", 1)
        put("serial", serial)
        put("address", address)
        put("sensorStartMs", sensorStartMs)
        put("pinHex", pin.joinToString("") { "%02x".format(it) })
        if (kAuth != null) put("kAuthBase64", Base64.encodeToString(kAuth, Base64.NO_WRAP))
        put("lastLifeCount", lastLifeCount)
        put("lastHistoricLifeCount", lastHistoricLifeCount)
        put("exportedAtMs", updatedAtMs)
        if (lastConnectedAtMs != null) put("lastConnectedAtMs", lastConnectedAtMs)
        if (officialEndMs != null) put("officialEndMs", officialEndMs)
        if (warmupMinutes != null) put("warmupMinutes", warmupMinutes)
    }

    companion object {
        fun fromJson(json: JSONObject): Libre3State? = runCatching {
            val pinHex = json.getString("pinHex")
            Libre3State(
                serial = json.getString("serial"),
                address = json.getString("address"),
                sensorStartMs = json.getLong("sensorStartMs"),
                pin = ByteArray(pinHex.length / 2) { pinHex.substring(it * 2, it * 2 + 2).toInt(16).toByte() },
                kAuth = json.optString("kAuthBase64", "").takeIf { it.isNotEmpty() }
                    ?.let { Base64.decode(it, Base64.NO_WRAP) },
                lastLifeCount = json.optInt("lastLifeCount", 0),
                lastHistoricLifeCount = json.optInt("lastHistoricLifeCount", 0),
                updatedAtMs = json.optLong("exportedAtMs", 0L),
                lastConnectedAtMs = json.optLong("lastConnectedAtMs", 0L).takeIf { it > 0L },
                officialEndMs = json.optLong("officialEndMs", 0L).takeIf { it > 0L },
                warmupMinutes = json.optInt("warmupMinutes", 0).takeIf { it > 0 }
            )
        }.getOrNull()
    }
}

/**
 * RONDE 275 (bugfix, op verzoek na een risico-analyse: "ik denk dat dit wel een risico gaat
 * opleveren als ik de versie met de fsl online ga plaatsen") — tot deze ronde was dit bestand
 * één enkel, globaal `libre3_state.json`, niet per slot. Onschuldig zolang Libre3 alleen passief
 * meeluisterde met JugglucoNG, maar sinds de native NFC-activering (fase 1b) zou iemand met TWEE
 * losse Libre3-sensoren (één in Slot A, één in Slot B — deze app ondersteunt dat expliciet)
 * de tweede activering het bestand van de eerste laten overschrijven: beide
 * `JugglucoDriver`-instanties lazen (en schreven) hetzelfde bestand, dus de oudste van de twee
 * verloor stilletjes zijn adres/sleutel en bleef voor altijd op "connecting" hangen — exact het
 * patroon dat voor Rick's CareSens Air-melding verondersteld werd (daar bleek het niet de oorzaak,
 * omdat hij nog geen native Libre3 had), maar wel een reëel risico zodra twee Libre3-sensoren
 * tegelijk in gebruik zijn. Nu is elk sensorbestand aan een slot gebonden (`libre3_state_a.json`/
 * `libre3_state_b.json`).
 *
 * Het import-bestand van JugglucoNG (`libre3_import.json`) blijft wél systeembreed — JugglucoNG
 * kent FCLGlucoLink's sloten niet, dus het kan niet weten voor welke slot zijn export bedoeld is.
 * Om te voorkomen dat dat bestand de sensor van de ANDERE slot zou stelen (zie [load]'s kdoc),
 * wordt het alleen overgenomen als de andere slot niet al een andere sensor met dat serienummer
 * heeft vastgelegd.
 */
object Libre3StateStore {
    private const val IMPORT_FILE = "libre3_import.json"
    private const val LEGACY_STATE_FILE = "libre3_state.json"
    private const val STATE_FILE_PREFIX = "libre3_state_"
    private const val STATE_FILE_SUFFIX = ".json"

    /**
     * RONDE 275 — a phone upgrading from before this ronde has its one sensor in the old,
     * un-suffixed `libre3_state.json`. Moves it to Slot A's file the first time this runs after
     * the upgrade: Slot A is this app's default/primary slot everywhere else (see
     * `SensorSlot.A` as default parameter in `Libre3StatusScreen`/`PairingScreen`/etc.), so an
     * existing single-sensor user's data lands where they'd expect it, not lost.
     */
    private fun migrateLegacyFileIfNeeded(context: Context) {
        val legacy = File(context.filesDir, LEGACY_STATE_FILE)
        if (!legacy.exists()) return
        val slotAFile = stateFile(context, SensorSlot.A)
        val slotBFile = stateFile(context, SensorSlot.B)
        if (slotAFile.exists() || slotBFile.exists()) {
            // Already migrated (or a slot file otherwise exists) — don't overwrite, just drop the
            // stale legacy file so this check doesn't keep running every call.
            runCatching { legacy.delete() }
            return
        }
        runCatching { legacy.renameTo(slotAFile) }
    }

    /** True if a Libre 3 is set up for direct use (import file or saved state is present) for this slot. */
    fun hasSensor(context: Context, slot: SensorSlot): Boolean {
        migrateLegacyFileIfNeeded(context)
        return (importFile(context)?.exists() == true && importBelongsToSlot(context, slot)) ||
            stateFile(context, slot).exists()
    }

    /**
     * RONDE 273 (bugfix, live-melding: "als ik een sensor wil wissen dan blijft hij proberen te
     * connecten, wissen lukt niet") — root cause: er was nergens een manier om het opgeslagen
     * sensorbestand daadwerkelijk te verwijderen. `Disconnect` stopte alleen de BLE-verbinding en
     * de AppSettings-kant (deviceAddress), maar [Libre3State] bleef op schijf staan, dus
     * `hasSensor()` bleef `true` zeggen en `JugglucoDriver.connect()` bleef voor altijd de OUDE,
     * dode sensor proberen — en elke nieuw geactiveerde sensor leek daardoor voor altijd "een
     * andere sensor terwijl de oude nog loopt" (zie Libre3StatusScreen.kt's bevestigingsvraag).
     *
     * RONDE 275 — het import-bestand is systeembreed (zie klasse-kdoc), dus wordt alleen mee
     * gewist als het daadwerkelijk bij DEZE slot hoort (anders zou het wissen van Slot A's sensor
     * ook Slot B's nog net geïmporteerde sensor kunnen wegvegen).
     */
    fun clear(context: Context, slot: SensorSlot) {
        runCatching { stateFile(context, slot).delete() }
        if (importBelongsToSlot(context, slot)) {
            runCatching { importFile(context)?.delete() }
        }
    }

    /**
     * Loads the state for this slot. A newer import file replaces the saved state for this slot
     * (for example after a new export from JugglucoNG for another sensor) — but only if that
     * import isn't already claimed by the OTHER slot's own saved state (RONDE 275: see class kdoc).
     */
    fun load(context: Context, slot: SensorSlot): Libre3State? {
        migrateLegacyFileIfNeeded(context)
        val saved = readFile(stateFile(context, slot))
        val imported = importFile(context)
            ?.let { readFile(it) }
            ?.takeIf { importBelongsToSlot(context, slot) }
        val chosen = when {
            imported == null -> saved
            saved == null -> imported
            imported.serial != saved.serial || imported.updatedAtMs > saved.updatedAtMs -> imported
            // The saved key was thrown away: take the key of the import file again.
            saved.kAuth == null && imported.kAuth != null -> imported.copy(updatedAtMs = System.currentTimeMillis())
            else -> saved
        }
        if (chosen != null && chosen !== saved) save(context, slot, chosen)
        return chosen
    }

    fun save(context: Context, slot: SensorSlot, state: Libre3State) {
        runCatching {
            val file = stateFile(context, slot)
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(state.toJson().toString(2))
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText())
                tmp.delete()
            }
        }
    }

    /**
     * RONDE 275 — true if the shared JugglucoNG import file is not already spoken for by the
     * OTHER slot's own saved state (different serial there means that slot's sensor is a
     * different, still-valid physical sensor — the import must not be allowed to overwrite it).
     * No other slot's state at all (or same serial, or no import file) all count as "belongs here".
     */
    private fun importBelongsToSlot(context: Context, slot: SensorSlot): Boolean {
        val imported = importFile(context)?.let { readFile(it) } ?: return true
        val otherSlot = if (slot == SensorSlot.A) SensorSlot.B else SensorSlot.A
        val otherSaved = readFile(stateFile(context, otherSlot)) ?: return true
        return otherSaved.serial == imported.serial
    }

    private fun importFile(context: Context): File? =
        context.getExternalFilesDir(null)?.let { File(it, IMPORT_FILE) }

    private fun stateFile(context: Context, slot: SensorSlot): File =
        File(context.filesDir, "$STATE_FILE_PREFIX${slot.suffix}$STATE_FILE_SUFFIX")

    private fun readFile(file: File): Libre3State? =
        if (!file.exists()) null else runCatching { Libre3State.fromJson(JSONObject(file.readText())) }.getOrNull()
}
