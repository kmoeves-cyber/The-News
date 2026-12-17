package com.kyle.thenews

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

data class AppUpdate(val buildNumber: Int, val apkUrl: String)

/**
 * Checks GitHub for a newer build, downloads it, and hands it to Android's installer.
 * Android always shows its own "Update this app?" screen; apps outside the Play Store
 * can't skip that tap.
 */
object Updater {
    private const val LATEST_RELEASE =
        "https://api.github.com/repos/kmoeves-cyber/The-News/releases/latest"

    const val KEY_UPDATE_ERROR = "update_error"

    val currentBuild: Int get() = BuildConfig.VERSION_CODE

    /** Returns the newer build if there is one, or null if this is the latest. */
    fun check(): AppUpdate? {
        val conn = URL(LATEST_RELEASE).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            if (conn.responseCode != 200) throw IOException("GitHub answered HTTP ${conn.responseCode}")
            val release = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val build = release.optString("tag_name").removePrefix("build-").toIntOrNull() ?: return null
            if (build <= currentBuild) return null
            val assets = release.optJSONArray("assets") ?: return null
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                if (asset.optString("name").endsWith(".apk")) {
                    return AppUpdate(build, asset.getString("browser_download_url"))
                }
            }
            return null
        } finally {
            conn.disconnect()
        }
    }

    /** Downloads the APK into the app's cache, reporting 0-100 as it goes. */
    fun download(context: Context, update: AppUpdate, onProgress: (Int) -> Unit): File {
        val file = File(context.cacheDir, "update.apk")
        val conn = URL(update.apkUrl).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            if (conn.responseCode != 200) throw IOException("Download failed (HTTP ${conn.responseCode})")
            val total = conn.contentLengthLong
            conn.inputStream.use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    var lastPercent = -1
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        done += read
                        if (total > 0) {
                            val percent = (done * 100 / total).toInt()
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(percent)
                            }
                        }
                    }
                }
            }
            return file
        } finally {
            conn.disconnect()
        }
    }

    /** Android needs a one-time OK before an app can install updates. */
    fun canInstall(context: Context): Boolean = context.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings(context: Context) {
        context.startActivity(
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    /** Hands the APK to Android, which then shows its "Update this app?" screen. */
    fun install(context: Context, apk: File) {
        NewsStore.prefs(context).edit().remove(KEY_UPDATE_ERROR).apply()
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            apk.inputStream().use { input ->
                session.openWrite("update.apk", 0, apk.length()).use { output ->
                    input.copyTo(output)
                    session.fsync(output)
                }
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
            val callback = PendingIntent.getBroadcast(
                context,
                sessionId,
                Intent(context, InstallResultReceiver::class.java),
                flags,
            )
            session.commit(callback.intentSender)
        }
    }
}

/** Android reports back here: show its confirm screen, or save why it failed. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                confirm?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            PackageInstaller.STATUS_SUCCESS -> Unit
            PackageInstaller.STATUS_FAILURE_ABORTED -> Unit // you tapped Cancel
            PackageInstaller.STATUS_FAILURE_CONFLICT,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> saveError(
                context,
                "Android won't put this update over the version you have, because it was signed " +
                    "with a different key. Uninstall The News once, then install the newest " +
                    "version from GitHub. Updates work from the app after that.",
            )
            else -> saveError(
                context,
                "The update didn't install: " +
                    (intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "unknown reason"),
            )
        }
    }

    private fun saveError(context: Context, message: String) {
        NewsStore.prefs(context).edit().putString(Updater.KEY_UPDATE_ERROR, message).apply()
    }
}
