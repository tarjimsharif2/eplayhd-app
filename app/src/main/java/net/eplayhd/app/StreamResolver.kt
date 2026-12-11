package net.eplayhd.app

import java.util.Base64

/**
 * Direct-only stream resolution for the native player (v1.0.7).
 *
 * HARD RULE: playback must put NO load on eplayhd.net. The app plays
 * DIRECT URLs only, with the non-secret header values the feed's
 * 'direct' field carries (Referer / Origin / User-Agent). Proxy
 * playback URLs from the feed are NEVER used here — they exist only
 * for the website/WebView player. Cookie values and DRM key material
 * never reach the app: rows carrying them get direct == null and are
 * skipped natively (the website player is the fallback).
 *
 * This file is pure Kotlin (stdlib + java.util.Base64 only): no
 * Android framework calls, so the attempt-order logic can be reasoned
 * about without a device.
 */

data class DirectInfo(
    val url: String,
    /** Feed keys: "referer" / "origin" / "user_agent" — never cookies. */
    val headers: Map<String, String>
)

data class FeedServerInfo(
    val id: String,
    val name: String,
    val serverType: String,
    val direct: DirectInfo?,
    val drmPresent: Boolean
)

/**
 * One ClearKey (kid, key) pair read from a JSON entry, memory-only.
 * The byte arrays are the raw 16-byte values; they are never
 * logged, persisted, or written anywhere — they travel only into
 * MediaDrm via the local DRM callback, and die with the playback
 * attempt that carries them.
 */
data class JsonClearKey(val kid: ByteArray, val key: ByteArray)

data class PlaybackAttempt(
    val url: String,
    val headers: Map<String, String>,
    val mimeType: String?,
    val label: String,
    /**
     * ClearKey pairs carried by the JSON entry itself
     * (memory-only), or empty when the entry carries no usable
     * pair. Present only when the entry's key material validated
     * (16-byte hex kid + key); the pairs go only into MediaDrm
     * via the local callback, never to a network license call.
     */
    val jsonClearKeys: List<JsonClearKey> = emptyList(),
    /**
     * Protected ClearKey license endpoint for this attempt, or null
     * for unencrypted attempts. Set ONLY when the JSON entry
     * carries ClearKey metadata (type + key id) with NO key
     * material — key values never enter the app; the license
     * response goes straight into MediaDrm.
     */
    val drmLicenseUrl: String? = null,
    /** Short-lived license token, memory-only, or null when unavailable. */
    val drmToken: String? = null
)

object StreamResolver {

    /** User-proven Referer for fawnews-family streams (Sharif, 5 Dec 2026). */
    const val FAWNEWS_REFERER = "http://www.fawanews.sc"

    /** Desktop browser User-Agent for fetching iframe pages directly. */
    const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    /**
     * Browser-like User-Agent for playback attempts (v1.2.2). PROVEN
     * 10 Dec 2026 by curl: the fawnews-family origin returns 403
     * unless the request carries BOTH Referer http://www.fawanews.sc
     * AND a browser-like User-Agent — this exact UA + Referer
     * returned HTTP 200. Non-browser UAs (e.g. "ePlayHD-App/...",
     * ExoPlayer's default) are gated out, so a browser UA default is
     * required; a feed-supplied user_agent still wins.
     */
    const val PLAYBACK_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    const val MIME_M3U8 = "application/x-mpegURL"
    const val MIME_MPD = "application/dash+xml"

    // NOTE: raw string, so \s is a single backslash in the pattern.
    // The scheme allows JSON-escaped slashes (https:\/\/...) exactly
    // like the website proxy's pattern; unescapeUrl() normalises them.
    private val QUOTED_STREAM_URL = Regex(
        """["'](https?:\\?/\\?/[^"'\s]*\.(?:m3u8|mpd)(?:[^"'\s]*)?)["']"""
    )
    private val ATOB_CALL = Regex(
        """atob\s*\(\s*["']([A-Za-z0-9+/=]+)["']\s*\)"""
    )

    /** A server can play natively only with a direct URL and no DRM. */
    fun isNativeCapable(server: FeedServerInfo): Boolean =
        !server.drmPresent && server.direct != null && server.direct.url.isNotBlank()

    /** True for iframe-type servers: their page must be fetched + parsed. */
    fun needsPageFetch(server: FeedServerInfo): Boolean =
        isNativeCapable(server) && server.serverType != "m3u8"

    /**
     * Attempts for an 'm3u8' server: exactly one — the direct URL with
     * the feed's headers. Empty for every other shape (the caller
     * resolves those from the fetched page instead).
     */
    fun directAttempts(server: FeedServerInfo): List<PlaybackAttempt> {
        if (!isNativeCapable(server) || server.serverType != "m3u8") return emptyList()
        val direct = server.direct!!
        return listOf(
            PlaybackAttempt(
                url = direct.url,
                headers = headersFor(direct, direct.url, direct.url),
                mimeType = mimeTypeFor(direct.url),
                label = "Direct"
            )
        )
    }

    /**
     * Attempts for URLs extracted from a directly-fetched iframe page,
     * in extraction order. Each plays directly with the feed's headers
     * (plus the fawnews Referer fallback when applicable).
     */
    fun attemptsForExtracted(
        server: FeedServerInfo,
        pageUrl: String,
        extractedUrls: List<String>
    ): List<PlaybackAttempt> {
        if (!isNativeCapable(server)) return emptyList()
        val direct = server.direct!!
        val seen = LinkedHashSet<String>()
        val attempts = ArrayList<PlaybackAttempt>()
        for (url in extractedUrls) {
            if (!seen.add(url)) continue
            attempts.add(
                PlaybackAttempt(
                    url = url,
                    headers = headersFor(direct, pageUrl, url),
                    mimeType = mimeTypeFor(url),
                    label = "Extracted"
                )
            )
            if (attempts.size >= 4) break
        }
        return attempts
    }

    /**
     * Header map for one playback attempt. Feed keys become real HTTP
     * header names. A User-Agent from the feed wins; when absent, the
     * browser-like PLAYBACK_USER_AGENT default applies — gated
     * origins 403 non-browser UAs, so sending no UA (ExoPlayer's
     * default) breaks playback. Fawnews fallback: when the feed gave
     * no Referer and the played URL or its source page is
     * fawnews-family (fawanews.sc / cricfoots.com), send the
     * user-proven Referer. Cookies are never read, never sent.
     */
    fun headersFor(direct: DirectInfo, pageUrl: String, playUrl: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        direct.headers["referer"]?.takeIf { it.isNotBlank() }?.let { out["Referer"] = it }
        direct.headers["origin"]?.takeIf { it.isNotBlank() }?.let { out["Origin"] = it }
        direct.headers["user_agent"]?.takeIf { it.isNotBlank() }?.let { out["User-Agent"] = it }
        if (!out.containsKey("User-Agent")) {
            out["User-Agent"] = PLAYBACK_USER_AGENT
        }
        if (!out.containsKey("Referer") &&
            (isFawnewsFamily(pageUrl) || isFawnewsFamily(playUrl))
        ) {
            out["Referer"] = FAWNEWS_REFERER
        }
        return out
    }

    fun isFawnewsFamily(url: String): Boolean {
        val host = try {
            java.net.URL(url).host.lowercase()
        } catch (_: Exception) {
            url.lowercase()
        }
        return host.contains("fawanews") || host.contains("cricfoots")
    }

    fun mimeTypeFor(url: String): String? {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            path.endsWith(".m3u8") -> MIME_M3U8
            path.endsWith(".mpd") -> MIME_MPD
            else -> null
        }
    }

    /**
     * Slug helper mirroring the cricfoots page's own createSlug JS
     * (verified from the saved page HTML): lowercase, every run of
     * [^a-z0-9] becomes '-', leading/trailing '-' trimmed. Empty
     * input yields "".
     */
    fun createSlug(text: String): String =
        text.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')

    /** Match slug exactly as the page derives it: createSlug(home + "-vs-" + away). */
    fun matchSlugFor(homeTeam: String, awayTeam: String): String =
        createSlug(
            homeTeam.ifEmpty { "unknown" } + "-vs-" + awayTeam.ifEmpty { "unknown" }
        )

    /** Base slug for one JSON server entry: createSlug(name || title), or "server". */
    fun serverBaseSlug(name: String, title: String): String =
        createSlug(name.ifEmpty { title }.ifEmpty { "server" }).ifEmpty { "server" }

    /**
     * Server-slug dedupe mirroring the page's getServerSlugs: the
     * first use of a base slug keeps it; later duplicates get
     * "-2", "-3", ... in encounter order.
     */
    fun uniqueServerSlug(baseSlug: String, usedSlugs: MutableSet<String>): String {
        if (usedSlugs.add(baseSlug)) return baseSlug
        var n = 2
        while (true) {
            val candidate = "$baseSlug-$n"
            if (usedSlugs.add(candidate)) return candidate
            n++
        }
    }

    /** True only for cricfoots.com hosts (apex or any subdomain). */
    fun isCricfootsHost(pageUrl: String): Boolean {
        val host = try {
            java.net.URL(pageUrl).host.lowercase()
        } catch (_: Exception) {
            return false
        }
        return host == "cricfoots.com" || host.endsWith(".cricfoots.com")
    }

    /**
     * Same-origin JSON-data endpoint for a cricfoots page URL
     * (scheme + host [+ port] + "/api.php?action=matches"), or null
     * for any other host / unparseable URL. The page's own player
     * loads the real stream from this JSON.
     */
    fun cricfootsJsonUrl(pageUrl: String): String? {
        if (!isCricfootsHost(pageUrl)) return null
        return try {
            val url = java.net.URL(pageUrl)
            val port = if (url.port != -1) ":${url.port}" else ""
            "${url.protocol}://${url.host}$port/api.php?action=matches"
        } catch (_: Exception) {
            null
        }
    }

    /** True only for foot.eplayhd.net hosts (apex or any subdomain). */
    fun isFootHost(pageUrl: String): Boolean {
        val host = try {
            java.net.URL(pageUrl).host.lowercase()
        } catch (_: Exception) {
            return false
        }
        return host == "foot.eplayhd.net" || host.endsWith(".foot.eplayhd.net")
    }

    /** True only for bok.eplayhd.net hosts (apex or any subdomain). */
    fun isBokulHost(pageUrl: String): Boolean {
        val host = try {
            java.net.URL(pageUrl).host.lowercase()
        } catch (_: Exception) {
            return false
        }
        return host == "bok.eplayhd.net" || host.endsWith(".bok.eplayhd.net")
    }

    /**
     * Same-origin flat matches JSON for foot/bokul player pages
     * (scheme + host [+ port] + "/match.json"), or null for any
     * other host / unparseable URL. Both hosts publish a flat
     * "matches" array whose entries carry playerUrl + streamUrl +
     * headers, the same data the page's own player reads.
     */
    fun flatMatchJsonUrl(pageUrl: String): String? {
        if (!isFootHost(pageUrl) && !isBokulHost(pageUrl)) return null
        return try {
            val url = java.net.URL(pageUrl)
            val port = if (url.port != -1) ":${url.port}" else ""
            "${url.protocol}://${url.host}$port/match.json"
        } catch (_: Exception) {
            null
        }
    }

    /**
     * (match, server) query-param keys for a flat-JSON player URL:
     * foot uses ?match= & ?server=, bokul uses ?m= & ?s=. Null
     * for any other host.
     */
    fun flatMatchKeys(pageUrl: String): Pair<String, String>? {
        return when {
            isFootHost(pageUrl) -> Pair("match", "server")
            isBokulHost(pageUrl) -> Pair("m", "s")
            else -> null
        }
    }

    /** Path of the private ClearKey license endpoint, next to each host's match.json. */
    const val LICENSE_PATH = "/license.php"

    /** License host when the page URL names no known source host. */
    const val LICENSE_DEFAULT_HOST = "foot.eplayhd.net"

    /**
     * License URL for a ClearKey attempt, or null when the entry
     * cannot be identified server-side. The endpoint lives next
     * to the JSON the entry came from (same host as the page URL
     * for foot/bokul; the default host for cricfoots). Query
     * params name the source + entry (slugs, never secrets) so
     * the endpoint can look the keys up server-side. The caller
     * must have verified the entry carries metadata only — this
     * helper never inspects key material.
     */
    fun drmLicenseUrlFor(pageUrl: String): String? {
        val keys = flatMatchKeys(pageUrl)
        val params = queryParamsOf(pageUrl)
        val (hostKey, matchSlug, serverSlug) = when {
            keys != null -> {
                val match = params[keys.first]?.takeIf { it.isNotEmpty() } ?: return null
                val server = params[keys.second]?.takeIf { it.isNotEmpty() } ?: return null
                val host = when {
                    isFootHost(pageUrl) -> "foot"
                    isBokulHost(pageUrl) -> "bokul"
                    else -> return null
                }
                Triple(host, match, server)
            }
            isCricfootsHost(pageUrl) -> {
                val (match, server) = matchAndServerSlugs(pageUrl) ?: return null
                Triple("cricfoots", match, server)
            }
            else -> return null
        }
        // Foot/bokul license endpoints live next to their own
        // match.json; cricfoots entries use the default host.
        val host = if (isFootHost(pageUrl) || isBokulHost(pageUrl)) {
            try {
                java.net.URL(pageUrl).host
            } catch (_: Exception) {
                LICENSE_DEFAULT_HOST
            }.takeIf { it.isNotBlank() } ?: LICENSE_DEFAULT_HOST
        } else {
            LICENSE_DEFAULT_HOST
        }
        val enc = { value: String ->
            java.net.URLEncoder.encode(value, "UTF-8")
        }
        return "https://$host$LICENSE_PATH?host=${enc(hostKey)}" +
            "&match=${enc(matchSlug)}&server=${enc(serverSlug)}"
    }

    /**
     * Decoded query params of a URL (first occurrence wins), or an
     * empty map for an unparseable URL / absent query. Used by the
     * flat-JSON match fallback; the cricfoots slug path keeps its
     * own parsing unchanged.
     */
    fun queryParamsOf(rawUrl: String): Map<String, String> {
        val url = try {
            java.net.URL(rawUrl)
        } catch (_: Exception) {
            return emptyMap()
        }
        val params = LinkedHashMap<String, String>()
        val query = url.query
        if (query.isNullOrEmpty()) return params
        for (part in query.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            val rawKey = if (eq >= 0) part.substring(0, eq) else part
            val rawValue = if (eq >= 0) part.substring(eq + 1) else ""
            val key = decodeUrlComponent(rawKey)
            if (key.isNotEmpty() && !params.containsKey(key)) {
                params[key] = decodeUrlComponent(rawValue)
            }
        }
        return params
    }

    /**
     * (matchSlug, serverSlug) for a cricfoots page URL, mirroring
     * the page script: ?match= & ?server= query params when present,
     * else the last two non-empty path segments (pretty URLs). A
     * present param is kept; only a missing one falls back to the
     * path. Null when neither source yields both slugs.
     */
    fun matchAndServerSlugs(pageUrl: String): Pair<String, String>? {
        val url = try {
            java.net.URL(pageUrl)
        } catch (_: Exception) {
            return null
        }
        val queryParams = LinkedHashMap<String, String>()
        val query = url.query
        if (!query.isNullOrEmpty()) {
            for (part in query.split('&')) {
                if (part.isEmpty()) continue
                val eq = part.indexOf('=')
                val rawKey = if (eq >= 0) part.substring(0, eq) else part
                val rawValue = if (eq >= 0) part.substring(eq + 1) else ""
                val key = decodeUrlComponent(rawKey)
                if (key.isNotEmpty() && !queryParams.containsKey(key)) {
                    queryParams[key] = decodeUrlComponent(rawValue)
                }
            }
        }
        val segments = url.path.split('/').filter { it.isNotEmpty() }.map { decodeUrlComponent(it) }
        val matchSlug = queryParams["match"]?.takeIf { it.isNotEmpty() }
            ?: segments.getOrNull(segments.size - 2)?.takeIf { it.isNotEmpty() }
            ?: return null
        val serverSlug = queryParams["server"]?.takeIf { it.isNotEmpty() }
            ?: segments.lastOrNull()?.takeIf { it.isNotEmpty() }
            ?: return null
        return Pair(matchSlug, serverSlug)
    }

    private fun decodeUrlComponent(raw: String): String {
        return try {
            java.net.URLDecoder.decode(raw, "UTF-8")
        } catch (_: Exception) {
            raw
        }
    }

    /**
     * Extract stream URLs from fetched page HTML, mirroring the
     * website proxy's extraction (proxy.php / player.js): quoted
     * http(s) URLs ending .m3u8/.mpd, plus atob("...") base64
     * candidates that decode to URLs containing .m3u8, /hls/,
     * /live/ or .mpd. .m3u8 URLs come first, then the rest;
     * duplicates are dropped, discovery order kept otherwise.
     */
    fun extractStreamUrls(html: String): List<String> {
        val found = ArrayList<String>()
        for (match in QUOTED_STREAM_URL.findAll(html)) {
            found.add(unescapeUrl(match.groupValues[1]))
        }
        for (match in ATOB_CALL.findAll(html)) {
            val decoded = decodeBase64(match.groupValues[1]) ?: continue
            val candidate = unescapeUrl(decoded.trim())
            if (!candidate.startsWith("http://") && !candidate.startsWith("https://")) continue
            if (candidate.contains(".m3u8") || candidate.contains("/hls/") ||
                candidate.contains("/live/") || candidate.contains(".mpd")
            ) {
                found.add(candidate)
            }
        }
        val ordered = ArrayList<String>()
        val seen = HashSet<String>()
        for (url in found) {
            if (url.contains(".m3u8") && seen.add(url)) ordered.add(url)
        }
        for (url in found) {
            if (!url.contains(".m3u8") && seen.add(url)) ordered.add(url)
        }
        return ordered
    }

    private fun unescapeUrl(raw: String): String {
        var url = raw.replace("\\/", "/")
        url = url.replace(Regex("\\\\u002[fF]"), "/")
        return url.trim().trimEnd('\\')
    }

    private fun decodeBase64(value: String): String? {
        return try {
            var padded = value
            val rem = padded.length % 4
            if (rem != 0) padded += "=".repeat(4 - rem)
            String(Base64.getDecoder().decode(padded), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }
}
