package com.fclglucolink.app.sensor.libre3

import android.nfc.Tag
import android.nfc.tech.NfcV
import com.fclglucolink.app.logging.DiagnosticFileLogger

/**
 * ============================================================================
 * FCLGlucoLink — Libre3 NFC-tag lezen (RONDE 266, Task A fase 1a: ALLEEN LEZEN)
 * ============================================================================
 *
 * 29/11/2026 (editor, RONDE 266) — eerste stap van "native NFC-activering in GlucoLink":
 * de tag detecteren en de patch-info (serienummer, warmup, weardduur, status) uitlezen en
 * tonen, ZONDER iets te activeren of te schrijven. Puur read-only ISO15693-commando's.
 *
 * 29/11/2026 (editor, RONDE 267, BUGFIX na live-test: een gloednieuwe, nooit gebruikte Libre3
 * gaf exact dezelfde "info-commando geen antwoord"-fout als de kapotte sensor — dus lag het NIET
 * aan de sensor, maar aan het commando zelf). `ScanNfcV.scan()` had ik verkeerd gelezen: de
 * parameter-byte `0x07` is Libre2's EIGEN manufacturer-code, en een MISLUKKING van dat exacte
 * commando is hoe JugglucoNG juist "dit is een Libre3, geen Libre2" herkent — het was dus nooit
 * een universeel Libre2+Libre3-commando. Losstaand onderzoek (jwoglom/Juggluco PR #2, een
 * read-only diagnose-commando specifiek voor Libre3) bevestigt: Libre3 gebruikt dezelfde
 * commandostructuur maar manufacturer-code `0x7A` in plaats van `0x07`. Volgens meerdere
 * onafhankelijke open-source reverse-engineering-projecten (LibreCRKit, DiaBLE,
 * RoundWhiteDiscKit) is dit kale patch-info-lezen bovendien ONGEAUTHENTICEERD — de
 * certificaat/ECDH-crypto (zoals Libre3Security.kt die via JugglucoNG leent) is pas nodig voor
 * de BLE-glucosestroom, niet voor dit NFC-leescommando. Dat ondersteunt het doel van deze fase:
 * dit stukje kan zonder LibreHulp/JugglucoNG blijven werken.
 *
 * Het "info"-commando (`flags=0x02, cmd=0xA1, manufacturer=0x7A` voor Libre3) wordt gebruikt om
 * te bevestigen dat de tag reageert, dezelfde structuur als JugglucoNG's `AlgNfcV.nfcinfotimes()`
 * (die gebruikt `0x07`, Libre2's eigen code).
 *
 * 29/11/2026 (editor, RONDE 268, TWEEDE BUGFIX na live-test: het info-commando werkte nu wél
 * (29 bytes terug), maar het daaropvolgende Read-Multiple-Blocks-commando (`0x23`, voor de
 * "volledige 344-bytes patch-data") gaf alleen maar nullen terug — geen ISO15693-foutmelding,
 * gewoon lege data) — losstaand onderzoek (RoundWhiteDiscKit's/Libre3Bridge's protocol-docs)
 * legt uit waarom: **Libre3 heeft via NFC helemaal geen apart blok-leescommando.** Anders dan
 * Libre2 (waar Read Multiple Blocks de hele geschiedenis van de tag haalt) kent Libre3's
 * NFC-laag maar twee functies: dit info-commando (`0xA1`/`0x7A`, al bevestigd werkend) en een
 * activerings-/wissel-ontvanger-commando (`0xA0`/`0xA8`, nog niet gebruikt in deze read-only
 * fase). Alle overige data (glucosewaarden, geschiedenis) komt uitsluitend via BLE. De
 * serienummer/warmup/weardduur/status-velden zitten dus gewoon al in dit ene 29-bytes
 * info-antwoord — er hoeft niets extra's gelezen te worden. `readPatchData()`/het
 * Read-Multiple-Blocks-commando is daarom verwijderd.
 *
 * De 26-bytes "firstnfc"-struct-layout (serienummer, warmup, weardduur, status) komt uit
 * JugglucoNG's Libre3-specifieke `nfc.cpp`, maar het info-antwoord is hier nog niet op een
 * echte Libre3-tag doorgerekend — `parsePatchInfo()` logt daarom ALTIJD de ruwe hex-bytes
 * (ook bij een parse-mislukking), zodat een volgende test de juiste offsets/structuur meteen
 * kan bevestigen in plaats van nog een keer blind te gokken.
 *
 * Dit is puur lezend (geen schrijfcommando's) — in het ergste geval komt er een ongeldig/leeg
 * resultaat terug, geen risico voor de sensor.
 *
 * 29/11/2026 (editor, RONDE 272) — het retry/timeout-stuk (`issue()`) is verhuisd naar
 * `Libre3NfcIo.kt`, zodat `Libre3Activation.kt` (fase 1b, de echte activering) dezelfde
 * logica hergebruikt in plaats van 'm te dupliceren.
 */
object Libre3NfcReader {

    /** 26-bytes "firstnfc"-struct uit JugglucoNG's nfc.cpp, hier 1-op-1 overgenomen. */
    data class PatchInfo(
        val secVersion: Int,
        val localization: Int,
        val puckGen: Int,
        val wearDurationMinutes: Int,
        val firmwareVersion: Long,
        val productType: Int,
        val warmupMinutes: Int,
        val state: Int,
        val serial: String,
        val rawHex: String
    )

    sealed interface ReadResult {
        data class Success(val uidHex: String, val info: PatchInfo) : ReadResult
        /** Tag gelezen, maar de eerste 26 bytes zagen er niet uit als het bekende struct —
         *  dit is precies het "mijn aanname klopt niet"-scenario, met de ruwe bytes erbij
         *  zodat we verder kunnen zoeken. */
        data class ParseFailed(val uidHex: String, val rawHex: String, val reason: String) : ReadResult
        data class Failed(val reason: String) : ReadResult
    }

    fun read(tag: Tag): ReadResult {
        val nfcV = NfcV.get(tag)
        val uidHex = tag.id?.joinToString("") { "%02X".format(it) } ?: "?"
        if (nfcV == null) {
            DiagnosticFileLogger.log("Libre3NfcReader: tag $uidHex is geen NfcV-tag")
            return ReadResult.Failed("Geen NFC-V (ISO15693) tag")
        }
        DiagnosticFileLogger.log("Libre3NfcReader: start lezen, uid=$uidHex")
        return try {
            nfcV.connect()
            DiagnosticFileLogger.log("Libre3NfcReader: verbonden met tag, info-commando sturen")
            try {
                // RONDE 267 — manufacturer-code 0x7A (122), NIET Libre2's 0x07 (zie klasse-kdoc).
                val info = Libre3NfcIo.issue(nfcV, byteArrayOf(2, -95, 122))
                if (info == null) {
                    DiagnosticFileLogger.log("Libre3NfcReader: info-commando gaf geen antwoord (uid=$uidHex)")
                    return ReadResult.Failed("Info-commando (0xA1) gaf geen antwoord — geen Libre-tag, of te ver weg")
                }
                val rawHex = info.joinToString("") { "%02X".format(it) }
                // RONDE 268 — ALTIJD loggen, ook als het parsen hieronder lukt: dit is de enige
                // data die Libre3 via NFC teruggeeft, dus bij twijfel over de structuur is dit
                // de ground truth om tegen te controleren.
                DiagnosticFileLogger.log("Libre3NfcReader: info ontvangen (${info.size} bytes), rawHex=$rawHex")
                val parsed = parsePatchInfo(info)
                    ?: run {
                        DiagnosticFileLogger.log("Libre3NfcReader: parsen mislukt, rawHex=$rawHex")
                        return ReadResult.ParseFailed(
                            uidHex, rawHex,
                            "Geen bekende prefix/structuur gevonden in het info-antwoord"
                        )
                    }
                DiagnosticFileLogger.log(
                    "Libre3NfcReader: gelukt, serial=${parsed.serial} warmup=${parsed.warmupMinutes}min " +
                        "wear=${parsed.wearDurationMinutes}min state=${parsed.state}"
                )
                ReadResult.Success(uidHex, parsed)
            } finally {
                runCatching { nfcV.close() }
            }
        } catch (e: Exception) {
            DiagnosticFileLogger.log("Libre3NfcReader: uitzondering ${e.javaClass.simpleName}: ${e.message} (uid=$uidHex)")
            ReadResult.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Zelfde logica als JugglucoNG's `libre3nfc::nfcPayloadOffset()` (nfcmetadata.hpp):
     *  een geldig antwoord begint met 0x00, 0xA5, 0x00, dan pas de payload.
     *
     *  29/11/2026 (RONDE 269, BUGFIX — zie klasse-kdoc: live-test met een echt 29-bytes
     *  info-antwoord bevestigt dat Android's `NfcV.transceive()` hier GEEN losse ISO15693-
     *  vlagbyte vooraan laat staan om apart te strippen — het antwoord begint al meteen met
     *  Abbott's eigen 0x00/0xA5/0x00-framing. De `drop(1)` die hier eerder stond was dus zelf
     *  de bug (verschoof alles een byte, waardoor `data[0]` nooit 0x00 kon zijn). Met `raw`
     *  rechtstreeks (geen drop) klopt alles: 29 bytes − 3-bytes-prefix = exact de 26-bytes
     *  firstnfc-struct, en de velden kwamen overeen met een net geplaatste Libre3 Plus
     *  (weardduur 21600 min = 15 dagen, warmup 60 min, serienummer "0RW7K4C9U"). */
    private fun parsePatchInfo(raw: ByteArray): PatchInfo? {
        val data = raw
        if (data.size < 3 || data[0] != 0.toByte() || (data[1].toInt() and 0xFF) != 0xA5) return null
        var pos = 2
        while (pos < data.size && (data[pos].toInt() and 0xFF) == 0xA5) pos++
        if (pos == data.size || data[pos] != 0.toByte()) return null
        pos++
        if (data.size - pos < 26) return null

        fun u16(offset: Int) =
            (data[pos + offset].toInt() and 0xFF) or ((data[pos + offset + 1].toInt() and 0xFF) shl 8)
        fun u32(offset: Int): Long {
            var value = 0L
            for (i in 0 until 4) value = value or ((data[pos + offset + i].toLong() and 0xFF) shl (8 * i))
            return value
        }

        val warmupRaw = data[pos + 13].toInt() and 0xFF
        val serialBytes = data.copyOfRange(pos + 15, pos + 24)
        return PatchInfo(
            secVersion = u16(0),
            localization = u16(2),
            puckGen = u16(4),
            wearDurationMinutes = u16(6),
            firmwareVersion = u32(8),
            productType = data[pos + 12].toInt() and 0xFF,
            warmupMinutes = warmupRaw * 5,
            state = data[pos + 14].toInt() and 0xFF,
            serial = String(serialBytes, Charsets.US_ASCII),
            rawHex = data.joinToString("") { "%02X".format(it) }
        )
    }
}
