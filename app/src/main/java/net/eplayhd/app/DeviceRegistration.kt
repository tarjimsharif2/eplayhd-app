package net.eplayhd.app

import android.content.Context
import android.os.Build
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

object DeviceRegistration {
    private const val PREFS = "eplayhd_device"
    private const val KEY_DEVICE_ID = "device_id"

    fun deviceId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var id = prefs.getString(KEY_DEVICE_ID, null)
        if (id.isNullOrBlank()) {
            id = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_DEVICE_ID, id).apply()
        }
        return id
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
