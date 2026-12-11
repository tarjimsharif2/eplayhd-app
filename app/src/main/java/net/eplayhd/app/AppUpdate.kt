package net.eplayhd.app

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Environment
import android.util.Log
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks the resolved base URL (ServerConfig) + check-update.php on launch.
 * - maintenance: blocks the app with the admin's message.
 * - force_update: FULL-SCREEN blocking update screen (via ForceUpdateHost),
 *   Update downloads the APK and opens the installer (user grants "install
 *   unknown apps" once). Back is ignored while blocked, the drawer is
 *   locked, and returning from the installer without installing re-runs
 *   the check (MainActivity.onResume) and re-blocks. A failed download
 *   leaves the block up with a Retry button. Without a ForceUpdateHost
 *   (no caller uses one today) the old non-cancellable dialog is kept
 *   as a fallback.
 * - optional update: dialog with Later.
 * All check failures are silent: no update server must never block the
 * app, and the app always runs normally offline.
 */
object AppUpdate {

    /** Surface MainActivity provides for the full-screen forced-update block. */
    interface ForceUpdateHost {
        fun showForceUpdate(apkUrl: String, latestVersion: String, changelog: String)
        fun hideForceUpdate()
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
                val apkUrl = json.optString("apk_url", "")
                val changelog = json.optString("changelog", "")
                if (apkUrl.isBlank()) return@Thread

                activity.runOnUiThread {
                    if (force && blockHost != null) {
                        blockHost.showForceUpdate(apkUrl, latest, changelog)
                    } else {
                        val builder = AlertDialog.Builder(activity)
                            .setTitle(if (force) "Update required" else "New version $latest available")
                            .setMessage(
                                if (changelog.isNotBlank()) changelog
                                else "A new version of ePlayHD is available."
                            )
                            .setCancelable(!force)
                            .setPositiveButton("Update") { _, _ -> downloadAndInstall(activity, apkUrl, latest) }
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
     * Downloads the APK with DownloadManager and opens the installer on
     * success. [onDownloadFailed] (block-screen path only) fires when the
     * download does not complete successfully or the installer cannot be
     * started, so the caller can offer Retry while staying blocked. It is
     * always invoked on the UI thread. No URL is ever logged.
     */
    fun downloadAndInstall(
        activity: Activity,
        apkUrl: String,
        version: String,
        onDownloadFailed: (() -> Unit)? = null
    ) {
        try {
            val fileName = "eplayhd-$version.apk"
            val request = DownloadManager.Request(Uri.parse(apkUrl)).apply {
                setTitle("ePlayHD update")
                setDescription("Downloading version $version")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalFilesDir(activity, Environment.DIRECTORY_DOWNLOADS, fileName)
                setMimeType("application/vnd.android.package-archive")
            }
            val manager = activity.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val downloadId = manager.enqueue(request)

            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1) != downloadId) return
                    try { context.unregisterReceiver(this) } catch (_: Exception) { }
                    if (queryDownloadStatus(context, downloadId) != DownloadManager.STATUS_SUCCESSFUL) {
                        onDownloadFailed?.let { activity.runOnUiThread { it() } }
                        return
                    }
                    val file = File(activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), fileName)
                    if (!file.exists()) {
                        onDownloadFailed?.let { activity.runOnUiThread { it() } }
                        return
                    }
                    val uri = FileProvider.getUriForFile(
                        context, "${context.packageName}.fileprovider", file
                    )
                    val install = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION
                    }
                    context.startActivity(install)
                }
            }
            activity.registerReceiver(receiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE))
        } catch (_: Exception) {
            // Fallback: open the APK link in the browser. The block screen
            // still offers Retry when the user returns (onResume re-check).
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(apkUrl)))
            } catch (_: Exception) {
            }
            onDownloadFailed?.let { activity.runOnUiThread { it() } }
        }
    }

    private fun queryDownloadStatus(context: Context, downloadId: Long): Int {
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val cursor = manager.query(DownloadManager.Query().setFilterById(downloadId))
        cursor.use {
            if (it.moveToFirst()) {
                val column = it.getColumnIndex(DownloadManager.COLUMN_STATUS)
                if (column >= 0) return it.getInt(column)
            }
        }
        return DownloadManager.STATUS_FAILED
    }
}
