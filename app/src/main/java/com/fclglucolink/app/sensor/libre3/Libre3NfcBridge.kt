package com.fclglucolink.app.sensor.libre3

import android.nfc.Tag
import com.fclglucolink.app.logging.DiagnosticFileLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * RONDE 266 — geeft een NFC-tag die MainActivity's foreground-dispatch net binnenkreeg door
 * aan welk scherm er ook naar luistert (nu alleen Libre3StatusScreen's testknop), zonder dat
 * MainActivity zelf iets van Compose-navigatie hoeft te weten. Zelfde soort losse bridge-
 * object als ConnectionStatusBridge.kt, maar dan voor dit ene eenmalige event in plaats van
 * doorlopende status.
 *
 * RONDE 278 (bugfix, na live-loganalyse: "hij verbindt toch steeds niet", met als terugkerend
 * patroon in de log een "IOException: Only one TagTechnology can be connected at a time" en een
 * "SecurityException: Tag ... is out of date") — Android levert bij één fysieke tik vaak MEERDERE
 * NFC_TAG_DISCOVERED-events af (de sensor hoeft maar heel even te wiebelen terwijl 'm tegen de
 * telefoon gehouden wordt). Elk event riep hier `onTagDiscovered()` opnieuw aan, en omdat
 * Libre3StatusScreen.kt's `LaunchedEffect(nfcTag)` op die waarde gesleuteld is, annuleerde Compose
 * de nog lopende verwerking van het VORIGE event bij elk volgend event — soms midden in een al
 * bijna voltooide BLE-handshake (gezien in het log: "handshake done" direct gevolgd door een
 * nieuwe NFC-tik die alles opnieuw liet beginnen). Nu: eenzelfde tag-UID die binnen
 * [DEBOUNCE_WINDOW_MS] nog een keer binnenkomt, wordt genegeerd i.p.v. doorgegeven — een echte,
 * bewust herhaalde tik (bijv. om een andere/afgelopen sensor opnieuw te activeren) duurt in de
 * praktijk altijd veel langer dan dat, dus dat blijft gewoon werken.
 */
object Libre3NfcBridge {
    private val _lastTag = MutableStateFlow<Tag?>(null)
    val lastTag = _lastTag.asStateFlow()

    private var lastAcceptedUidHex: String? = null
    private var lastAcceptedAtMs: Long = 0L
    private const val DEBOUNCE_WINDOW_MS = 5_000L

    fun onTagDiscovered(tag: Tag) {
        val uidHex = tag.id?.joinToString("") { "%02x".format(it) }
        val now = System.currentTimeMillis()
        if (uidHex != null && uidHex == lastAcceptedUidHex && now - lastAcceptedAtMs < DEBOUNCE_WINDOW_MS) {
            DiagnosticFileLogger.log(
                "Libre3NfcBridge: overlappende NFC-tik genegeerd (uid=$uidHex, " +
                    "${now - lastAcceptedAtMs}ms na de vorige — waarschijnlijk hetzelfde fysieke tikmoment)"
            )
            return
        }
        lastAcceptedUidHex = uidHex
        lastAcceptedAtMs = now
        _lastTag.value = tag
    }

    /** Aanroepen door een scherm zodra het de tag verwerkt heeft, zodat hetzelfde tag-object
     *  niet nog een keer als "nieuw" gezien wordt na bijv. een scherm-herstart. */
    fun consume() {
        _lastTag.value = null
    }
}
