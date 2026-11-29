package com.fclglucolink.app.sensor.libre3

import android.nfc.tech.NfcV
import com.fclglucolink.app.logging.DiagnosticFileLogger

/**
 * RONDE 272 (Task A fase 1b) — shared NFC-V transceive-with-retry helper.
 *
 * 29/11/2026 (editor) — pulled out of `Libre3NfcReader.kt` so `Libre3Activation.kt` can reuse the
 * exact same retry/timeout pattern instead of duplicating it (CLAUDE.md: avoid duplication, move
 * shared code to one place). Behaviour is unchanged from the original `Libre3NfcReader.issue()`.
 */
object Libre3NfcIo {

    private const val NFC_TIMEOUT_MS = 5_000L
    private const val RETRIES = 10

    /** Zelfde retry/timeout-patroon als JugglucoNG's `AlgNfcV.issuenfc()`: tot 10 pogingen,
     *  en een mislukte transceive telt pas als definitieve mislukking na 5s. Een geldig
     *  ISO15693-antwoord heeft een EVEN eerste byte (geen foutvlag). */
    fun issue(nfcV: NfcV, cmd: ByteArray): ByteArray? {
        val cmdHex = cmd.joinToString("") { "%02X".format(it) }
        val deadline = System.currentTimeMillis() + NFC_TIMEOUT_MS
        var lastExceptionSummary: String? = null
        var lastBadResponseHex: String? = null
        repeat(RETRIES) { attempt ->
            try {
                val resp = nfcV.transceive(cmd)
                if (resp.isNotEmpty() && (resp[0].toInt() and 1) == 0) return resp
                lastBadResponseHex = if (resp.isEmpty()) "(leeg)" else resp.joinToString("") { "%02X".format(it) }
            } catch (e: Exception) {
                lastExceptionSummary = "${e.javaClass.simpleName}: ${e.message}"
                if (System.currentTimeMillis() > deadline) {
                    DiagnosticFileLogger.log(
                        "Libre3NfcIo: cmd=$cmdHex gestopt na poging ${attempt + 1}/$RETRIES (timeout), " +
                            "laatste uitzondering: $lastExceptionSummary"
                    )
                    return null
                }
            }
        }
        DiagnosticFileLogger.log(
            "Libre3NfcIo: cmd=$cmdHex geen geldig antwoord na $RETRIES pogingen — " +
                "laatste uitzondering: ${lastExceptionSummary ?: "(geen)"}, laatste foute respons: ${lastBadResponseHex ?: "(geen)"}"
        )
        return null
    }
}
