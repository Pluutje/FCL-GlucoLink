package com.fclglucolink.app.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import com.fclglucolink.app.BuildConfig
import com.fclglucolink.app.logging.DiagnosticFileLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * RONDE 263 — downloadt en installeert LibreHulp (de onzichtbare JugglucoNG-drager die de Libre 3
 * veiligheidsstap doet, zie Libre3Security.kt) als die nog niet aanwezig is, zodat een nieuwe
 * gebruiker die de Libre 3 kiest dat niet zelf hoeft te zoeken/regelen.
 *
 * Zelfde opzet als [UpdateInstaller] (ook hier: Android toont zelf nog een installatiebevestiging,
 * dat kan geen enkele app overslaan), maar deze download is een vaste GitHub-releaselink in de
 * eigen FCLGlucoLink-repo, geen "nieuwste GlucoLink-versie"-logica — er is maar één bestand, één
 * keer geüpload, dat zelden verandert.
 */
object LibreHulpInstaller {

    /** Zelfde package-id als Common/build.gradle's `releasecarrier`-buildtype (applicationIdSuffix). */
    const val PACKAGE_NAME = "tk.glucodata.ng.librehulp"

    // RONDE 263 — een eigen, vaste release-tag ("librehulp"), GEEN "latest": "latest" is de
    // meest recente release van de hele repo, dus zodra er weer een gewone GlucoLink-appversie
    // uitkomt zou die "latest" overnemen en zou deze link breken. Met een eigen tag blijft dit
    // bestand bereikbaar ongeacht hoeveel app-releases er daarna nog bijkomen.
    private const val DOWNLOAD_URL =
        "https://github.com/${GitHubApi.OWNER}/${GitHubApi.REPO}/releases/download/librehulp/LibreHulp.apk"

    fun isInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(PACKAGE_NAME, 0)
        true
    }.getOrDefault(false)

    /** Zelfde resultaattype als [UpdateInstaller.downloadAndLaunchInstall] — zie daar voor de betekenis. */
    suspend fun downloadAndLaunchInstall(context: Context): UpdateInstaller.InstallLaunchResult {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            return UpdateInstaller.InstallLaunchResult.NeedsInstallPermission
        }

        val apkFile = withContext(Dispatchers.IO) {
            runCatching { downloadApk(context) }
        }.getOrElse { e ->
            val detail = "${e.javaClass.simpleName}: ${e.message ?: "(no message)"}"
            DiagnosticFileLogger.log("LibreHulpInstaller: download failed — $detail")
            return UpdateInstaller.InstallLaunchResult.Failed(detail)
        }

        val archive = context.packageManager.getPackageArchiveInfo(apkFile.path, 0)
        if (archive == null || archive.packageName != PACKAGE_NAME) {
            apkFile.delete()
            return UpdateInstaller.InstallLaunchResult.Failed("The downloaded file is not LibreHulp")
        }

        return runCatching {
            val apkUri = FileProvider.getUriForFile(
                context,
                "${BuildConfig.APPLICATION_ID}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            UpdateInstaller.InstallLaunchResult.Launched
        }.getOrElse { e ->
            UpdateInstaller.InstallLaunchResult.Failed(e.message ?: "Could not open the install screen")
        }
    }

    private fun downloadApk(context: Context): File {
        val connection = URL(DOWNLOAD_URL).openConnection() as HttpURLConnection
        connection.setRequestProperty("User-Agent", "FCLGlucoLink")
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 15_000
            connection.readTimeout = 120_000

            val responseCode = connection.responseCode
            if (responseCode != HttpURLConnection.HTTP_OK) {
                val errorBody = runCatching {
                    connection.errorStream?.bufferedReader()?.use { it.readText() }
                }.getOrNull()
                throw IllegalStateException(
                    "GitHub download returned HTTP $responseCode" + (errorBody?.let { ": $it" } ?: "")
                )
            }

            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val outputFile = File(updatesDir, "librehulp.apk")
            connection.inputStream.use { input ->
                outputFile.outputStream().use { output -> input.copyTo(output) }
            }
            return outputFile
        } finally {
            connection.disconnect()
        }
    }
}
