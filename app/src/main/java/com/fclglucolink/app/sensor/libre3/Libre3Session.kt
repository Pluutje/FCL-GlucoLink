package com.fclglucolink.app.sensor.libre3

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import com.fclglucolink.app.logging.DiagnosticFileLogger
import com.fclglucolink.app.sensor.SensorSlot
import com.fclglucolink.app.update.LibreHulpInstaller
import java.security.SecureRandom
import java.util.UUID

/**
 * RONDE 263 (TEST) — direct Bluetooth session with one Libre 3 / 3 Plus sensor.
 *
 * It follows the order of JugglucoNG's `Libre3GattCallback` (stored-key reconnect and, for a new
 * sensor, the certificate handshake). The Abbott security steps go through [Libre3Security].
 * Everything is single threaded on [handler]: Android callbacks only post work to it.
 *
 * What it does: connect, handshake, switch on the notifications, decrypt the one-minute values and
 * hand them to [onReading]. Backfill (history, fast data) is requested after a gap.
 *
 * Not tested against a real sensor yet. Use only one app at a time with the sensor.
 */
class Libre3Session(
    private val context: Context,
    // RONDE 275 — nodig zodat alle `Libre3StateStore.save()`-aanroepen hieronder (sleutel na
    // handshake, lifeCount-updates, "all notifications on") naar HET BESTAND VAN DEZE SLOT
    // schrijven, en niet meer naar één globaal bestand dat de andere slot's eigen Libre3-sensor
    // zou kunnen overschrijven — zie Libre3State.kt's klasse-kdoc voor de volledige analyse.
    private val slot: SensorSlot,
    private var state: Libre3State,
    private val security: Libre3Security,
    private val onReading: (Reading) -> Unit,
    private val onStatus: (String) -> Unit
) {
    /** One glucose value. [fromBackfill] is true for values that were caught up after a gap. */
    data class Reading(
        val timestampMs: Long,
        val glucoseMgdl: Double,
        val rateMgdlPerMin: Double?,
        val lifeCount: Int,
        val fromBackfill: Boolean
    )

    private val thread = HandlerThread("Libre3Session").also { it.start() }
    private val handler = Handler(thread.looper)
    private val random = SecureRandom()

    private var gatt: BluetoothGatt? = null
    private var stopped = false
    private var connected = false
    private var directConnectUnreachable = false
    private var notificationsStarted = false
    /** Number of connections in a row that ended with status 19 in the last handshake phase. */
    private var keyFailures = 0

    // GATT characteristics
    private var charPatchControl: BluetoothGattCharacteristic? = null
    private var charPatchStatus: BluetoothGattCharacteristic? = null
    private var charEventLog: BluetoothGattCharacteristic? = null
    private var charGlucose: BluetoothGattCharacteristic? = null
    private var charHistoric: BluetoothGattCharacteristic? = null
    private var charClinical: BluetoothGattCharacteristic? = null
    private var charFactory: BluetoothGattCharacteristic? = null
    private var charCommandResponse: BluetoothGattCharacteristic? = null
    private var charChallenge: BluetoothGattCharacteristic? = null
    private var charCertificate: BluetoothGattCharacteristic? = null

    // handshake state
    private var preAuthorized = false
    private var commandPhase = 1
    private var lastPhase5 = false
    private var rdtLength = 0
    private var rdtBytes = 0
    private var rdtSequence = 0
    private var rdtData = ByteArray(0)
    private val r1 = ByteArray(16)
    private val r2 = ByteArray(16)
    private val nonce1 = ByteArray(7)
    private var writeData: ByteArray? = null
    private var writeOffset = 0
    private var crypto: Libre3Crypto? = null

    // data state
    private val oneMinute = ByteArray(Libre3Packets.ONE_MINUTE_ENCRYPTED_SIZE)
    private var oneMinuteSize = 0
    private var lastDataAtMs = 0L
    private var lastLifeCountSeen = state.lastLifeCount
    private var backfillBusy = false
    private var lastEventReceived = 0
    private val sendQueue = ArrayDeque<ByteArray>()
    private var writingCommand = false

    fun start() {
        handler.post { connectNow() }
    }

    fun stop() {
        stopped = true
        handler.post {
            runCatching { gatt?.disconnect() }
            runCatching { gatt?.close() }
            gatt = null
            thread.quitSafely()
        }
    }

    // ------------------------------------------------------------------ connect

    @SuppressLint("MissingPermission")
    private fun connectNow() {
        if (stopped) return
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null || !adapter.isEnabled) {
            log("Bluetooth is off, try again in 30 s")
            handler.postDelayed({ connectNow() }, 30_000L)
            return
        }
        // Start of every connection: the security library must hold the key of THIS sensor.
        preAuthorized = false
        commandPhase = 1
        lastPhase5 = false
        crypto = null
        val kAuth = state.kAuth
        if (kAuth != null) {
            if (security.initSecurity(kAuth)) {
                preAuthorized = true
                commandPhase = 5
            } else {
                log("security library did not accept the stored key (is JugglucoNG installed and updated?)")
                status("Libre 3: security library not available")
                attemptLibreHulpWake()
                handler.postDelayed({ connectNow() }, 60_000L)
                return
            }
        }
        val device = adapter.getRemoteDevice(state.address)
        log("connect ${state.address} preAuthorized=$preAuthorized autoConnect=$directConnectUnreachable")
        status("Libre 3: connecting")
        gatt = device.connectGatt(context, directConnectUnreachable, callback, android.bluetooth.BluetoothDevice.TRANSPORT_LE)
    }

    private fun scheduleReconnect(delayMs: Long) {
        if (stopped) return
        handler.postDelayed({ connectNow() }, delayMs)
    }

    // ------------------------------------------------------------------ callbacks (post to handler)

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            handler.post { handleConnectionState(g, status, newState) }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            handler.post { handleServices(g, status) }
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            handler.post {
                log("rssi $rssi dBm")
                // The first answer after the services were found starts the notifications.
                if (!notificationsStarted) {
                    notificationsStarted = true
                    enableNotificationsStart(g)
                }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            val uuid = descriptor.characteristic.uuid
            handler.post { handleDescriptorWritten(g, uuid, status) }
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            val uuid = characteristic.uuid
            handler.post { handleCharacteristicWritten(g, uuid, status) }
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            val uuid = characteristic.uuid
            val value = characteristic.value?.copyOf() ?: return
            handler.post { handleNotification(g, uuid, value) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleConnectionState(g: BluetoothGatt, status: Int, newState: Int) {
        if (g !== gatt) return
        if (newState == BluetoothProfile.STATE_CONNECTED) {
            connected = true
            log("connected, discover services")
            runCatching { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
            if (!g.discoverServices()) log("discoverServices failed")
        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
            val reached = connected
            connected = false
            log("disconnected status=$status reachedSensor=$reached")
            if (!reached && !directConnectUnreachable && (status == 133 || status == 147 || status == 8)) {
                directConnectUnreachable = true
                log("direct connect failed, next time with autoConnect")
            }
            // JugglucoNG: status 19 in the last phase and no data for a minute = the key is not valid any more.
            // Unlike JugglucoNG we wait for 3 failures in a row before we throw the key away, so a
            // sensor that is still held by another app does not cost us the key.
            if (lastPhase5 && status == 19 && System.currentTimeMillis() - lastDataAtMs >= 59_000L) {
                keyFailures++
                log("handshake ended with status 19 ($keyFailures in a row)")
                if (keyFailures >= 3) {
                    log("key not accepted, the next connection starts a full handshake")
                    state = state.copy(kAuth = null)
                    Libre3StateStore.save(context, slot, state)
                    keyFailures = 0
                }
            }
            runCatching { g.close() }
            gatt = null
            crypto = null
            sendQueue.clear()
            writingCommand = false
            oneMinuteSize = 0
            backfillBusy = false
            status("Libre 3: disconnected")
            scheduleReconnect(if (reached) 2_000L else 5_000L)
        }
    }

    private fun handleServices(g: BluetoothGatt, status: Int) {
        if (g !== gatt) return
        if (status != BluetoothGatt.GATT_SUCCESS) {
            log("service discovery failed $status")
            runCatching { g.disconnect() }
            return
        }
        val data = g.getService(Libre3Packets.DATA_SERVICE)
        val sec = g.getService(Libre3Packets.SECURITY_SERVICE)
        if (data == null || sec == null) {
            log("Libre 3 services not found")
            runCatching { g.disconnect() }
            return
        }
        charPatchControl = data.getCharacteristic(Libre3Packets.CHAR_PATCH_CONTROL)
        charPatchStatus = data.getCharacteristic(Libre3Packets.CHAR_PATCH_STATUS)
        charEventLog = data.getCharacteristic(Libre3Packets.CHAR_EVENT_LOG)
        charGlucose = data.getCharacteristic(Libre3Packets.CHAR_GLUCOSE_DATA)
        charHistoric = data.getCharacteristic(Libre3Packets.CHAR_HISTORIC_DATA)
        charClinical = data.getCharacteristic(Libre3Packets.CHAR_CLINICAL_DATA)
        charFactory = data.getCharacteristic(Libre3Packets.CHAR_FACTORY_DATA)
        charCommandResponse = sec.getCharacteristic(Libre3Packets.SEC_CHAR_COMMAND_RESPONSE)
        charChallenge = sec.getCharacteristic(Libre3Packets.SEC_CHAR_CHALLENGE_DATA)
        charCertificate = sec.getCharacteristic(Libre3Packets.SEC_CHAR_CERT_DATA)
        log("services found")
        // JugglucoNG reads the signal strength first and starts the notifications in that callback.
        notificationsStarted = false
        if (!g.readRemoteRssi()) {
            notificationsStarted = true
            enableNotificationsStart(g)
        }
    }

    // ------------------------------------------------------------------ notification chain

    private fun enableNotificationsStart(g: BluetoothGatt) {
        if (g !== gatt) return
        // Order of JugglucoNG: command response -> certificate -> challenge, then (after the
        // handshake) patch control -> event log -> historic -> clinical -> factory -> glucose -> patch status.
        enableNotification(g, charCommandResponse)
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun enableNotification(g: BluetoothGatt, c: BluetoothGattCharacteristic?): Boolean {
        if (c == null) return false
        g.setCharacteristicNotification(c, true)
        val d = c.getDescriptor(CCCD) ?: return false
        d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        return g.writeDescriptor(d)
    }

    private fun handleDescriptorWritten(g: BluetoothGatt, uuid: UUID, status: Int) {
        if (g !== gatt) return
        if (status != BluetoothGatt.GATT_SUCCESS) {
            log("descriptor write failed $uuid status=$status")
            runCatching { g.disconnect() }
            return
        }
        when (uuid) {
            Libre3Packets.SEC_CHAR_COMMAND_RESPONSE -> enableNotification(g, charCertificate)
            Libre3Packets.SEC_CHAR_CERT_DATA -> enableNotification(g, charChallenge)
            Libre3Packets.SEC_CHAR_CHALLENGE_DATA -> securityNotificationsEnabled()
            Libre3Packets.CHAR_PATCH_CONTROL -> enableNotification(g, charEventLog)
            Libre3Packets.CHAR_EVENT_LOG -> enableNotification(g, charHistoric)
            Libre3Packets.CHAR_HISTORIC_DATA -> enableNotification(g, charClinical)
            Libre3Packets.CHAR_CLINICAL_DATA -> enableNotification(g, charFactory)
            Libre3Packets.CHAR_FACTORY_DATA -> enableNotification(g, charGlucose)
            Libre3Packets.CHAR_GLUCOSE_DATA -> enableNotification(g, charPatchStatus)
            Libre3Packets.CHAR_PATCH_STATUS -> {
                log("all notifications on")
                state = state.copy(lastConnectedAtMs = System.currentTimeMillis())
                Libre3StateStore.save(context, slot, state)
                status("Libre 3: connected")
            }
        }
    }

    // ------------------------------------------------------------------ security handshake

    private fun securityNotificationsEnabled() {
        if (preAuthorized) {
            log("handshake: stored key")
            sendSecurityCommand(17)
        } else {
            log("handshake: new key (certificates)")
            if (!security.initSecurity(null)) {
                log("security library failed to start")
                gatt?.let { runCatching { it.disconnect() } }
                return
            }
            commandPhase = 1
            sendSecurityCommand(1)
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun sendSecurityCommand(command: Int): Boolean {
        val g = gatt ?: return false
        val c = charCommandResponse ?: return false
        c.value = byteArrayOf(command.toByte())
        val ok = g.writeCharacteristic(c)
        if (!ok) {
            log("write security command $command failed")
            runCatching { g.disconnect() }
        }
        return ok
    }

    /** Writes [data] to a security characteristic in packets of 18 bytes with a 2 byte offset in front. */
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun writeChunk(c: BluetoothGattCharacteristic): Int {
        val g = gatt ?: return 0
        val data = writeData ?: run {
            log("no data to write")
            runCatching { g.disconnect() }
            return 0
        }
        val left = data.size - writeOffset
        if (left <= 0) return 2
        val n = minOf(left, 18)
        val packet = ByteArray(20)
        packet[0] = (writeOffset and 0xFF).toByte()
        packet[1] = ((writeOffset shr 8) and 0xFF).toByte()
        System.arraycopy(data, writeOffset, packet, 2, n)
        c.value = packet
        writeOffset += n
        return if (g.writeCharacteristic(c)) 1 else {
            log("write chunk failed")
            runCatching { g.disconnect() }
            0
        }
    }

    private fun startWrite(c: BluetoothGattCharacteristic?, data: ByteArray): Boolean {
        if (c == null) return false
        writeData = data
        writeOffset = 0
        return writeChunk(c) != 0
    }

    private fun handleCharacteristicWritten(g: BluetoothGatt, uuid: UUID, status: Int) {
        if (g !== gatt) return
        when (uuid) {
            Libre3Packets.SEC_CHAR_CERT_DATA -> {
                if (writeChunk(charCertificate ?: return) == 2) {
                    sendSecurityCommand(if (commandPhase == 5) 14 else 3)
                }
            }
            Libre3Packets.SEC_CHAR_CHALLENGE_DATA -> {
                if (writeChunk(charChallenge ?: return) == 2) sendSecurityCommand(8)
            }
            Libre3Packets.SEC_CHAR_COMMAND_RESPONSE -> commandWritten()
            Libre3Packets.CHAR_PATCH_CONTROL -> {
                writingCommand = false
                sendNextCommand()
            }
        }
    }

    /** A security command was written; what comes next depends on the phase (same as JugglucoNG). */
    private fun commandWritten() {
        when (commandPhase) {
            1 -> if (sendSecurityCommand(2)) commandPhase = 2
            2 -> {
                val cert = security.appCertificate()
                if (cert != null && startWrite(charCertificate, cert)) commandPhase = 3
                else log("could not send the app certificate")
            }
            3 -> {}
            4 -> {
                val keys = security.processBar(5, null, null)
                if (keys != null && startWrite(charCertificate, byteArrayOf(0x04) + keys)) commandPhase = 5
                else log("could not send the ephemeral keys")
            }
            5 -> lastPhase5 = true
        }
    }

    private fun handleSecurityNotification(uuid: UUID, value: ByteArray) {
        when (uuid) {
            Libre3Packets.SEC_CHAR_COMMAND_RESPONSE -> prepareData(value)
            Libre3Packets.SEC_CHAR_CERT_DATA -> if (collectSecurityData(value) <= 0) certificateReceived()
            Libre3Packets.SEC_CHAR_CHALLENGE_DATA -> if (collectSecurityData(value) <= 0) challengeReceived()
        }
    }

    private fun prepareData(value: ByteArray) {
        if (value.isEmpty()) return
        val kind = value[0].toInt() and 0xFF
        if (value.size == 1) {
            if (kind == 4) {
                log("certificate accepted")
                sendSecurityCommand(9)
            } else {
                log("security answer $kind not expected")
                gatt?.let { runCatching { it.disconnect() } }
            }
            return
        }
        val length = value[1].toInt() and 0xFF
        rdtLength = length
        rdtData = ByteArray(length)
        rdtSequence = -1
        rdtBytes = 0
        if (kind != 8 && kind != 10 && kind != 15) {
            log("security data kind $kind not expected")
            gatt?.let { runCatching { it.disconnect() } }
        }
    }

    /** Returns how many bytes are still to come. */
    private fun collectSecurityData(value: ByteArray): Int {
        if (value.isEmpty()) return rdtLength - rdtBytes
        val sequence = value[0].toInt() and 0xFF
        if (sequence != rdtSequence + 1) {
            log("security packet out of order $sequence != ${rdtSequence + 1}")
            gatt?.let { runCatching { it.disconnect() } }
            return rdtLength - rdtBytes
        }
        val n = minOf(value.size - 1, rdtData.size - rdtBytes)
        System.arraycopy(value, 1, rdtData, rdtBytes, n)
        rdtBytes += n
        rdtSequence = sequence
        return rdtLength - rdtBytes
    }

    private fun certificateReceived() {
        when (rdtLength) {
            140 -> {
                security.setPatchCertificate(rdtData)
                if (sendSecurityCommand(0x0D)) commandPhase = 4
            }
            65 -> {
                if (security.processInt(6, rdtData, null).let { it != null && it != 0 }) {
                    sendSecurityCommand(17)
                } else {
                    log("generating the key failed")
                    gatt?.let { runCatching { it.disconnect() } }
                }
            }
            else -> {
                log("certificate data of unexpected length $rdtLength")
                gatt?.let { runCatching { it.disconnect() } }
            }
        }
    }

    private fun challengeReceived() {
        when (rdtLength) {
            23 -> answerChallenge()
            67 -> finishHandshake()
            else -> {
                log("challenge data of unexpected length $rdtLength")
                gatt?.let { runCatching { it.disconnect() } }
            }
        }
    }

    private fun answerChallenge() {
        System.arraycopy(rdtData, 0, r1, 0, 16)
        System.arraycopy(rdtData, 16, nonce1, 0, 7)
        random.nextBytes(r2)
        val out = ByteArray(36)
        System.arraycopy(r1, 0, out, 0, 16)
        System.arraycopy(r2, 0, out, 16, 16)
        System.arraycopy(state.pin, 0, out, 32, 4)
        val encrypted = security.processBar(7, nonce1, out)
        if (encrypted == null || !startWrite(charChallenge, encrypted)) {
            log("answer to the challenge failed")
            gatt?.let { runCatching { it.disconnect() } }
        }
    }

    private fun finishHandshake() {
        val first = rdtData.copyOfRange(0, 60)
        val nonce = rdtData.copyOfRange(60, 67)
        val decrypted = security.processBar(8, nonce, first)
        val authKey = security.processBar(9, null, null)
        if (decrypted == null || decrypted.size < 56 || authKey == null) {
            log("handshake: the library gave no answer")
            gatt?.let { runCatching { it.disconnect() } }
            return
        }
        if (!decrypted.copyOfRange(0, 16).contentEquals(r2) || !decrypted.copyOfRange(16, 32).contentEquals(r1)) {
            log("handshake: sensor answer does not match (PIN or key wrong)")
            gatt?.let { runCatching { it.disconnect() } }
            return
        }
        crypto = Libre3Crypto(decrypted.copyOfRange(32, 48), decrypted.copyOfRange(48, 56))
        state = state.copy(kAuth = authKey, updatedAtMs = System.currentTimeMillis())
        Libre3StateStore.save(context, slot, state)
        log("handshake done")
        gatt?.let { enableNotification(it, charPatchControl) }
    }

    // ------------------------------------------------------------------ data

    private fun handleNotification(g: BluetoothGatt, uuid: UUID, value: ByteArray) {
        if (g !== gatt) return
        when (uuid) {
            Libre3Packets.SEC_CHAR_COMMAND_RESPONSE,
            Libre3Packets.SEC_CHAR_CERT_DATA,
            Libre3Packets.SEC_CHAR_CHALLENGE_DATA -> handleSecurityNotification(uuid, value)
            Libre3Packets.CHAR_GLUCOSE_DATA -> glucoseData(value)
            Libre3Packets.CHAR_CLINICAL_DATA -> fastData(value)
            Libre3Packets.CHAR_HISTORIC_DATA -> historicData(value)
            Libre3Packets.CHAR_PATCH_STATUS -> patchStatus(value)
            Libre3Packets.CHAR_PATCH_CONTROL -> {
                // answer to a request: the next one may go
                crypto?.decrypt(Libre3Crypto.Kind.PATCH_CONTROL, value)
                backfillBusy = false
                writingCommand = false
                sendNextCommand()
            }
            Libre3Packets.CHAR_EVENT_LOG -> eventLog(value)
            Libre3Packets.CHAR_FACTORY_DATA -> {}
            else -> log("unknown characteristic $uuid")
        }
    }

    /** The one-minute packet arrives in parts (20 + 15 bytes). */
    private fun glucoseData(value: ByteArray) {
        val room = oneMinute.size - oneMinuteSize
        val n = minOf(value.size, room)
        System.arraycopy(value, 0, oneMinute, oneMinuteSize, n)
        oneMinuteSize += n
        if (oneMinuteSize < oneMinute.size) return
        oneMinuteSize = 0
        keyFailures = 0
        val plain = crypto?.decrypt(Libre3Crypto.Kind.ONE_MINUTE, oneMinute.copyOf()) ?: run {
            log("one-minute packet could not be decrypted")
            gatt?.let { runCatching { it.disconnect() } }
            return
        }
        val m = Libre3Packets.parseOneMinute(plain) ?: return
        val now = System.currentTimeMillis()
        lastDataAtMs = now
        lastLifeCountSeen = m.lifeCount
        if (m.isValid) {
            // RONDE 296 (op melding: "last connected update niet bij iedere nieuwe sensor
            // waarde") — hetzelfde gebrek als CareSens Air en Dexcom G6 ooit hadden (zie hun
            // eigen RONDE-fixes in CareSensAirDriver.kt/DexcomG6Driver.kt): lastConnectedAtMs
            // werd hier alleen bij het voltooien van de BLE-handshake gezet
            // (handleDescriptorWritten()'s CHAR_PATCH_STATUS-tak), dus bleef vastgevroren
            // zolang de verbinding openbleef. Nu, net als bij die twee andere sensortypes,
            // bij elke geldige meting bijwerken.
            state = state.copy(lastConnectedAtMs = now)
            Libre3StateStore.save(context, slot, state)
            onReading(Reading(now, m.glucoseMgdl.toDouble(), m.rateMgdlPerMin, m.lifeCount, fromBackfill = false))
        } else {
            log("one-minute value ${m.glucoseMgdl} is not valid (life ${m.lifeCount})")
        }
        persistLife(m.lifeCount, m.historicLifeCount)
        runCatching { gatt?.readRemoteRssi() }
    }

    private fun fastData(value: ByteArray) {
        val plain = crypto?.decrypt(Libre3Crypto.Kind.FAST_DATA, value) ?: run {
            log("fast data could not be decrypted")
            return
        }
        val f = Libre3Packets.parseFastData(plain) ?: return
        // Only old values: the live value of this minute comes through the one-minute packet.
        if (f.isValid && f.lifeCount < lastLifeCountSeen) {
            val ts = state.sensorStartMs + f.lifeCount * 60_000L
            onReading(Reading(ts, f.glucoseMgdl.toDouble(), null, f.lifeCount, fromBackfill = true))
        }
    }

    private fun historicData(value: ByteArray) {
        val plain = crypto?.decrypt(Libre3Crypto.Kind.HISTORIC, value) ?: return
        val h = Libre3Packets.parseHistory(plain) ?: return
        val last = h.lifeCountAt(h.valuesMgdl.size - 1)
        if (last > state.lastHistoricLifeCount) {
            state = state.copy(lastHistoricLifeCount = last)
            Libre3StateStore.save(context, slot, state)
        }
    }

    private fun eventLog(value: ByteArray) {
        // 7 bytes per event: lifeCount, error, event (2 bytes each) and an index (0xFF = no data).
        val plain = crypto?.decrypt(Libre3Crypto.Kind.EVENT_LOG, value) ?: return
        var i = plain.size / 7 - 1
        while (i >= 0) {
            val index = plain[i * 7 + 6].toInt() and 0xFF
            if (index != 0xFF) {
                lastEventReceived = index
                return
            }
            i--
        }
    }

    private fun patchStatus(value: ByteArray) {
        val plain = crypto?.decrypt(Libre3Crypto.Kind.PATCH_STATUS, value) ?: return
        val p = Libre3Packets.parsePatchStatus(plain) ?: return
        if (p.currentLifeCount < 0) return
        if (backfillBusy) return
        // After a gap: ask for the history and the fast values that we missed.
        val startHistoric = Libre3Packets.backfillStartHistoric(p.currentLifeCount)
        if (startHistoric > state.lastHistoricLifeCount) {
            val from = maxOf(state.lastHistoricLifeCount, 5)
            log("backfill history from $from")
            queueCommand(Libre3Packets.historyRequest(from))
            backfillBusy = true
        }
        if (state.lastLifeCount < p.currentLifeCount - 1) {
            val from = state.lastLifeCount
            log("backfill fast data from $from")
            queueCommand(Libre3Packets.clinicalRequest(from))
            backfillBusy = true
        }
        val events = p.index + 1
        if (events > lastEventReceived) queueCommand(Libre3Packets.eventLogRequest(lastEventReceived))
    }

    private fun persistLife(life: Int, historic: Int) {
        if (life - state.lastLifeCount >= 5 || life < state.lastLifeCount) {
            state = state.copy(lastLifeCount = life, lastHistoricLifeCount = maxOf(state.lastHistoricLifeCount, historic))
            Libre3StateStore.save(context, slot, state)
        }
    }

    // ------------------------------------------------------------------ commands to the sensor

    private fun queueCommand(plain: ByteArray) {
        val c = crypto ?: return
        sendQueue.addLast(c.encrypt(Libre3Crypto.Kind.COMMAND_OUT, plain))
        if (!writingCommand) sendNextCommand()
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun sendNextCommand() {
        val g = gatt ?: return
        val control = charPatchControl ?: return
        val next = sendQueue.removeFirstOrNull() ?: return
        control.value = next
        writingCommand = g.writeCharacteristic(control)
        if (!writingCommand) log("command write failed")
    }

    // ------------------------------------------------------------------ helpers

    // RONDE 263 — a best-effort nudge for the one failure a watchdog CAN fix: LibreHulp's
    // process died (crash, a phone maker's own aggressive battery cleanup) without the app being
    // force-stopped. An explicit force-stop is an Android-level dead end on purpose (see
    // LibreHulpInstaller.kt's kdoc) — no app can wake another out of that, not even this one, so
    // this is only ever a cheap extra try, never the only way back. CarrierKeepAlive is a plain
    // Service (not an Activity), so starting it from here is not subject to Android's background-
    // activity-launch limits, and needs no new permission: it only shows its own small ongoing
    // notification when woken, nothing sensitive.
    private fun attemptLibreHulpWake() {
        if (!LibreHulpInstaller.isInstalled(context)) return
        try {
            val intent = Intent().setComponent(
                ComponentName(LibreHulpInstaller.PACKAGE_NAME, "tk.glucodata.CarrierKeepAlive")
            )
            context.startForegroundService(intent)
            log("tried to wake LibreHulp")
        } catch (t: Throwable) {
            log("could not wake LibreHulp: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun status(text: String) = onStatus(text)

    private fun log(text: String) = DiagnosticFileLogger.log("Libre3: $text")

    companion object {
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
