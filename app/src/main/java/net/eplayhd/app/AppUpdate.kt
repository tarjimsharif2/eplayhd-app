package net.eplayhd.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Environment
import android.util.Log
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks the resolved base URL (ServerConfig) + check-update.php on launch.
 * - maintenance: blocks the app with the admin's message.
 * - force_update: FULL-SCREEN blocking update screen (via ForceUpdateHost),
 *   the update downloads INSIDE the app with visible progress on that
 *   screen and then opens the installer (user grants "install unknown
 *   apps" once). Back is ignored while blocked, the drawer is locked,
 *   and returning from the installer without installing re-runs the
 *   check (MainActivity.onResume) and re-blocks only if the server
 *   still demands a newer version. A failed download leaves the block
 *   up with the error and a Retry button. Without a ForceUpdateHost
 *   (no caller uses one today) the old non-cancellable dialog is kept
 *   as a fallback.
 * - optional update: dialog with Later.
 * All check failures are silent: no update server must never block the
 * app, and the app always runs normally offline.
 *
 * Loop guard: a downloaded APK whose versionCode is not newer than the
 * installed one (e.g. the panel row names a code the file does not
 * carry) is never handed to the installer — the screen reports it
 * instead of reinstalling the same build forever.
 */
object AppUpdate {

    /** Surface MainActivity provides for the full-screen forced-update block. */
    interface ForceUpdateHost {
        fun showForceUpdate(
            apkUrl: String,
            latestVersion: String,
            changelog: String,
            latestVersionCode: Int,
            apkSizeBytes: Long,
            currentVersion: String,
            currentVersionCode: Int
        )

        fun hideForceUpdate()
    }

    /** Progress events for an in-app APK download, delivered on the UI thread. */
    interface UpdateDownloadListener {
        fun onProgress(bytesDownloaded: Long, totalBytes: Long)
        fun onVerifying()
        fun onInstalling()
        fun onFailed(message: String)
    }

    fun check(
        activity: Activity,
        onMaintenance: (String) -> Unit,
        blockHost: ForceUpdateHost? = null
    ) {
        Thread {
            try {
                val info = activity.packageManager.getPackageInfo(activity.packageName, 0)
                val url = URL(
                    ServerConfig.resolveBaseUrl(activity) + "check-update.php" +
                        "?version_code=${info.versionCode}&app_version=${info.versionName}"
                )
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                }
                val text = conn.inputStream.bufferedReader().readText()
                conn.disconnect()
                val json = JSONObject(text)

                val maintenance = json.optJSONObject("maintenance")
                if (maintenance != null && maintenance.optBoolean("enabled", false)) {
                    val msg = maintenance.optString("message", "ePlayHD is under maintenance.")
                    activity.runOnUiThread { onMaintenance(msg) }
                    return@Thread
                }
                if (!json.optBoolean("update_available", false)) {
                    // Panel reverted or already current: lift any block.
                    if (blockHost != null) {
                        activity.runOnUiThread { blockHost.hideForceUpdate() }
                    }
                    return@Thread
                }

                val force = json.optBoolean("force_update", false)
                val latest = json.optString("latest_version", "")
                val latestCode = json.optInt("latest_version_code", 0)
                val apkSize = json.optLong("apk_size_bytes", -1L)
                val apkUrl = json.optString("apk_url", "")
                val changelog = json.optString("changelog", "")
                if (apkUrl.isBlank()) return@Thread

                activity.runOnUiThread {
                    if (force && blockHost != null) {
                        blockHost.showForceUpdate(
                            apkUrl,
                            latest,
                            changelog,
                            latestCode,
                            apkSize,
                            info.versionName ?: "",
                            info.versionCode
                        )
                    } else {
                        val builder = AlertDialog.Builder(activity)
                            .setTitle(if (force) "Update required" else "New version $latest available")
                            .setMessage(
                                if (changelog.isNotBlank()) changelog
                                else "A new version of ePlayHD is available."
                            )
                            .setCancelable(!force)
                            .setPositiveButton("Update") { _, _ ->
                                downloadAndInstall(activity, apkUrl, latest, apkSize)
                            }
                        if (!force) {
                            builder.setNegativeButton("Later", null)
                        }
                        builder.show()
                    }
                }
            } catch (_: Exception) {
                // Never log the exception: its message can embed a URL.
                Log.w("EPlayHD", "update check failed")
            }
        }.start()
    }

    /**
     * Downloads the APK inside the app with visible progress, verifies
     * the file (size + archive versionCode newer than the installed
     * one), then opens the package installer. [listener] receives
     * progress on the UI thread; null keeps the old fire-and-forget
     * behaviour for the dialog path. No URL is ever logged.
     */
    fun downloadWithProgress(
        activity: Activity,
        apkUrl: String,
        version: String,
        expectedSizeBytes: Long,
        listener: UpdateDownloadListener?
    ) {
        val post = { run: () -> Unit ->
            try {
                activity.runOnUiThread(run)
            } catch (_: Exception) {
            }
        }
        Thread {
            var connection: HttpURLConnection? = null
            try {
                val installedCode =
                    activity.packageManager.getPackageInfo(activity.packageName, 0).versionCode
                val fileName = "eplayhd-$version.apk"
                val file = File(
                    activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                    fileName
                )
                if (file.exists()) file.delete()
                connection = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 15000
                    instanceFollowRedirects = true
                }
                if (connection.responseCode !in 200..299) {
                    throw IOException("bad response")
                }
                val total = connection.contentLengthLong.takeIf { it > 0 } ?: expectedSizeBytes
                var downloaded = 0L
                var lastPostedAt = 0L
                BufferedInputStream(connection.inputStream).use { input ->
                    FileOutputStream(file).use { output ->
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (listener != null && now - lastPostedAt >= 150) {
                                lastPostedAt = now
                                val done = downloaded
                                post { listener.onProgress(done, total) }
                            }
                        }
                        output.fd.sync()
                    }
                }
                if (listener != null) {
                    val done = downloaded
                    post { listener.onProgress(done, total) }
                }
                if (!file.exists() || file.length() <= 0L) {
                    throw IOException("empty file")
                }
                if (expectedSizeBytes > 0 && file.length() != expectedSizeBytes) {
                    throw IOException("incomplete file")
                }
                post { listener?.onVerifying() }
                val archive =
                    activity.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
                        ?: throw IOException("unreadable file")
                if (archive.versionCode <= installedCode) {
                    post {
                        listener?.onFailed(
                            "This update file is the same version as the installed app. " +
                                "Please try again later."
                        )
                    }
                    return@Thread
                }
                post { listener?.onInstalling() }
                val uri = FileProvider.getUriForFile(
                    activity, "${activity.packageName}.fileprovider", file
                )
                val install = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION
                }
                activity.startActivity(install)
            } catch (_: Exception) {
                post {
                    listener?.onFailed(
                        "Download failed. Check your connection and try again."
                    )
                }
            } finally {
                try {
                    connection?.disconnect()
                } catch (_: Exception) {
                }
            }
        }.start()
    }

    /**
     * Dialog-path download: same in-app download, no progress surface.
     * [onDownloadFailed] fires when the download does not complete
     * successfully or the installer cannot be started. Always invoked
     * on the UI thread when provided.
     */
    fun downloadAndInstall(
        activity: Activity,
        apkUrl: String,
        version: String,
        expectedSizeBytes: Long = -1L,
        onDownloadFailed: (() -> Unit)? = null
    ) {
        if (onDownloadFailed == null) {
            downloadWithProgress(activity, apkUrl, version, expectedSizeBytes, null)
            return
        }
        downloadWithProgress(
            activity,
            apkUrl,
            version,
            expectedSizeBytes,
            object : UpdateDownloadListener {
                override fun onProgress(bytesDownloaded: Long, totalBytes: Long) = Unit
                override fun onVerifying() = Unit
                override fun onInstalling() = Unit
                override fun onFailed(message: String) {
                    onDownloadFailed()
                }
            }
        )
    }
}
