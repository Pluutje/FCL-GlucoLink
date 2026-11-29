package com.fclglucolink.app.sensor.libre3

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * RONDE 263 — the plain (already decrypted) packets of a Libre 3 sensor and the GATT ids.
 * The layouts follow `bluetooth.cpp` of JugglucoNG. All numbers are little endian.
 */
object Libre3Packets {

    // GATT services and characteristics (from JugglucoNG `SuperGattCallback`).
    val DATA_SERVICE: UUID = UUID.fromString("089810cc-ef89-11e9-81b4-2a2ae2dbcce4")
    val SECURITY_SERVICE: UUID = UUID.fromString("0898203a-ef89-11e9-81b4-2a2ae2dbcce4")
    val CHAR_PATCH_CONTROL: UUID = UUID.fromString("08981338-ef89-11e9-81b4-2a2ae2dbcce4")
    val CHAR_PATCH_STATUS: UUID = UUID.fromString("08981482-ef89-11e9-81b4-2a2ae2dbcce4")
    val CHAR_EVENT_LOG: UUID = UUID.fromString("08981bee-ef89-11e9-81b4-2a2ae2dbcce4")
    val CHAR_GLUCOSE_DATA: UUID = UUID.fromString("0898177a-ef89-11e9-81b4-2a2ae2dbcce4")
    val CHAR_HISTORIC_DATA: UUID = UUID.fromString("0898195a-ef89-11e9-81b4-2a2ae2dbcce4")
    val CHAR_CLINICAL_DATA: UUID = UUID.fromString("08981ab8-ef89-11e9-81b4-2a2ae2dbcce4")
    val CHAR_FACTORY_DATA: UUID = UUID.fromString("08981d24-ef89-11e9-81b4-2a2ae2dbcce4")
    val SEC_CHAR_COMMAND_RESPONSE: UUID = UUID.fromString("08982198-ef89-11e9-81b4-2a2ae2dbcce4")
    val SEC_CHAR_CHALLENGE_DATA: UUID = UUID.fromString("089822ce-ef89-11e9-81b4-2a2ae2dbcce4")
    val SEC_CHAR_CERT_DATA: UUID = UUID.fromString("089823fa-ef89-11e9-81b4-2a2ae2dbcce4")

    /** Size of the encrypted one-minute packet (it arrives in several notifications, see JugglucoNG `glucose_data`). */
    const val ONE_MINUTE_ENCRYPTED_SIZE = 35
    const val ONE_MINUTE_PLAIN_SIZE = 29
    const val FAST_DATA_PLAIN_SIZE = 14
    const val PATCH_STATUS_PLAIN_SIZE = 12

    /** Valid sensor glucose range in mg/dL (JugglucoNG `validglucosevalue`). */
    private const val MIN_VALID_MGDL = 39
    private const val MAX_VALID_MGDL = 501
    private const val ROC_UNKNOWN = -32768

    /**
     * The one-minute packet (kind ONE_MINUTE), 29 bytes.
     * @property lifeCount minutes since the sensor started.
     * @property historicLifeCount life count of [historicMgdl] (15 minutes behind, on a 5-minute raster).
     * @property rateOfChange mg/dL per minute, or null when the sensor gives none (then use [trend]).
     * @property trend 0..5 raw trend code (3 = flat); the rate is (trend-3)*1.3 mg/dL per minute.
     */
    data class OneMinute(
        val lifeCount: Int,
        val glucoseMgdl: Int,
        val rateOfChange: Double?,
        val esaDuration: Int,
        val projectedMgdl: Int,
        val historicLifeCount: Int,
        val historicMgdl: Int,
        val trend: Int,
        val uncappedCurrentMgdl: Int,
        val uncappedHistoricMgdl: Int,
        val temperatureRaw: Int
    ) {
        val isValid: Boolean get() = glucoseMgdl in MIN_VALID_MGDL..MAX_VALID_MGDL
        val isHistoricValid: Boolean get() = historicMgdl in MIN_VALID_MGDL..MAX_VALID_MGDL

        /** Rate in mg/dL per minute: the sensor value, else derived from the trend, else null. */
        val rateMgdlPerMin: Double?
            get() = rateOfChange ?: if (trend != 0) (trend - 3.0) * 1.3 else null
    }

    fun parseOneMinute(plain: ByteArray): OneMinute? {
        if (plain.size != ONE_MINUTE_PLAIN_SIZE) return null
        val b = ByteBuffer.wrap(plain).order(ByteOrder.LITTLE_ENDIAN)
        val lifeCount = b.u16()
        val reading = b.u16()
        val roc = b.short.toInt()
        val esa = b.u16()
        val projected = b.u16()
        val histLife = b.u16()
        val histReading = b.u16()
        val trend = b.get().toInt() and 0x07 // low 3 bits; the upper 5 bits are unused
        val uncappedCurrent = b.u16()
        val uncappedHistoric = b.u16()
        val temperature = b.u16()
        return OneMinute(
            lifeCount = lifeCount,
            glucoseMgdl = reading,
            rateOfChange = if (roc == ROC_UNKNOWN) null else roc / 100.0,
            esaDuration = esa,
            projectedMgdl = projected,
            historicLifeCount = histLife,
            historicMgdl = histReading,
            trend = trend,
            uncappedCurrentMgdl = uncappedCurrent,
            uncappedHistoricMgdl = uncappedHistoric,
            temperatureRaw = temperature
        )
    }

    /** The "fast data" packet (kind FAST_DATA), 14 bytes. Used while catching up after a gap. */
    data class FastData(val lifeCount: Int, val glucoseMgdl: Int, val historicMgdl: Int) {
        val isValid: Boolean get() = glucoseMgdl in MIN_VALID_MGDL..MAX_VALID_MGDL

        /** JugglucoNG: the historic life count is the nearest multiple of 5 of (lifeCount - 19). */
        val historicLifeCount: Int get() = Math.round((lifeCount - 19.0) / 5.0).toInt() * 5
    }

    fun parseFastData(plain: ByteArray): FastData? {
        if (plain.size != FAST_DATA_PLAIN_SIZE) return null
        val b = ByteBuffer.wrap(plain).order(ByteOrder.LITTLE_ENDIAN)
        val life = b.u16()
        b.position(b.position() + 8) // 8 bytes raw data, not used here
        val reading = b.u16()
        val historic = b.u16()
        return FastData(life, reading, historic)
    }

    /** A block of historic values (kind HISTORIC): first life count, then one mg/dL value per 5 minutes. */
    data class History(val startLifeCount: Int, val valuesMgdl: List<Int>) {
        /** Life count of value [index]. */
        fun lifeCountAt(index: Int): Int = startLifeCount + index * HISTORY_STEP_MIN
    }

    fun parseHistory(plain: ByteArray): History? {
        if (plain.size < 4 || plain.size % 2 != 0) return null
        val b = ByteBuffer.wrap(plain).order(ByteOrder.LITTLE_ENDIAN)
        val start = b.u16()
        val values = ArrayList<Int>((plain.size - 2) / 2)
        while (b.remaining() >= 2) values.add(b.u16())
        return History(start, values)
    }

    const val HISTORY_STEP_MIN = 5

    /** Patch status, 12 bytes. [currentLifeCount] and [index] are what JugglucoNG uses for the event log. */
    data class PatchStatus(
        val lifeCount: Int,
        val errorData: Int,
        val eventData: Int,
        val index: Int,
        val patchState: Int,
        val currentLifeCount: Int,
        val stackDisconnectReason: Int,
        val appDisconnectReason: Int
    )

    fun parsePatchStatus(plain: ByteArray): PatchStatus? {
        if (plain.size != PATCH_STATUS_PLAIN_SIZE) return null
        val b = ByteBuffer.wrap(plain).order(ByteOrder.LITTLE_ENDIAN)
        return PatchStatus(
            lifeCount = b.short.toInt(),
            errorData = b.short.toInt(),
            eventData = b.short.toInt(),
            index = b.get().toInt(),
            patchState = b.get().toInt(),
            currentLifeCount = b.short.toInt(),
            stackDisconnectReason = b.get().toInt(),
            appDisconnectReason = b.get().toInt()
        )
    }

    // ---- Commands to the sensor (plain bytes; encrypt them with Libre3Crypto before sending) ----

    /** Ask for historic values from [fromLifeCount] on (JugglucoNG `ControlHistory`, arg is 1). */
    fun historyRequest(fromLifeCount: Int): ByteArray = request(kind1 = 1, kind2 = 0, arg = 1, from = fromLifeCount)

    /** Ask for the fast (clinical) values from [fromLifeCount] on (JugglucoNG `ClinicalControl`, arg is 1). */
    fun clinicalRequest(fromLifeCount: Int): ByteArray = request(kind1 = 1, kind2 = 1, arg = 1, from = fromLifeCount)

    /** Ask for the event log from event number [lastEventReceived] on. */
    fun eventLogRequest(lastEventReceived: Int): ByteArray {
        val b = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN)
        b.put(4)
        b.putInt(lastEventReceived)
        b.put(0)
        b.put(0)
        return b.array()
    }

    private fun request(kind1: Int, kind2: Int, arg: Int, from: Int): ByteArray {
        val b = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN)
        b.put(kind1.toByte())
        b.put(kind2.toByte())
        b.put(arg.toByte())
        b.putInt(from)
        return b.array()
    }

    /** After a patch status: the first historic life count to ask for (JugglucoNG `receivedpatchstatus`). */
    fun backfillStartHistoric(currentLifeCount: Int): Int = ((currentLifeCount - 16) / 5) * 5

    private fun ByteBuffer.u16(): Int = short.toInt() and 0xFFFF
}
