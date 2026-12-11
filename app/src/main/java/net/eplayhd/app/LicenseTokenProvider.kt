package net.eplayhd.app

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Short-lived license tokens for the protected ClearKey route.
 *
 * Flow: this install is already registered with the App Manager
 * (DeviceRegistration.register → register-device.php, upserted
 * into app_devices with a stable per-install device_id). The
 * license-token issuer on the same host verifies that device_id
 * and returns an HMAC-signed token that expires in minutes. The
 * token is forwarded to the license endpoint as a key-request
 * header; the license endpoint verifies the HMAC and serves the
 * ClearKey license. Key values never touch the app: they travel
 * only inside the license response, straight into MediaDrm.
 *
 * HARD RULES: the token lives ONLY in memory (this object's cache
 * — never SharedPreferences, never disk, never a log line). A
 * failed/expired fetch returns null and the playback attempt
 * proceeds without a credential, so the license endpoint refuses
 * it: fail closed, never fail open. No token or device value is
 * ever logged.
 */
object LicenseTokenProvider {

    private const val ISSUER_PATH = "license-token.php"
    private const val EXPIRY_SKEW_MS = 60_000L

    @Volatile
    private var cachedToken: String? = null

    @Volatile
    private var cachedExpiryMs: Long = 0L

    @Synchronized
    fun token(context: Context): String? {
        val now = System.currentTimeMillis()
        val held = cachedToken
        if (held != null && now + EXPIRY_SKEW_MS < cachedExpiryMs) return held
        cachedToken = null
        cachedExpiryMs = 0L
        val fetched = fetchToken(context) ?: return null
        cachedToken = fetched.first
        cachedExpiryMs = now + fetched.second * 1_000L
        return fetched.first
    }

    /** Clears the in-memory token (e.g. after a license 403). Never persisted anywhere. */
    @Synchronized
    fun invalidate() {
        cachedToken = null
        cachedExpiryMs = 0L
    }

    private fun fetchToken(context: Context): Pair<String, Long>? {
        return try {
            // Capture tools must never see the credential request.
            CaptureGuard.check(context)
            val body = JSONObject().apply {
                put("device_id", DeviceRegistration.deviceId(context))
            }
            val url = URL(ServerConfig.resolveBaseUrl(context) + ISSUER_PATH)
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json")
                connectTimeout = 8_000
                readTimeout = 8_000
                doOutput = true
            }
            try {
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                if (conn.responseCode !in 200..299) return null
                if (!Pinning.verify(conn)) return null
                val json = JSONObject(conn.inputStream.bufferedReader().readText())
                val token = json.optString("token", "")
                val expiresIn = json.optLong("expires_in", 0L)
                if (token.isBlank() || expiresIn <= 0L) return null
                Pair(token, expiresIn)
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }
}
