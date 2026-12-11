package net.eplayhd.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Base URL for the app's own API (device registration, update
 * checks). This lives on my.eplayhd.net, NOT on eplayhd.net: the
 * endpoints were deployed there and eplayhd.net must not be touched.
 * The WebView itself still loads https://eplayhd.net/.
 * BASE_URL / FEED_URL below are the built-in defaults; ServerConfig
 * is the single routing point for these URLs.
 */
object Api {
    const val BASE_URL = "https://my.eplayhd.net/api/app/"

    /** Read-only home feed (banners, matches, events, previews). */
    const val FEED_URL = "https://my.eplayhd.net/api/feed/"
}

/**
 * Join-Us links the admin sets in App Manager (App info card).
 * Every link is optional; empty links are omitted by the feed.
 */
data class JoinLinks(
    val telegram: String = "",
    val whatsapp: String = "",
    val facebook: String = "",
    val youtube: String = ""
) {
    /** Label + URL pairs for the links that are set, in panel order. */
    fun entries(): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        if (telegram.isNotBlank()) out.add("Telegram" to telegram)
        if (whatsapp.isNotBlank()) out.add("WhatsApp" to whatsapp)
        if (facebook.isNotBlank()) out.add("Facebook" to facebook)
        if (youtube.isNotBlank()) out.add("YouTube" to youtube)
        return out
    }

    val isEmpty: Boolean get() = entries().isEmpty()
}

/**
 * App info from the feed (chrome.php "app_info", fed by the App
 * Manager App info card). All values are admin-set display strings:
 * nothing here is ever hardcoded in the app. Empty means "not set"
 * — the drawer hides the matching item.
 */
data class AppInfo(
    val contactEmail: String = "",
    val copyrightText: String = "",
    val noticeEnabled: Boolean = false,
    val noticeTitle: String = "",
    val noticeText: String = "",
    val joinLinks: JoinLinks = JoinLinks()
) {
    /** A notice shows only when the admin enabled it AND wrote text. */
    val showNotice: Boolean get() = noticeEnabled && noticeText.isNotBlank()

    companion object {
        val EMPTY = AppInfo()
    }
}

/**
 * Fetches chrome.php's app_info (same guarded fetch path as the
 * home feed, so VPN/capture blocking behaves identically) and
 * caches the values in the app's SharedPreferences. On any fetch
 * failure, or when app_info is missing, the last cached values are
 * kept; on first run with no cache the defaults are all empty.
 * Parsing is per-field null-safe: a malformed or partial app_info
 * degrades to defaults instead of crashing. A top-level "feed_url"
 * in the same response is handed to ServerConfig, which probes
 * the candidate host before trusting it (panel-driven host switch;
 * takes effect on the next launch).
 */
object AppInfoStore {

    private const val KEY_EMAIL = "appinfo_contact_email"
    private const val KEY_COPYRIGHT = "appinfo_copyright_text"
    private const val KEY_NOTICE_ENABLED = "appinfo_notice_enabled"
    private const val KEY_NOTICE_TITLE = "appinfo_notice_title"
    private const val KEY_NOTICE_TEXT = "appinfo_notice_text"
    private const val KEY_JOIN_TELEGRAM = "appinfo_join_telegram"
    private const val KEY_JOIN_WHATSAPP = "appinfo_join_whatsapp"
    private const val KEY_JOIN_FACEBOOK = "appinfo_join_facebook"
    private const val KEY_JOIN_YOUTUBE = "appinfo_join_youtube"

    fun load(context: Context): AppInfo {
        val prefs = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        return AppInfo(
            contactEmail = prefs.getString(KEY_EMAIL, "") ?: "",
            copyrightText = prefs.getString(KEY_COPYRIGHT, "") ?: "",
            noticeEnabled = prefs.getBoolean(KEY_NOTICE_ENABLED, false),
            noticeTitle = prefs.getString(KEY_NOTICE_TITLE, "") ?: "",
            noticeText = prefs.getString(KEY_NOTICE_TEXT, "") ?: "",
            joinLinks = JoinLinks(
                telegram = prefs.getString(KEY_JOIN_TELEGRAM, "") ?: "",
                whatsapp = prefs.getString(KEY_JOIN_WHATSAPP, "") ?: "",
                facebook = prefs.getString(KEY_JOIN_FACEBOOK, "") ?: "",
                youtube = prefs.getString(KEY_JOIN_YOUTUBE, "") ?: ""
            )
        )
    }

    private fun save(context: Context, info: AppInfo) {
        context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_EMAIL, info.contactEmail)
            .putString(KEY_COPYRIGHT, info.copyrightText)
            .putBoolean(KEY_NOTICE_ENABLED, info.noticeEnabled)
            .putString(KEY_NOTICE_TITLE, info.noticeTitle)
            .putString(KEY_NOTICE_TEXT, info.noticeText)
            .putString(KEY_JOIN_TELEGRAM, info.joinLinks.telegram)
            .putString(KEY_JOIN_WHATSAPP, info.joinLinks.whatsapp)
            .putString(KEY_JOIN_FACEBOOK, info.joinLinks.facebook)
            .putString(KEY_JOIN_YOUTUBE, info.joinLinks.youtube)
            .apply()
    }

    /** Fetches on a background thread; [callback] runs on the main thread. */
    fun fetch(context: Context, callback: (AppInfo) -> Unit) {
        Thread {
            val fetched = runCatching { fetchSync(context) }.getOrNull()
            if (fetched != null) {
                save(context, fetched)
            } else {
                // Never log the failure detail: it can embed a URL.
                Log.w("EPlayHD", "app info fetch failed")
            }
            val result = fetched ?: load(context)
            Handler(Looper.getMainLooper()).post { callback(result) }
        }.start()
    }

    private fun fetchSync(context: Context): AppInfo {
        // Capture tools must never see the feed request.
        CaptureGuard.check(context)
        val url = URL(ServerConfig.resolveFeedUrl(context) + "chrome.php")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 10_000
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("Feed HTTP $code")
            val text = conn.inputStream.bufferedReader().readText()
            val json = JSONObject(text)
            if (!json.optBoolean("success", false)) {
                throw IllegalStateException(json.optString("error", "Feed unavailable"))
            }
            val infoObj = json.optJSONObject("app_info")
                ?: throw IllegalStateException("app_info missing")
            // Panel-driven feed-host switch: probe-then-trust, on a
            // background thread, effective from the next launch.
            ServerConfig.applyCanonicalFeedUrl(json.optString("feed_url", ""), context)
            return parse(infoObj)
        } finally {
            conn.disconnect()
        }
    }

    private fun parse(obj: JSONObject): AppInfo {
        val linksObj = obj.optJSONObject("join_links")
        return AppInfo(
            contactEmail = strOrEmpty(obj, "contact_email"),
            copyrightText = strOrEmpty(obj, "copyright_text"),
            noticeEnabled = bool(obj, "notice_enabled"),
            noticeTitle = strOrEmpty(obj, "notice_title"),
            noticeText = strOrEmpty(obj, "notice_text"),
            joinLinks = JoinLinks(
                telegram = if (linksObj != null) strOrEmpty(linksObj, "telegram") else "",
                whatsapp = if (linksObj != null) strOrEmpty(linksObj, "whatsapp") else "",
                facebook = if (linksObj != null) strOrEmpty(linksObj, "facebook") else "",
                youtube = if (linksObj != null) strOrEmpty(linksObj, "youtube") else ""
            )
        )
    }

    private fun strOrEmpty(obj: JSONObject, name: String): String {
        val v = obj.opt(name) ?: return ""
        if (v === JSONObject.NULL) return ""
        val s = v.toString()
        return if (s.isBlank()) "" else s
    }

    private fun bool(obj: JSONObject, name: String, default: Boolean = false): Boolean {
        val v = obj.opt(name) ?: return default
        return when (v) {
            is Boolean -> v
            is Number -> v.toInt() != 0
            is String -> v == "1" || v.equals("true", ignoreCase = true)
            else -> default
        }
    }
}
