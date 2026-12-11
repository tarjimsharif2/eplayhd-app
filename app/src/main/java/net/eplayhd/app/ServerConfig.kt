package net.eplayhd.app

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * Single routing point for the feed / App Manager base URLs.
 *
 * The built-in defaults are Api.BASE_URL / Api.FEED_URL. The feed
 * host can additionally be switched from the App Manager panel
 * alone — never from a hosted config file, never from a file edit: the panel's
 * "Canonical feed link" value is served to the app as chrome.php's
 * top-level "feed_url", and once the candidate host proves it
 * serves the feed, the app caches it and uses it from the next
 * launch. Clearing the panel value stops future switches; it does
 * not move apps back (set the old host explicitly to roll back).
 *
 * The switch takes effect on the NEXT launch: the cached override
 * is read at startup, and mid-session URL switching is never
 * attempted. An app only learns a new host while the OLD host
 * still serves chrome.php, so the old host (plus a redirect) must
 * stay up until installs migrate.
 *
 * Every request URL built from these resolvers is byte-identical
 * to the pre-existing behaviour while no override is cached.
 */
object ServerConfig {

    private const val KEY_CANONICAL_FEED_URL = "server_config_canonical_feed_url"
    private const val FEED_TAIL = "api/feed/"
    private const val APP_TAIL = "api/app/"

    /** Base URL for Api.BASE_URL consumers (register-device, update check). */
    fun resolveBaseUrl(context: Context): String {
        val cached = cachedOverride(context) ?: return Api.BASE_URL
        return cached.dropLast(FEED_TAIL.length) + APP_TAIL
    }

    /** Feed base URL, for Api.FEED_URL consumers (home/list/detail feeds). */
    fun resolveFeedUrl(context: Context): String {
        return cachedOverride(context) ?: Api.FEED_URL
    }

    /** Cached override when present and valid; invalid values are discarded. */
    private fun cachedOverride(context: Context): String? {
        val prefs = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        val stored = prefs.getString(KEY_CANONICAL_FEED_URL, null) ?: return null
        if (!isValidCanonicalFeedUrl(stored)) {
            prefs.edit().remove(KEY_CANONICAL_FEED_URL).apply()
            return null
        }
        return stored
    }

    /**
     * Canonical feed-URL shape: https:// + non-empty host, path
     * exactly "/api/feed/", no query/fragment/userinfo, no
     * whitespace. A bare domain is never auto-completed.
     */
    fun isValidCanonicalFeedUrl(value: String): Boolean {
        if (value.isEmpty() || value.any { it.isWhitespace() }) return false
        val uri = runCatching { URI(value) }.getOrNull() ?: return false
        if (uri.scheme?.lowercase() != "https") return false
        if (uri.host.isNullOrEmpty()) return false
        if (uri.userInfo != null || uri.query != null || uri.fragment != null) return false
        if (uri.path != "/api/feed/") return false
        return true
    }

    /** Pure probe verdict, kept separate so it can be tested without Android. */
    internal fun probeAccepts(httpCode: Int, body: String): Boolean {
        if (httpCode !in 200..299) return false
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return false
        return json.optJSONObject("app_info") != null
    }

    /**
     * Considers a candidate canonical feed URL from chrome.php's
     * "feed_url". Invalid, blank, or already-current values are a
     * no-op. Otherwise the candidate is PROBED on a background
     * thread before being trusted: the candidate host must return
     * HTTP 200 + JSON containing an "app_info" key from chrome.php.
     * On probe success the candidate is cached (takes effect next
     * launch); on any failure this is a silent no-op — never a
     * crash, never a message, never a logged URL. When CaptureGuard
     * reports a VPN/proxy/capture tool active, the probe is skipped
     * entirely, like every other feed fetch.
     */
    fun applyCanonicalFeedUrl(candidate: String?, context: Context) {
        val trimmed = candidate?.trim() ?: return
        if (trimmed.isEmpty() || !isValidCanonicalFeedUrl(trimmed)) return
        if (trimmed == resolveFeedUrl(context)) return
        Thread { probeAndCache(trimmed, context) }.start()
    }

    // captureActive is injectable for tests; production always passes
    // the real CaptureGuard verdict via the default argument.
    internal fun probeAndCache(
        candidate: String,
        context: Context,
        captureActive: Boolean = CaptureGuard.isCaptureActive(context)
    ) {
        try {
            if (captureActive) return
            val url = URL(candidate + "chrome.php")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5_000
                readTimeout = 5_000
                setRequestProperty("User-Agent", StreamResolver.DESKTOP_USER_AGENT)
            }
            try {
                val code = conn.responseCode
                val body = conn.inputStream.bufferedReader().readText()
                if (!probeAccepts(code, body)) return
            } finally {
                conn.disconnect()
            }
            context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_CANONICAL_FEED_URL, candidate).apply()
        } catch (_: Exception) {
            // Never log the failure detail: it can embed a URL.
            Log.w("EPlayHD", "canonical feed probe failed")
        }
    }
}
