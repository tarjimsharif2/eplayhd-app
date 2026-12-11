package net.eplayhd.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Native Channels / Tournaments / TV Mode lists (Stitch rebuild):
 * GET channels.php / tournaments.php on the same feed API as the
 * home feed. Parsed with org.json only, every field read with opt*
 * helpers, exactly like HomeFeed. Field shapes mirror
 * ~/workspace/eplayhd-myadmin/api/feed/channels.php and
 * tournaments.php.
 *
 * What the endpoints do NOT provide (do not invent in the UI):
 * channels.php has no per-channel live flag, no HD flag and no
 * current-programme text — only name/slug/logo/description/web_url.
 * tournaments.php has has_live, sport and season.
 */

data class ListChannel(
    val id: String,
    val name: String,
    val slug: String?,
    val logoUrl: String?,
    val logoBackgroundColor: String?,
    val description: String,
    val webUrl: String
) {
    val initials: String get() = HomeFeed.initialsOf(name)
}

data class ListTournament(
    val id: String,
    val name: String,
    val slug: String?,
    val logoUrl: String?,
    val logoBackgroundColor: String?,
    val sport: String,
    val season: String?,
    val hasLive: Boolean,
    val webUrl: String
) {
    val initials: String get() = HomeFeed.initialsOf(name)
}

object ListFeed {

    private fun str(obj: JSONObject, name: String): String? {
        val v = obj.opt(name) ?: return null
        if (v === JSONObject.NULL) return null
        val s = v.toString()
        return if (s.isBlank()) null else s
    }

    private fun strOrEmpty(obj: JSONObject, name: String): String = str(obj, name) ?: ""

    private fun bool(obj: JSONObject, name: String, default: Boolean = false): Boolean {
        val v = obj.opt(name) ?: return default
        return when (v) {
            is Boolean -> v
            is Number -> v.toInt() != 0
            is String -> v == "1" || v.equals("true", ignoreCase = true)
            else -> default
        }
    }

    private fun arr(obj: JSONObject, name: String): JSONArray = obj.optJSONArray(name) ?: JSONArray()

    private fun fetchJson(context: Context, endpoint: String): JSONObject {
        // Capture tools must never see the feed request.
        CaptureGuard.check(context)
        val url = URL(ServerConfig.resolveFeedUrl(context) + endpoint)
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
            return json
        } finally {
            conn.disconnect()
        }
    }

    /** Fetches on a background thread; [callback] runs on the main thread. */
    fun fetchChannels(context: Context, callback: (Result<List<ListChannel>>) -> Unit) {
        Thread {
            val result = runCatching {
                val json = fetchJson(context, "channels.php")
                val out = mutableListOf<ListChannel>()
                for (i in 0 until arr(json, "channels").length()) {
                    val c = arr(json, "channels").optJSONObject(i) ?: continue
                    out.add(
                        ListChannel(
                            id = strOrEmpty(c, "id"),
                            name = strOrEmpty(c, "name"),
                            slug = str(c, "slug"),
                            logoUrl = str(c, "logo_url"),
                            logoBackgroundColor = str(c, "logo_background_color"),
                            description = strOrEmpty(c, "description"),
                            webUrl = strOrEmpty(c, "web_url")
                        )
                    )
                }
                out
            }
            if (result.isFailure) {
                // Never log the failure detail: it can embed a URL.
                Log.w("EPlayHD", "channels feed failed")
            }
            Handler(Looper.getMainLooper()).post { callback(result) }
        }.start()
    }

    /** Fetches on a background thread; [callback] runs on the main thread. */
    fun fetchTournaments(context: Context, callback: (Result<List<ListTournament>>) -> Unit) {
        Thread {
            val result = runCatching {
                val json = fetchJson(context, "tournaments.php")
                val out = mutableListOf<ListTournament>()
                for (i in 0 until arr(json, "tournaments").length()) {
                    val t = arr(json, "tournaments").optJSONObject(i) ?: continue
                    out.add(
                        ListTournament(
                            id = strOrEmpty(t, "id"),
                            name = strOrEmpty(t, "name"),
                            slug = str(t, "slug"),
                            logoUrl = str(t, "logo_url"),
                            logoBackgroundColor = str(t, "logo_background_color"),
                            sport = strOrEmpty(t, "sport"),
                            season = str(t, "season"),
                            hasLive = bool(t, "has_live"),
                            webUrl = strOrEmpty(t, "web_url")
                        )
                    )
                }
                out
            }
            if (result.isFailure) {
                // Never log the failure detail: it can embed a URL.
                Log.w("EPlayHD", "tournaments feed failed")
            }
            Handler(Looper.getMainLooper()).post { callback(result) }
        }.start()
    }
}
