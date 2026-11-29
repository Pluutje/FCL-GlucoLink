package com.fclglucolink.app.sensor.libre3

import android.nfc.Tag
import android.nfc.tech.NfcV
import com.fclglucolink.app.logging.DiagnosticFileLogger

/**
 * ============================================================================
 * FCLGlucoLink — Libre3 NFC-activering (RONDE 272, Task A fase 1b)
 * ============================================================================
 *
 * 29/11/2026 (editor, RONDE 272, op verzoek: "ga dan maar verder [met fase 1b]... gebruik dan maar
 * LibreHulp zoals het ook bij de vorige overname van de eerste sensor gebruikt werd") — de echte
 * activering van een Libre3-sensor via NFC, vanaf nu zelf in GlucoLink gebouwd in plaats van alleen
 * JugglucoNG's read-only info-commando (zie Libre3NfcReader.kt, fase 1a). De lopende BLE-verbinding
 * zelf (sleutel-handshake) blijft LibreHulp gebruiken — dat stuk is Abbott's eigen, afgeschermde
 * bibliotheek (`liblibre3extension.so`, letterlijk uit Abbott's eigen FreeStyle Libre 3-app gehaald,
 * geen broncode die zelf nagebouwd kan worden), zie de uitleg die hieraan voorafging in de chat.
 *
 * Dit bestand bevat uitsluitend de VAN-NUL-AF-ZELFGESCHREVEN activeringslaag: JugglucoNG's eigen
 * `dp_activation.hpp`/`loadlibs.cpp` (de "from-scratch"-variant, met zelf-verificatie tegen de
 * gesloten referentie-implementatie, maar zelf geen Abbott-code of -binair). Uitgezocht door
 * JugglucoNG's eigen bronbestanden te lezen (niet door webresearch):
 *
 * - `Common/src/libre3/java/tk/glucodata/libre3/NFC.java`'s `second(byte[] nfc1, Tag tag)` bouwt
 *   het commando: 3 header-bytes (`02 <A0|A8> 7A`) + een 10-bytes payload uit [activationCommandData].
 * - `Common/src/main/java/tk/glucodata/Libre3NfcSettings.java`'s `getCommandByte(nfc1)` kiest het
 *   commando: `nfc1[17]==1` → `0xA0` ("activate", gloednieuwe sensor), anders → `0xA8` ("switch
 *   receiver", al elders geactiveerd, dit apparaat als nieuwe ontvanger registreren). `nfc1[17]` is
 *   exact [Libre3NfcReader.PatchInfo.state] (zelfde offset in het 29-bytes info-antwoord, zie
 *   Libre3NfcReader.kt's `parsePatchInfo`).
 * - `Common/src/main/cpp/libre3/dp_activation.hpp`'s `activation_command_data(time, account)`:
 *   bytes 0-3 = (time-1) als uint32 little-endian, bytes 4-7 = account-ID-getal als uint32
 *   little-endian, bytes 8-9 = een CRC-16 (poly 0x1021, init 0xFFFF) over bytes 0-7 MET elke
 *   invoerbyte eerst bit-omgekeerd (`bitrev8`) — geverifieerd tegen het bestand's eigen
 *   `static_assert`-testvector: `activationCommandData(0x6286428d, 0x1f416d8d)` moet
 *   `8C4286628D6D411FBC93` opleveren (hier zelf nagerekend in Python vóór het overnemen in Kotlin).
 * - `Common/src/main/cpp/libre3/nfc.cpp`'s `interpret3NFC2` (het antwoord ontleden):
 *     - 4 bytes terug (`00 <recogn:u16 LE, moet 0x01A5 zijn> <error>`) → `error==0xB1` betekent
 *       "nog bezig, opnieuw tegen de telefoon houden"; andere foutcodes gecombineerd met
 *       `state==8`/`state==6` uit het EERDERE info-antwoord betekenen "sensor afgesloten/beëindigd".
 *     - 19 bytes terug, beginnend met `00 A5 00`, is het succesantwoord: 6-bytes device-adres,
 *       4-bytes pin, 4-bytes activeringstijd (seconden, little-endian), 2-bytes CRC.
 * - `Common/src/main/cpp/libre3/nfc.cpp`'s `mkdeviceaddressstr()`: het 6-bytes adres komt
 *   OMGEKEERD terug uit het antwoord t.o.v. het Bluetooth-MAC-adres dat `BluetoothAdapter
 *   .getRemoteDevice()` nodig heeft — `inbuf[5]:inbuf[4]:inbuf[3]:inbuf[2]:inbuf[1]:inbuf[0]`,
 *   bevestigd met een voorbeeld in die functie's eigen commentaarblok (ruwe bytes
 *   `11 1D B7 19 32 18` → MAC-adres `18:32:19:B7:1D:11`).
 *
 * BELANGRIJK om bij een live-test in de gaten te houden: de byte-volgorde van het adres en de
 * exacte 10-bytes payload zijn hierboven 1-op-1 overgenomen en met een bekend testvector
 * doorgerekend, maar dit is nog NOOIT tegen een echte sensor getest — dat moet de eerste live-test
 * bevestigen (zie DiagnosticFileLogger-regels hieronder voor wat er dan te zien moet zijn).
 */
object Libre3Activation {

    sealed interface ActivationResult {
        data class Success(
            val deviceAddress: String,
            val pin: ByteArray,
            val activationTimeMs: Long
        ) : ActivationResult
        /** Sensor is nog intern bezig (antwoordt met foutcode 0xB1) — de gebruiker moet de sensor
         *  nog een keer tegen de telefoon houden. */
        data object Busy : ActivationResult
        /** De sensor zelf meldt afgesloten/beëindigd (state 6 of 8 in het info-antwoord). */
        data class Terminated(val reason: String) : ActivationResult
        data class Failed(val reason: String) : ActivationResult
        /** RONDE 274 (op verzoek: "moet er een melding komen of maakt het niet uit als iemand een
         *  al geconnecteerde sensor nog een keer scant") — geen NFC-schrijfcommando werd verstuurd:
         *  dezelfde sensor is al verbonden en stuurt al waarden, dus een hernieuwde activering zou
         *  alleen een nieuwe PIN/sleutel-handshake forceren en de werkende verbinding onnodig
         *  verstoren. Puur een UI-mededeling, komt nooit uit [activate]/[parseResponse] zelf. */
        data class SkippedAlreadyConnected(val reason: String) : ActivationResult
    }

    /**
     * Stuurt het activerings-/wissel-ontvanger-commando (automatisch `0xA0` of `0xA8`, zie
     * klasse-kdoc) voor de sensor waarvan [patchInfo] net gelezen is (dezelfde fysieke tik — deze
     * functie doet zijn eigen `connect()`/`close()`, dus de tag moet nog in bereik zijn).
     */
    fun activate(tag: Tag, patchInfo: Libre3NfcReader.PatchInfo, accountIdNumber: Long): ActivationResult {
        val nfcV = NfcV.get(tag) ?: return ActivationResult.Failed("Geen NFC-V (ISO15693) tag")
        val commandByte: Byte = if (patchInfo.state == 1) 0xA0.toByte() else 0xA8.toByte()
        val nowSec = System.currentTimeMillis() / 1000L
        val payload = activationCommandData(nowSec, accountIdNumber)
        val command = byteArrayOf(0x02, commandByte, 0x7A) + payload
        DiagnosticFileLogger.log(
            "Libre3Activation: activatiecommando sturen (cmd=${"%02X".format(commandByte)}, " +
                "state=${patchInfo.state}, serial=${patchInfo.serial})"
        )
        return try {
            nfcV.connect()
            try {
                val response = Libre3NfcIo.issue(nfcV, command)
                    ?: return ActivationResult.Failed("Activatiecommando gaf geen antwoord")
                parseResponse(response, patchInfo)
            } finally {
                runCatching { nfcV.close() }
            }
        } catch (e: Exception) {
            DiagnosticFileLogger.log("Libre3Activation: uitzondering ${e.javaClass.simpleName}: ${e.message}")
            ActivationResult.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun parseResponse(raw: ByteArray, patchInfo: Libre3NfcReader.PatchInfo): ActivationResult {
        val rawHex = raw.joinToString("") { "%02X".format(it) }
        if (raw.size == 4) {
            // nfc2error: zero(1) + recogn(u16 LE) + error(1)
            val recogn = (raw[1].toInt() and 0xFF) or ((raw[2].toInt() and 0xFF) shl 8)
            if (raw[0] == 0.toByte() && recogn == 0x01A5) {
                val error = raw[3].toInt() and 0xFF
                if (error == 0xB1) {
                    DiagnosticFileLogger.log("Libre3Activation: sensor nog bezig (0xB1), opnieuw tegen de telefoon houden")
                    return ActivationResult.Busy
                }
                val terminated = patchInfo.state == 8 || patchInfo.state == 6
                DiagnosticFileLogger.log(
                    "Libre3Activation: foutantwoord error=${"%02X".format(error)} state=${patchInfo.state}, rawHex=$rawHex"
                )
                return if (terminated) {
                    ActivationResult.Terminated("Sensor is afgesloten/beëindigd (state=${patchInfo.state})")
                } else {
                    ActivationResult.Failed("Activatie gaf foutcode ${"%02X".format(error)}")
                }
            }
        }
        if (raw.size == 19 && raw[0] == 0.toByte() && (raw[1].toInt() and 0xFF) == 0xA5 && raw[2] == 0.toByte()) {
            val deviceAddressRaw = raw.copyOfRange(3, 9)
            val pin = raw.copyOfRange(9, 13)
            val activationTimeSecRaw = u32le(raw, 13)
            // RONDE 274 — bugfix, live-log: op de EERSTE activering (cmd=A0, state=1) antwoordt de
            // sensor met activationTime=0 (1-1-1970); pas een tweede bevraging (cmd=A8, state=2,
            // al geactiveerd) geeft de echte tijd terug. De sensor kent zijn eigen starttijd dus nog
            // niet op het exacte moment van de EERSTE 0xA0-aanroep. Val in dat geval terug op "nu"
            // zodat presoak/houdbaarheid niet op 1970 gebaseerd worden.
            val activationTimeSec = if (activationTimeSecRaw == 0L) {
                DiagnosticFileLogger.log("Libre3Activation: activationTime=0 van sensor, val terug op nu")
                System.currentTimeMillis() / 1000
            } else {
                activationTimeSecRaw
            }
            // RONDE 272 — omgekeerde bytevolgorde t.o.v. het ruwe antwoord, zie klasse-kdoc
            // (`mkdeviceaddressstr`).
            val address = deviceAddressRaw.reversedArray().joinToString(":") { "%02X".format(it) }
            DiagnosticFileLogger.log(
                "Libre3Activation: geactiveerd, address=$address " +
                    "activationTime=${java.util.Date(activationTimeSec * 1000)}"
            )
            return ActivationResult.Success(
                deviceAddress = address,
                pin = pin,
                activationTimeMs = activationTimeSec * 1000
            )
        }
        DiagnosticFileLogger.log("Libre3Activation: onbekend antwoordformaat (${raw.size} bytes), rawHex=$rawHex")
        return ActivationResult.Failed("Onbekend antwoordformaat (${raw.size} bytes)")
    }

    private fun u32le(data: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 4) value = value or ((data[offset + i].toLong() and 0xFF) shl (8 * i))
        return value
    }

    /** Puur, los van NFC-I/O testbaar — de 10-bytes activeringspayload. 1-op-1 overgenomen van
     *  JugglucoNG's `dp::activation_command_data()` (`dp_activation.hpp`), zie klasse-kdoc voor
     *  het geverifieerde testvector. */
    fun activationCommandData(nowSec: Long, accountIdNumber: Long): ByteArray {
        val timeMinusOne = (nowSec - 1) and 0xFFFFFFFFL
        val account = accountIdNumber and 0xFFFFFFFFL
        val bytes = ByteArray(10)
        for (i in 0 until 4) bytes[i] = ((timeMinusOne shr (8 * i)) and 0xFFL).toByte()
        for (i in 0 until 4) bytes[4 + i] = ((account shr (8 * i)) and 0xFFL).toByte()
        val crc = activationCrc(bytes.copyOfRange(0, 8))
        bytes[8] = (crc and 0xFF).toByte()
        bytes[9] = ((crc shr 8) and 0xFF).toByte()
        return bytes
    }

    /** CRC-16 (poly 0x1021, init 0xFFFF) met bit-omgekeerde invoerbytes — 1-op-1 overgenomen van
     *  `dp_activation.hpp`'s `activation_crc`/`bitrev8`. */
    private fun activationCrc(data: ByteArray): Int {
        var crc = 0xFFFF
        for (b in data) {
            val rev = bitrev8(b.toInt() and 0xFF)
            crc = crc xor (rev shl 8)
            repeat(8) {
                crc = if ((crc and 0x8000) != 0) ((crc shl 1) xor 0x1021) else (crc shl 1)
                crc = crc and 0xFFFF
            }
        }
        return crc
    }

    private fun bitrev8(b: Int): Int {
        var x = b and 0xFF
        x = ((x and 0xF0) shr 4) or ((x and 0x0F) shl 4)
        x = ((x and 0xCC) shr 2) or ((x and 0x33) shl 2)
        x = ((x and 0xAA) shr 1) or ((x and 0x55) shl 1)
        return x and 0xFF
    }
}
