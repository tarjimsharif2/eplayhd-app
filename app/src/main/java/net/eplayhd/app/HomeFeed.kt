package net.eplayhd.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Native home feed (Phase 1): GET home.php?q= on the feed API.
 * Parsed with org.json only — no new JSON library. Every field is
 * read with opt* helpers so a missing or oddly-typed field degrades
 * to a default instead of crashing; a transport/parse failure is
 * reported as Result.failure (the caller shows an error state).
 *
 * Field shapes mirror ~/workspace/eplayhd-myadmin/api/feed/home.php
 * + _common.php feed_enrich(). Raw DB columns pass through
 * feed_enrich(), so fields such as test_day, result_margin and
 * match_time are present even though the task contract does not
 * list them; they are all read null-safely.
 */

data class FeedSettings(
    val siteName: String,
    val siteTitle: String,
    val logoUrl: String?,
    val sliderDurationSeconds: Int,
    val homepageChannelsLimit: Int,
    val homepageCompletedDays: Int,
    val maintenanceMode: Boolean,
    val maintenanceTitle: String?,
    val maintenanceDescription: String?
)

data class FeedTeam(
    val name: String,
    val shortName: String,
    val logoUrl: String?,
    val logoBackgroundColor: String?,
    val initials: String
)

data class FeedTournamentInfo(
    val name: String,
    val slug: String?,
    val logoUrl: String?,
    val season: String?,
    val sport: String?,
    val logoBackgroundColor: String?
) {
    val initials: String get() = HomeFeed.initialsOf(name)
}

data class FeedScoreParts(
    val score: String,
    val overs: String?,
    val oversFormatted: String?
)

data class FeedGoal(val player: String, val minute: String)

data class FeedInnings(
    val inningsNumber: Int,
    val runs: Int,
    val wickets: Int,
    val oversFormatted: String?,
    val declared: Boolean,
    val isCurrent: Boolean,
    val extras: Int,
    val battingTeam: FeedTeam
)

data class FeedMatch(
    val id: String,
    val slug: String,
    val effectiveStatus: String,
    val isStumps: Boolean,
    val matchFormat: String,
    val matchLabel: String,
    val matchNumberLabel: String,
    val isPriority: Boolean,
    val venue: String,
    val dateLabel: String,
    val matchTime: String,
    val startTs: Long?,
    val startIso: String?,
    val scoreA: String?,
    val scoreB: String?,
    val scoreAParts: FeedScoreParts?,
    val scoreBParts: FeedScoreParts?,
    val showScores: Boolean,
    val goalsA: List<FeedGoal>,
    val goalsB: List<FeedGoal>,
    val matchMinute: Int?,
    val isHalfTime: Boolean,
    val lineupAnnouncedBadge: Boolean,
    val resultText: String?,
    val resultMargin: String?,
    val tossWinnerName: String,
    val tossDecision: String,
    /** Raw API toss sentence (feed toss_text), "" when the feed has none. */
    val tossText: String,
    val teamA: FeedTeam,
    val teamB: FeedTeam,
    val tournament: FeedTournamentInfo?,
    val sportNameResolved: String,
    val sportIconUrl: String?,
    val isCricket: Boolean,
    val isFootball: Boolean,
    val testDay: Int?,
    /** Freshest Test day (feed test_day_effective): the website's
     * test_state API day parsed from the stored api_score status
     * text, else the stored test_day. Null on old feeds. */
    val testDayEffective: Int?,
    val innings: List<FeedInnings>,
    val webUrl: String,
    val matchLink: String,
    val pageType: String
)

data class FeedBannerLink(
    val kind: String,
    val slug: String?,
    val url: String?,
    val external: Boolean,
    val webUrl: String?
)

data class FeedBanner(
    val id: String,
    val title: String,
    val subtitle: String,
    val imageUrl: String,
    val bannerType: String,
    val badgeType: String,
    val badgeLabel: String?,
    val countdownTargetTs: Long?,
    val isLive: Boolean,
    val link: FeedBannerLink,
    val teamLogos: List<String>,
    val match: FeedMatch?,
    val tournament: FeedTournamentInfo?
)

data class FeedEvent(
    val id: String,
    val name: String,
    val slug: String,
    val logoUrl: String?,
    val location: String,
    val year: String?,
    val description: String,
    val effectiveStatus: String,
    val startTs: Long?,
    val startIso: String?,
    val isPriority: Boolean,
    val webUrl: String
)

data class FeedChannel(
    val id: String,
    val name: String,
    val slug: String?,
    val logoUrl: String?,
    val logoBackgroundColor: String?,
    val webUrl: String
)

data class FeedTournamentPreview(
    val id: String,
    val name: String,
    val slug: String?,
    val logoUrl: String?,
    val logoBackgroundColor: String?,
    val sport: String,
    val season: String?,
    val hasLive: Boolean,
    val webUrl: String
)

data class FeedCounts(val all: Int, val live: Int, val upcoming: Int, val completed: Int)

data class HomeFeedData(
    val settings: FeedSettings,
    val banners: List<FeedBanner>,
    val sports: List<String>,
    val counts: FeedCounts,
    val matches: List<FeedMatch>,
    val events: List<FeedEvent>,
    val channelsTotal: Int,
    val channelsLimit: Int,
    val channels: List<FeedChannel>,
    val tournamentsTotal: Int,
    val tournamentsLimit: Int,
    val tournaments: List<FeedTournamentPreview>,
    val nowTs: Long,
    val searchQuery: String
)

object HomeFeed {

    /**
     * Parses an API toss sentence ("Australia, elected to bat first",
     * the website's api_toss text from match_api_scores) into winner
     * + decision ("bat"/"bowl"). Null when the text is not in that
     * shape — the coin chip then stays hidden; nothing is guessed.
     * Shared by the home card (toss_text) and the stream page
     * (api_score.toss), so both parse the website's sentence the
     * same way.
     */
    fun parseTossSentence(raw: String): Pair<String, String>? {
        val m = TOSS_SENTENCE_REGEX.find(raw.trim()) ?: return null
        val winner = m.groupValues[1].trim()
        if (winner.isBlank()) return null
        return winner to m.groupValues[2].lowercase()
    }

    private val TOSS_SENTENCE_REGEX = Regex("^(.+?),\\s*elected to (bat|bowl)\\b", RegexOption.IGNORE_CASE)

    /** Mirrors feed_team_initials(): first letters of words, max 2. */
    fun initialsOf(name: String): String {
        val ini = StringBuilder()
        for (part in name.trim().split(Regex("\\s+"))) {
            if (part.isNotEmpty() && ini.length < 2) ini.append(part[0].uppercaseChar())
        }
        return ini.toString()
    }

    /** Fetches on a background thread; [callback] runs on the main thread. */
    fun fetch(context: Context, query: String, callback: (Result<HomeFeedData>) -> Unit) {
        Thread {
            val result = runCatching { fetchSync(context, query) }
            if (result.isFailure) {
                // Never log the failure detail: it can embed a URL.
                Log.w("EPlayHD", "home feed failed")
            }
            Handler(Looper.getMainLooper()).post { callback(result) }
        }.start()
    }

    private fun fetchSync(context: Context, query: String): HomeFeedData {
        // Capture tools must never see the feed request.
        CaptureGuard.check(context)
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = URL(ServerConfig.resolveFeedUrl(context) + "home.php?q=" + encoded)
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
            return parse(json)
        } finally {
            conn.disconnect()
        }
    }

    // ---- null-safe readers (DB ints/bools arrive as JSON numbers) ----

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

    private fun intOrNull(obj: JSONObject, name: String): Int? {
        val v = obj.opt(name) ?: return null
        if (v === JSONObject.NULL) return null
        return when (v) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull()
            else -> null
        }
    }

    private fun longOrNull(obj: JSONObject, name: String): Long? {
        val v = obj.opt(name) ?: return null
        if (v === JSONObject.NULL) return null
        return when (v) {
            is Number -> v.toLong()
            is String -> v.toLongOrNull()
            else -> null
        }
    }

    private fun arr(obj: JSONObject, name: String): JSONArray = obj.optJSONArray(name) ?: JSONArray()

    // ---- parsers ----

    fun parse(root: JSONObject): HomeFeedData {
        val settingsObj = root.optJSONObject("settings") ?: JSONObject()
        val duration = intOrNull(settingsObj, "slider_duration_seconds") ?: 6
        val settings = FeedSettings(
            siteName = strOrEmpty(settingsObj, "site_name"),
            siteTitle = strOrEmpty(settingsObj, "site_title"),
            logoUrl = str(settingsObj, "logo_url"),
            sliderDurationSeconds = if (duration > 0) duration else 6,
            homepageChannelsLimit = intOrNull(settingsObj, "homepage_channels_limit") ?: 8,
            homepageCompletedDays = intOrNull(settingsObj, "homepage_completed_days") ?: 2,
            maintenanceMode = bool(settingsObj, "maintenance_mode"),
            maintenanceTitle = str(settingsObj, "maintenance_title"),
            maintenanceDescription = str(settingsObj, "maintenance_description")
        )

        val countsObj = root.optJSONObject("counts") ?: JSONObject()
        val counts = FeedCounts(
            all = intOrNull(countsObj, "all") ?: 0,
            live = intOrNull(countsObj, "live") ?: 0,
            upcoming = intOrNull(countsObj, "upcoming") ?: 0,
            completed = intOrNull(countsObj, "completed") ?: 0
        )

        val sports = mutableListOf<String>()
        for (i in 0 until arr(root, "sports").length()) {
            val s = arr(root, "sports").optString(i, "")
            if (s.isNotBlank()) sports.add(s)
        }

        val matches = mutableListOf<FeedMatch>()
        for (i in 0 until arr(root, "matches").length()) {
            val m = arr(root, "matches").optJSONObject(i) ?: continue
            parseMatch(m)?.let { matches.add(it) }
        }

        val events = mutableListOf<FeedEvent>()
        for (i in 0 until arr(root, "events").length()) {
            val e = arr(root, "events").optJSONObject(i) ?: continue
            events.add(parseEvent(e))
        }

        val banners = mutableListOf<FeedBanner>()
        for (i in 0 until arr(root, "banners").length()) {
            val b = arr(root, "banners").optJSONObject(i) ?: continue
            banners.add(parseBanner(b))
        }

        val channelsObj = root.optJSONObject("channels_preview") ?: JSONObject()
        val channels = mutableListOf<FeedChannel>()
        for (i in 0 until arr(channelsObj, "items").length()) {
            val c = arr(channelsObj, "items").optJSONObject(i) ?: continue
            channels.add(
                FeedChannel(
                    id = strOrEmpty(c, "id"),
                    name = strOrEmpty(c, "name"),
                    slug = str(c, "slug"),
                    logoUrl = str(c, "logo_url"),
                    logoBackgroundColor = str(c, "logo_background_color"),
                    webUrl = strOrEmpty(c, "web_url")
                )
            )
        }

        val tournObj = root.optJSONObject("tournaments_preview") ?: JSONObject()
        val tournaments = mutableListOf<FeedTournamentPreview>()
        for (i in 0 until arr(tournObj, "items").length()) {
            val t = arr(tournObj, "items").optJSONObject(i) ?: continue
            tournaments.add(
                FeedTournamentPreview(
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

        return HomeFeedData(
            settings = settings,
            banners = banners,
            sports = sports,
            counts = counts,
            matches = matches,
            events = events,
            channelsTotal = intOrNull(channelsObj, "total") ?: channels.size,
            channelsLimit = intOrNull(channelsObj, "limit") ?: 8,
            channels = channels,
            tournamentsTotal = intOrNull(tournObj, "total") ?: tournaments.size,
            tournamentsLimit = intOrNull(tournObj, "limit") ?: 8,
            tournaments = tournaments,
            nowTs = longOrNull(root, "now_ts") ?: 0L,
            searchQuery = strOrEmpty(root, "search_query")
        )
    }

    private fun parseTeam(obj: JSONObject?): FeedTeam {
        if (obj == null) return FeedTeam("", "", null, null, "")
        val name = strOrEmpty(obj, "name")
        val initials = str(obj, "initials") ?: initialsOf(name)
        return FeedTeam(
            name = name,
            shortName = strOrEmpty(obj, "short_name"),
            logoUrl = str(obj, "logo_url"),
            logoBackgroundColor = str(obj, "logo_background_color"),
            initials = initials
        )
    }

    private fun parseTournamentInfo(obj: JSONObject?): FeedTournamentInfo? {
        if (obj == null || obj === JSONObject.NULL) return null
        return FeedTournamentInfo(
            name = strOrEmpty(obj, "name"),
            slug = str(obj, "slug"),
            logoUrl = str(obj, "logo_url"),
            season = str(obj, "season"),
            sport = str(obj, "sport"),
            logoBackgroundColor = str(obj, "logo_background_color")
        )
    }

    private fun parseScoreParts(obj: JSONObject?): FeedScoreParts? {
        if (obj == null || obj === JSONObject.NULL) return null
        val score = str(obj, "score") ?: return null
        return FeedScoreParts(
            score = score,
            overs = str(obj, "overs"),
            oversFormatted = str(obj, "overs_formatted")
        )
    }

    private fun parseGoals(arrJson: JSONArray): List<FeedGoal> {
        val out = mutableListOf<FeedGoal>()
        for (i in 0 until arrJson.length()) {
            val g = arrJson.optJSONObject(i) ?: continue
            val player = strOrEmpty(g, "player")
            if (player.isBlank()) continue
            val minuteRaw = g.opt("minute")
            val minute = when (minuteRaw) {
                null, JSONObject.NULL -> ""
                is Number -> minuteRaw.toString()
                else -> minuteRaw.toString()
            }
            out.add(FeedGoal(player, minute))
        }
        return out
    }

    /**
     * Returns null when either team name is empty — the site renders
     * nothing for such a card (render_match_card returns '').
     * [requireTeams] is false only for a banner's embedded match,
     * which the UI never renders as a card.
     */
    fun parseMatch(m: JSONObject, requireTeams: Boolean = true): FeedMatch? {
        val teamA = parseTeam(m.optJSONObject("team_a"))
        val teamB = parseTeam(m.optJSONObject("team_b"))
        if (requireTeams && (teamA.name.isBlank() || teamB.name.isBlank())) return null

        val sportResolved = strOrEmpty(m, "sport_name_resolved")
        val fmt = strOrEmpty(m, "match_format").lowercase()
        val cricketFormats = setOf("test", "odi", "t20", "t10", "the_hundred")
        val sportLower = sportResolved.lowercase()
        val derivedCricket = sportLower.contains("cricket") || fmt in cricketFormats
        val derivedFootball = sportLower.contains("football") || sportLower.contains("soccer")

        val sportObj = m.optJSONObject("sport")
        val sportIcon = sportObj?.let { str(it, "icon_url") } ?: str(m, "sport_icon_url")

        // Toss, freshest source first: the match-level columns are
        // null for API imports, so the API toss sentence (feed
        // toss_text, the website's api_toss) is parsed the same way
        // the website renders it. Each half falls back independently,
        // so a real winner is never replaced by a parsed one.
        val tossText = strOrEmpty(m, "toss_text")
        val tossWinnerRaw = strOrEmpty(m, "toss_winner_name")
        val tossDecisionRaw = strOrEmpty(m, "toss_decision")
        val parsedToss =
            if (tossWinnerRaw.isBlank() || tossDecisionRaw.isBlank()) parseTossSentence(tossText) else null

        val innings = mutableListOf<FeedInnings>()
        for (i in 0 until arr(m, "innings").length()) {
            val inn = arr(m, "innings").optJSONObject(i) ?: continue
            val batObj = inn.optJSONObject("batting_team")
            val battingTeam = if (batObj != null) {
                parseTeam(batObj)
            } else {
                val nm = strOrEmpty(inn, "batting_team_name")
                FeedTeam(
                    name = nm,
                    shortName = strOrEmpty(inn, "batting_team_short"),
                    logoUrl = str(inn, "batting_team_logo"),
                    logoBackgroundColor = str(inn, "batting_team_logo_bg"),
                    initials = initialsOf(nm)
                )
            }
            val oversRaw = inn.opt("overs")
            val oversFormatted = str(inn, "overs_formatted") ?: when (oversRaw) {
                null, JSONObject.NULL -> null
                is Number -> formatOvers(oversRaw.toString())
                else -> formatOvers(oversRaw.toString())
            }
            innings.add(
                FeedInnings(
                    inningsNumber = intOrNull(inn, "innings_number") ?: 0,
                    runs = intOrNull(inn, "runs") ?: 0,
                    wickets = intOrNull(inn, "wickets") ?: 0,
                    oversFormatted = oversFormatted,
                    declared = bool(inn, "declared"),
                    isCurrent = bool(inn, "is_current"),
                    extras = intOrNull(inn, "extras") ?: 0,
                    battingTeam = battingTeam
                )
            )
        }

        return FeedMatch(
            id = strOrEmpty(m, "id"),
            slug = strOrEmpty(m, "slug"),
            effectiveStatus = strOrEmpty(m, "effective_status").ifBlank { "upcoming" },
            isStumps = bool(m, "is_stumps"),
            matchFormat = strOrEmpty(m, "match_format"),
            matchLabel = strOrEmpty(m, "match_label"),
            matchNumberLabel = strOrEmpty(m, "match_number_label"),
            isPriority = bool(m, "is_priority"),
            venue = strOrEmpty(m, "venue"),
            dateLabel = strOrEmpty(m, "date_label"),
            matchTime = strOrEmpty(m, "match_time"),
            startTs = longOrNull(m, "start_ts"),
            startIso = str(m, "start_iso"),
            scoreA = str(m, "score_a"),
            scoreB = str(m, "score_b"),
            scoreAParts = parseScoreParts(m.optJSONObject("score_a_parts")),
            scoreBParts = parseScoreParts(m.optJSONObject("score_b_parts")),
            showScores = bool(m, "show_scores", default = true),
            goalsA = parseGoals(arr(m, "goals_team_a_list")),
            goalsB = parseGoals(arr(m, "goals_team_b_list")),
            matchMinute = intOrNull(m, "match_minute"),
            isHalfTime = bool(m, "is_half_time"),
            lineupAnnouncedBadge = bool(m, "lineup_announced_badge"),
            resultText = str(m, "result_text"),
            resultMargin = str(m, "result_margin"),
            tossWinnerName = tossWinnerRaw.ifBlank { parsedToss?.first ?: "" },
            tossDecision = tossDecisionRaw.ifBlank { parsedToss?.second ?: "" },
            tossText = tossText,
            teamA = teamA,
            teamB = teamB,
            tournament = parseTournamentInfo(m.optJSONObject("tournament")),
            sportNameResolved = sportResolved.ifBlank { "Sport" },
            sportIconUrl = sportIcon,
            isCricket = if (m.has("is_cricket")) bool(m, "is_cricket") else derivedCricket,
            isFootball = if (m.has("is_football")) bool(m, "is_football") else derivedFootball,
            testDay = intOrNull(m, "test_day"),
            testDayEffective = intOrNull(m, "test_day_effective"),
            innings = innings,
            webUrl = strOrEmpty(m, "web_url"),
            matchLink = strOrEmpty(m, "match_link"),
            pageType = strOrEmpty(m, "page_type")
        )
    }

    private fun parseEvent(e: JSONObject): FeedEvent {
        return FeedEvent(
            id = strOrEmpty(e, "id"),
            name = strOrEmpty(e, "name"),
            slug = strOrEmpty(e, "slug"),
            logoUrl = str(e, "logo_url"),
            location = strOrEmpty(e, "location"),
            year = str(e, "year"),
            description = strOrEmpty(e, "description"),
            effectiveStatus = strOrEmpty(e, "effective_status").ifBlank { "upcoming" },
            startTs = longOrNull(e, "start_ts"),
            startIso = str(e, "start_iso"),
            isPriority = bool(e, "is_priority"),
            webUrl = strOrEmpty(e, "web_url")
        )
    }

    private fun parseBanner(b: JSONObject): FeedBanner {
        val badgeObj = b.optJSONObject("badge") ?: JSONObject()
        val linkObj = b.optJSONObject("link") ?: JSONObject()
        val logos = mutableListOf<String>()
        for (i in 0 until arr(b, "team_logos").length()) {
            val lg = arr(b, "team_logos").optString(i, "")
            if (lg.isNotBlank()) logos.add(lg)
        }
        val matchObj = b.optJSONObject("match")
        return FeedBanner(
            id = strOrEmpty(b, "id"),
            title = strOrEmpty(b, "title"),
            subtitle = strOrEmpty(b, "subtitle"),
            imageUrl = strOrEmpty(b, "image_url"),
            bannerType = strOrEmpty(b, "banner_type"),
            badgeType = str(badgeObj, "type") ?: strOrEmpty(b, "badge_type"),
            badgeLabel = str(badgeObj, "label"),
            countdownTargetTs = longOrNull(badgeObj, "countdown_target_ts"),
            isLive = bool(b, "is_live"),
            link = FeedBannerLink(
                kind = strOrEmpty(linkObj, "kind").ifBlank { "none" },
                slug = str(linkObj, "slug"),
                url = str(linkObj, "url"),
                external = bool(linkObj, "external"),
                webUrl = str(linkObj, "web_url")
            ),
            teamLogos = logos,
            match = if (matchObj != null) parseMatch(matchObj, requireTeams = false) else null,
            tournament = parseTournamentInfo(b.optJSONObject("tournament"))
        )
    }

    /** Mirrors format_overs(): whole overs get ".0". */
    fun formatOvers(overs: String): String {
        val s = overs.trim()
        return if (s.contains('.')) s else "$s.0"
    }
}
