package net.eplayhd.app

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

object DeviceRegistration {
    private const val PREFS = "eplayhd_device"
    private const val KEY_DEVICE_ID = "device_id"

    /**
     * Stable per-device identity: the SHA-256 hex of
     * "eplayhd-device:" + Settings.Secure.ANDROID_ID. The raw
     * ANDROID_ID is never sent or stored — only its hash. It is
     * recomputed on every call and written under the same prefs
     * file/key as before, unconditionally replacing any old random
     * UUID, so every reinstall on the same device converges on the
     * same id and the panel stops counting one phone as many
     * devices. ANDROID_ID is scoped per signing key, so the
     * one-time stable-signing switch may change the id once more;
     * after that it is stable. Falls back to the stored random UUID
     * only when ANDROID_ID is null/blank (or derivation fails).
     */
    fun deviceId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val derived = derivedDeviceId(context)
        if (derived != null) {
            if (prefs.getString(KEY_DEVICE_ID, null) != derived) {
                prefs.edit().putString(KEY_DEVICE_ID, derived).apply()
            }
            return derived
        }
        val stored = prefs.getString(KEY_DEVICE_ID, null)
        if (!stored.isNullOrBlank()) return stored
        val id = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_DEVICE_ID, id).apply()
        return id
    }

    private fun derivedDeviceId(context: Context): String? {
        return try {
            val androidId = Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ANDROID_ID
            )
            if (androidId.isNullOrBlank()) return null
            val digest = MessageDigest.getInstance("SHA-256")
            val hash = digest.digest(("eplayhd-device:$androidId").toByteArray(Charsets.UTF_8))
            hash.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        } catch (_: Exception) {
            null
        }
    }

    /** Register / refresh this install on the server. Safe to call often; server upserts. */
    fun register(context: Context, fcmToken: String?) {
        Thread {
            try {
                val info = context.packageManager.getPackageInfo(context.packageName, 0)
                val body = JSONObject().apply {
                    put("device_id", deviceId(context))
                    put("fcm_token", fcmToken ?: JSONObject.NULL)
                    put("brand", Build.BRAND)
                    put("model", Build.MODEL)
                    put("manufacturer", Build.MANUFACTURER)
                    put("android_version", Build.VERSION.RELEASE)
                    put("sdk_int", Build.VERSION.SDK_INT)
                    put("app_version", info.versionName)
                    put("app_version_code", info.versionCode)
                    put("locale", Locale.getDefault().toLanguageTag())
                    put("timezone", TimeZone.getDefault().id)
                }
                val url = URL(ServerConfig.resolveBaseUrl(context) + "register-device.php")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json")
                    connectTimeout = 8000
                    readTimeout = 8000
                    doOutput = true
                }
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code !in 200..299) Log.w("EPlayHD", "device register HTTP $code")
                conn.disconnect()
            } catch (_: Exception) {
                // Never log the exception: its message can embed a URL.
                Log.w("EPlayHD", "device register failed")
            }
        }.start()
    }
}
