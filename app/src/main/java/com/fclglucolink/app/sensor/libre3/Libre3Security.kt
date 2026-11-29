package com.fclglucolink.app.sensor.libre3

import android.content.Context
import android.net.Uri
import android.os.Bundle

/**
 * RONDE 263 — the part of the Libre 3 key handshake that needs the Abbott security library.
 *
 * FCLGlucoLink does all Bluetooth work itself. For these few steps it asks the JugglucoNG app (the
 * own fork with `Libre3SecurityProvider`), which holds the library and the Abbott keys. So no Abbott
 * code or key is stored in this app. Later this interface can get an own, built-in implementation.
 *
 * All calls block and must not run on the main thread.
 */
interface Libre3Security {
    /** Loads the stored key [kAuth] (or null for a new sensor). Returns false if it failed. */
    fun initSecurity(kAuth: ByteArray?): Boolean

    /** Gives the sensor certificate (140 bytes) to the library. */
    fun setPatchCertificate(data: ByteArray): Boolean

    /** The app certificate that the sensor wants to see, or null. */
    fun appCertificate(): ByteArray?

    fun processInt(i: Int, a: ByteArray?, b: ByteArray?): Int?

    fun processBar(i: Int, a: ByteArray?, b: ByteArray?): ByteArray?
}

/** Uses the JugglucoNG app through its content provider. */
class JugglucoNgSecurity(private val context: Context) : Libre3Security {

    private val authority: String? by lazy { findAuthority() }

    /** True if a JugglucoNG with the security provider is installed and answers. */
    fun isAvailable(): Boolean = authority != null

    override fun initSecurity(kAuth: ByteArray?): Boolean {
        val extras = Bundle()
        if (kAuth != null) extras.putByteArray("kAuth", kAuth)
        return call("initSecurity", extras)?.getBoolean("ok") ?: false
    }

    override fun setPatchCertificate(data: ByteArray): Boolean {
        val extras = Bundle().apply { putByteArray("data", data) }
        return call("setPatchCertificate", extras)?.getBoolean("ok") ?: false
    }

    override fun appCertificate(): ByteArray? = call("appCertificate", Bundle())?.getByteArray("data")

    override fun processInt(i: Int, a: ByteArray?, b: ByteArray?): Int? {
        val result = call("processint", args(i, a, b)) ?: return null
        return if (result.containsKey("res")) result.getInt("res") else null
    }

    override fun processBar(i: Int, a: ByteArray?, b: ByteArray?): ByteArray? =
        call("processbar", args(i, a, b))?.getByteArray("data")

    private fun args(i: Int, a: ByteArray?, b: ByteArray?): Bundle = Bundle().apply {
        putInt("i", i)
        if (a != null) putByteArray("a", a)
        if (b != null) putByteArray("b", b)
    }

    private fun call(method: String, extras: Bundle): Bundle? {
        val auth = authority ?: return null
        return runCatching {
            context.contentResolver.call(Uri.parse("content://$auth"), method, null, extras)
        }.getOrNull()?.takeIf { !it.containsKey("error") }
    }

    private fun findAuthority(): String? {
        for (pkg in CANDIDATE_PACKAGES) {
            val auth = "$pkg.libre3security"
            val answer = runCatching {
                context.contentResolver.call(Uri.parse("content://$auth"), "appCertificate", null, Bundle())
            }.getOrNull()
            if (answer != null && !answer.containsKey("error")) return auth
        }
        return null
    }

    companion object {
        /** The application id of the JugglucoNG fork, and its build variants. "librehulp" is the
         * invisible carrier build (own name "LibreHulp" and icon, see Common/build.gradle's
         * releasecarrier build type), the one meant to be installed alongside FCLGlucoLink. */
        val CANDIDATE_PACKAGES = listOf(
            "tk.glucodata.ng",
            "tk.glucodata.ng.librehulp",
            "tk.glucodata.ng.dub",
            "tk.glucodata.ng.dub2"
        )
    }
}
