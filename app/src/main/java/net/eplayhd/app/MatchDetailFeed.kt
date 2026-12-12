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
import java.util.Locale

/**
 * Native match detail feed (Phase 2): GET match.php?slug=, poll.php?id=
 * and match-servers.php?kind=match&slug= on the feed API.
 *
 * Parsed with org.json only — no new JSON library. Every field is
 * read with opt* helpers so a missing or oddly-typed field degrades
 * to a default instead of crashing. The base match object is parsed
 * by HomeFeed.parseMatch (the same parser as the home cards, so the
 * detail header can never disagree with the card); this file adds
 * only the detail-only extras the home parser drops: goal type /
 * assist, playing-XI rows, substitutions, the API live-score row,
 * sponsor notices, settings and the raw display-rule columns.
 *
 * Field shapes mirror ~/workspace/eplayhd-myadmin/api/feed/match.php
 * + poll.php + match-servers.php + _common.php feed_enrich().
 */

/** One football goal with the site's type/assist fields. */
data class DetailGoal(
    val player: String,
    val minute: String,
    /** Site values: "penalty" -> (P), "own_goal" -> (OG), else "". */
    val type: String,
    val assist: String
)

/** One match_playing_xi row, all rows incl. bench, feed order. */
data class PlayingXiPlayer(
    val teamId: String,
    val name: String,
    val role: String,
    val formation: String,
    val formationPlace: Int?,
    val jerseyNumber: String,
    val isBench: Boolean,
    val isCaptain: Boolean,
    val isViceCaptain: Boolean,
    val isWicketKeeper: Boolean,
    val image: String?
)

/** One match_substitutions row, oldest first (feed order). */
data class DetailSubstitution(
    val minute: String,
    val playerOut: String,
    val playerIn: String,
    val teamId: String,
    val teamName: String
)

/** One batsman/bowler entry from the API live-score row. */
data class ApiScoreEntry(val name: String, val value: String)

/**
 * One scorecard batsman row, from api_score.scorecard.scorecard.
 * [dismissal] is the dismissal text ("c Carey b Starc"), "not out"
 * for an unbeaten batter, or "" when the feed gives no status.
 * Numeric fields stay strings: the feed sends them as strings and
 * the table prints them verbatim (only totals parse them).
 */
data class ScorecardBatsman(
    val name: String,
    val dismissal: String,
    val isOut: Boolean,
    val runs: String,
    val balls: String,
    val fours: String,
    val sixes: String,
    val strikeRate: String
)

/** One scorecard bowler row, from api_score.scorecard.scorecard. */
data class ScorecardBowler(
    val name: String,
    val overs: String,
    val maidens: String,
    val runs: String,
    val wickets: String,
    val economy: String
)

/**
 * One innings from api_score.scorecard.scorecard, feed order
 * (stable-sorted by innings number only, so the API's batting order
 * is kept within a number). [label] is the raw feed key
 * ("Australia 1 INN"); [heading] is the display form
 * ("Australia 1st Innings"); [teamName] is the batting side parsed
 * from the label, "" when the label has no team part.
 * [totalRuns] is the SUM of the batsmen's R and [wicketsFallen]
 * the count of dismissed batsmen — both computed from the rows,
 * never taken from any other feed field.
 */
data class ScorecardInnings(
    val label: String,
    val heading: String,
    val teamName: String,
    val inningsNumber: Int,
    val batsmen: List<ScorecardBatsman>,
    val bowlers: List<ScorecardBowler>,
    val totalRuns: Int,
    val wicketsFallen: Int
)

/** Latest match_api_scores row, as render_api_live_score() uses it. */
data class ApiScore(
    val status: String,
    val statusInfo: String,
    val toss: String,
    val homeName: String,
    val homeScore: String,
    val homeOvers: String,
    val awayName: String,
    val awayScore: String,
    val awayOvers: String,
    val batsmen: List<ApiScoreEntry>,
    val bowlers: List<ApiScoreEntry>,
    val lastSyncedAt: String,
    /** api_score "extras" text, null when the feed gives none. */
    val extras: String?,
    /** Per-innings scorecard, feed order; empty when the feed has none. */
    val scorecard: List<ScorecardInnings>,
    /**
     * Fall of Wickets, keyed by the exact scorecard innings label
     * ("Australia 1 INN"). Each list is SORTED by the numeric fall
     * overs ascending, exactly as the website does: stored order is
     * not chronological. Empty when the feed does not expose
     * fall_of_wickets yet (the live feed does not) — the line then
     * stays hidden and nothing else is affected. Nothing here is
     * derived from dismissal order.
     */
    val fallOfWickets: Map<String, List<FallOfWicket>>
)

/** One Fall of Wickets entry, from api_score.fall_of_wickets. */
data class FallOfWicket(
    val score: String,
    val batsman: String,
    val fall: String
)

/** One sponsor_notices row for this match (global or per-match). */
data class SponsorNotice(
    val title: String,
    val content: String,
    val displayType: String,
    val textColor: String?,
    val backgroundColor: String?
)

/** Detail-only settings from match.php (poll interval, fallbacks). */
data class DetailSettings(
    val pollIntervalSeconds: Int,
    val defaultIframeEnabled: Boolean,
    val defaultIframeUrl: String?,
    val maintenanceMode: Boolean
)

/** The default-iframe fallback row from match-servers.php. */
data class DefaultIframe(val url: String)

/**
 * Everything match.php returns beyond the enriched match row.
 * [match] is the HomeFeed.parseMatch result (null only when a team
 * name is missing — the site renders nothing for such a card).
 */
data class MatchDetailData(
    val match: FeedMatch?,
    val matchJson: JSONObject,
    val playingXi: List<PlayingXiPlayer>,
    val substitutions: List<DetailSubstitution>,
    val goalsA: List<DetailGoal>,
    val goalsB: List<DetailGoal>,
    val apiScore: ApiScore?,
    val apiScoreEnabled: Boolean,
    val hasPointsTable: Boolean,
    val noticesBeforeStream: List<SponsorNotice>,
    val noticesBeforeServers: List<SponsorNotice>,
    val noticesBeforeScoreboard: List<SponsorNotice>,
    val settings: DetailSettings,
    val nowTs: Long
) {
    /**
     * Manual-scoreboard rule, exact port from pages/match.php:
     * manual-source matches hide the header scores unless the admin
     * opted in per match. The feed passes the raw columns through
     * feed_enrich(), so they are read here, null-safely; when the
     * columns are absent the feed's show_scores stands.
     */
    val showHeaderScores: Boolean
        get() {
            val m = match ?: return false
            if (!m.showScores) return false
            val source = MatchDetailFeed.strOrEmpty(matchJson, "score_source")
            if (source != "manual") return true
            return MatchDetailFeed.boolOrFalse(matchJson, "manual_scoreboard_enabled")
        }

    /** Non-football Playing XI gate, exact port from pages/match.php:
     * rendered when show_playing_xi OR lineup_announced is set (every
     * auto-sync script sets lineup_announced only). When neither
     * column is present in the feed at all, rows that exist are shown. */
    val showPlayingXi: Boolean
        get() {
            if (!matchJson.has("show_playing_xi") && !matchJson.has("lineup_announced")) return playingXi.isNotEmpty()
            return MatchDetailFeed.boolOrFalse(matchJson, "show_playing_xi") ||
                MatchDetailFeed.boolOrFalse(matchJson, "lineup_announced")
        }

    val matchDate: String get() = MatchDetailFeed.strOrEmpty(matchJson, "match_date")
    val matchTime: String get() = MatchDetailFeed.strOrEmpty(matchJson, "match_time")
    val testDay: Int? get() = MatchDetailFeed.intOrNull(matchJson, "test_day")
    val nextDayStart: String? get() = MatchDetailFeed.strOrNull(matchJson, "next_day_start")
    val stumpsTime: String? get() = MatchDetailFeed.strOrNull(matchJson, "stumps_time")
    val dayStartTime: String? get() = MatchDetailFeed.strOrNull(matchJson, "day_start_time")
}

/** Live-poll payload: the poll.php match subset + innings rows. */
data class PollData(
    val effectiveStatus: String,
    val scoreA: String?,
    val scoreB: String?,
    val scoreAParts: FeedScoreParts?,
    val scoreBParts: FeedScoreParts?,
    val matchMinute: Int?,
    val isHalfTime: Boolean,
    val isStumps: Boolean,
    val matchResult: String?,
    val resultMargin: String?,
    val resultText: String?,
    val tossWinnerName: String,
    val tossDecision: String,
    val goalsA: List<FeedGoal>,
    val goalsB: List<FeedGoal>,
    val detailGoalsA: List<DetailGoal>,
    val detailGoalsB: List<DetailGoal>,
    val lineupAnnouncedBadge: Boolean,
    val innings: List<FeedInnings>
)

data class DetailServers(
    val servers: List<FeedServerInfo>,
    val activeServerId: String,
    val defaultIframe: DefaultIframe?
)

/** Thrown when match.php answers 404: the "Match Not Found" state. */
class MatchNotFoundException : IllegalStateException("Match not found")

object MatchDetailFeed {

    /** Fetches on a background thread; [callback] runs on the main thread. */
    fun fetchDetail(
        context: Context,
        slug: String,
        callback: (Result<MatchDetailData>) -> Unit
    ) {
        Thread {
            val result = runCatching { fetchDetailSync(context, slug) }
            if (result.isFailure) Log.w("EPlayHD", "match detail fetch failed")
            Handler(Looper.getMainLooper()).post { callback(result) }
        }.start()
    }

    /** Fetches on a background thread; [callback] runs on the main thread. */
    fun fetchPoll(
        context: Context,
        matchId: String,
        callback: (Result<PollData>) -> Unit
    ) {
        Thread {
            val result = runCatching { fetchPollSync(context, matchId) }
            if (result.isFailure) Log.w("EPlayHD", "match poll failed")
            Handler(Looper.getMainLooper()).post { callback(result) }
        }.start()
    }

    /** Fetches on a background thread; [callback] runs on the main thread. */
    fun fetchServers(
        context: Context,
        slug: String,
        callback: (Result<DetailServers>) -> Unit
    ) {
        Thread {
            val result = runCatching { fetchServersSync(context, slug) }
            if (result.isFailure) Log.w("EPlayHD", "match servers fetch failed")
            Handler(Looper.getMainLooper()).post { callback(result) }
        }.start()
    }

    /**
     * Resolves a tournament's page URL from the feed itself
     * (tournament.php builds web_url server-side — the app never
     * constructs site URLs). Null when the feed cannot be read.
     */
    fun fetchTournamentWebUrl(
        context: Context,
        slug: String,
        callback: (String?) -> Unit
    ) {
        Thread {
            val url = try {
                CaptureGuard.check(context)
                val encoded = URLEncoder.encode(slug, "UTF-8")
                val json = getJson(context, ServerConfig.resolveFeedUrl(context) + "tournament.php?slug=" + encoded)
                json.optJSONObject("tournament")?.optString("web_url")?.takeIf { it.isNotBlank() }
            } catch (e: Exception) {
                Log.w("EPlayHD", "tournament url fetch failed")
                null
            }
            Handler(Looper.getMainLooper()).post { callback(url) }
        }.start()
    }

    // ---- sync fetchers (same guarded path as the home feed) ----

    private fun fetchDetailSync(context: Context, slug: String): MatchDetailData {
        CaptureGuard.check(context)
        val encoded = URLEncoder.encode(slug, "UTF-8")
        val json = getJson(context, ServerConfig.resolveFeedUrl(context) + "match.php?slug=" + encoded)
        val matchObj = json.optJSONObject("match") ?: JSONObject()
        val match = HomeFeed.parseMatch(matchObj)
        return MatchDetailData(
            match = match,
            matchJson = matchObj,
            playingXi = parsePlayingXi(json.optJSONArray("playing_xi") ?: JSONArray()),
            substitutions = parseSubstitutions(json.optJSONArray("substitutions") ?: JSONArray()),
            goalsA = parseDetailGoals(matchObj.optJSONArray("goals_team_a_list") ?: JSONArray()),
            goalsB = parseDetailGoals(matchObj.optJSONArray("goals_team_b_list") ?: JSONArray()),
            apiScore = parseApiScore(json.optJSONObject("api_score")),
            apiScoreEnabled = boolOrFalse(json, "api_score_enabled"),
            hasPointsTable = boolOrFalse(json, "has_points_table"),
            noticesBeforeStream = parseNotices(json, "before_stream"),
            noticesBeforeServers = parseNotices(json, "before_servers"),
            noticesBeforeScoreboard = parseNotices(json, "before_scoreboard"),
            settings = parseSettings(json.optJSONObject("settings")),
            nowTs = longOrNull(json, "now_ts") ?: 0L
        )
    }

    private fun fetchPollSync(context: Context, matchId: String): PollData {
        CaptureGuard.check(context)
        val encoded = URLEncoder.encode(matchId, "UTF-8")
        val json = getJson(context, ServerConfig.resolveFeedUrl(context) + "poll.php?id=" + encoded)
        val m = json.optJSONObject("match") ?: JSONObject()
        val goalsAArr = m.optJSONArray("goals_team_a_list") ?: JSONArray()
        val goalsBArr = m.optJSONArray("goals_team_b_list") ?: JSONArray()
        val innings = mutableListOf<FeedInnings>()
        val innArr = json.optJSONArray("innings") ?: JSONArray()
        for (i in 0 until innArr.length()) {
            parseInningsRow(innArr.optJSONObject(i) ?: continue)?.let { innings.add(it) }
        }
        return PollData(
            effectiveStatus = strOrEmpty(m, "effective_status").ifBlank { "upcoming" },
            scoreA = strOrNull(m, "score_a"),
            scoreB = strOrNull(m, "score_b"),
            scoreAParts = parseScoreParts(m.optJSONObject("score_a_parts")),
            scoreBParts = parseScoreParts(m.optJSONObject("score_b_parts")),
            matchMinute = intOrNull(m, "match_minute"),
            isHalfTime = boolOrFalse(m, "is_half_time"),
            isStumps = boolOrFalse(m, "is_stumps"),
            matchResult = strOrNull(m, "match_result"),
            resultMargin = strOrNull(m, "result_margin"),
            resultText = strOrNull(m, "result_text"),
            tossWinnerName = strOrEmpty(m, "toss_winner_name"),
            tossDecision = strOrEmpty(m, "toss_decision"),
            goalsA = parseFeedGoals(goalsAArr),
            goalsB = parseFeedGoals(goalsBArr),
            detailGoalsA = parseDetailGoals(goalsAArr),
            detailGoalsB = parseDetailGoals(goalsBArr),
            lineupAnnouncedBadge = boolOrFalse(m, "lineup_announced_badge"),
            innings = innings
        )
    }

    private fun fetchServersSync(context: Context, slug: String): DetailServers {
        CaptureGuard.check(context)
        val encoded = URLEncoder.encode(slug, "UTF-8")
        val json = getJson(
            context,
            ServerConfig.resolveFeedUrl(context) + "match-servers.php?kind=match&slug=" + encoded
        )
        val list = ArrayList<FeedServerInfo>()
        val arr = json.optJSONArray("servers") ?: JSONArray()
        for (i in 0 until arr.length()) {
            parseServer(arr.optJSONObject(i) ?: continue)?.let { list.add(it) }
        }
        val iframeObj = json.optJSONObject("default_iframe")
        val iframeUrl = iframeObj?.let { strOrNull(it, "url") }
        return DetailServers(
            servers = list,
            activeServerId = json.optString("active_server_id", ""),
            defaultIframe = if (iframeUrl.isNullOrBlank()) null else DefaultIframe(iframeUrl)
        )
    }

    /**
     * GET + JSON parse shared by the three endpoints. HTTP 404 with
     * success:false is the feed's "not found" answer and surfaces as
     * [MatchNotFoundException]; any other failure is a plain
     * IllegalStateException (the caller shows the error state).
     * CaptureGuard.check() must already have run in the caller.
     */
    private fun getJson(context: Context, urlText: String): JSONObject {
        val url = URL(urlText)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 10_000
        }
        try {
            val code = conn.responseCode
            val text = try {
                conn.inputStream.bufferedReader().readText()
            } catch (_: Exception) {
                ""
            }
            if (code == 404) throw MatchNotFoundException()
            if (code !in 200..299) throw IllegalStateException("Feed HTTP $code")
            val json = JSONObject(text)
            if (!json.optBoolean("success", false)) {
                val err = json.optString("error", "Feed unavailable")
                if (err.contains("not found", ignoreCase = true)) throw MatchNotFoundException()
                throw IllegalStateException(err)
            }
            return json
        } finally {
            conn.disconnect()
        }
    }

    // ---- parsers ----

    /**
     * One feed server. Only the non-secret header keys are read from
     * 'direct' (referer / origin / user_agent) — exactly the rule in
     * StreamPlayerActivity.parseServer. A cookie field is NEVER read,
     * and a missing 'direct' object means not native-capable.
     */
    fun parseServer(obj: JSONObject): FeedServerInfo? {
        val id = obj.optString("id", "")
        if (id.isBlank()) return null
        var direct: DirectInfo? = null
        val directObj = obj.optJSONObject("direct")
        if (directObj != null) {
            val directUrl = directObj.optString("url", "")
            if (directUrl.isNotBlank()) {
                val headersObj = directObj.optJSONObject("headers")
                val headers = LinkedHashMap<String, String>()
                if (headersObj != null) {
                    headersObj.optString("referer", "").takeIf { it.isNotBlank() }?.let {
                        headers["referer"] = it
                    }
                    headersObj.optString("origin", "").takeIf { it.isNotBlank() }?.let {
                        headers["origin"] = it
                    }
                    headersObj.optString("user_agent", "").takeIf { it.isNotBlank() }?.let {
                        headers["user_agent"] = it
                    }
                }
                direct = DirectInfo(directUrl, headers)
            }
        }
        val drmObj = obj.optJSONObject("drm")
        return FeedServerInfo(
            id = id,
            name = obj.optString("server_name", "Server").ifBlank { "Server" },
            serverType = obj.optString("server_type", "iframe"),
            direct = direct,
            drmPresent = drmObj?.optBoolean("present", false) ?: false
        )
    }

    private fun parseDetailGoals(arrJson: JSONArray): List<DetailGoal> {
        val out = mutableListOf<DetailGoal>()
        for (i in 0 until arrJson.length()) {
            val g = arrJson.optJSONObject(i) ?: continue
            val player = strOrEmpty(g, "player")
            if (player.isBlank()) continue
            out.add(
                DetailGoal(
                    player = player,
                    minute = minuteText(g),
                    type = strOrEmpty(g, "type"),
                    assist = strOrEmpty(g, "assist")
                )
            )
        }
        return out
    }

    private fun parseFeedGoals(arrJson: JSONArray): List<FeedGoal> {
        val out = mutableListOf<FeedGoal>()
        for (i in 0 until arrJson.length()) {
            val g = arrJson.optJSONObject(i) ?: continue
            val player = strOrEmpty(g, "player")
            if (player.isBlank()) continue
            out.add(FeedGoal(player, minuteText(g)))
        }
        return out
    }

    private fun minuteText(g: JSONObject): String {
        val v = g.opt("minute") ?: return ""
        if (v === JSONObject.NULL) return ""
        return v.toString()
    }

    private fun parsePlayingXi(arrJson: JSONArray): List<PlayingXiPlayer> {
        val out = mutableListOf<PlayingXiPlayer>()
        for (i in 0 until arrJson.length()) {
            val p = arrJson.optJSONObject(i) ?: continue
            val name = strOrEmpty(p, "player_name")
            if (name.isBlank()) continue
            out.add(
                PlayingXiPlayer(
                    teamId = strOrEmpty(p, "team_id"),
                    name = name,
                    role = strOrEmpty(p, "player_role"),
                    formation = strOrEmpty(p, "formation"),
                    formationPlace = intOrNull(p, "formation_place"),
                    jerseyNumber = strOrEmpty(p, "jersey_number"),
                    isBench = boolOrFalse(p, "is_bench"),
                    isCaptain = boolOrFalse(p, "is_captain"),
                    isViceCaptain = boolOrFalse(p, "is_vice_captain"),
                    isWicketKeeper = boolOrFalse(p, "is_wicket_keeper"),
                    image = strOrNull(p, "player_image")
                )
            )
        }
        return out
    }

    private fun parseSubstitutions(arrJson: JSONArray): List<DetailSubstitution> {
        val out = mutableListOf<DetailSubstitution>()
        for (i in 0 until arrJson.length()) {
            val s = arrJson.optJSONObject(i) ?: continue
            val playerOut = strOrEmpty(s, "player_out")
            val playerIn = strOrEmpty(s, "player_in")
            if (playerOut.isBlank() && playerIn.isBlank()) continue
            out.add(
                DetailSubstitution(
                    minute = minuteText(s),
                    playerOut = playerOut,
                    playerIn = playerIn,
                    teamId = strOrEmpty(s, "team_id"),
                    teamName = strOrEmpty(s, "team_name")
                )
            )
        }
        return out
    }

    private fun parseApiScore(obj: JSONObject?): ApiScore? {
        if (obj == null || obj === JSONObject.NULL) return null
        fun entries(name: String): List<ApiScoreEntry> {
            val out = mutableListOf<ApiScoreEntry>()
            val arr = obj.optJSONArray(name) ?: return out
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                val nm = strOrEmpty(e, "name").ifBlank { strOrEmpty(e, "player") }
                if (nm.isBlank()) continue
                val v = strOrEmpty(e, "runs")
                    .ifBlank { strOrEmpty(e, "figures") }
                    .ifBlank { strOrEmpty(e, "score") }
                out.add(ApiScoreEntry(nm, v))
            }
            return out
        }
        return ApiScore(
            status = strOrEmpty(obj, "status"),
            statusInfo = strOrEmpty(obj, "status_info"),
            toss = strOrEmpty(obj, "toss"),
            homeName = strOrEmpty(obj, "home_team"),
            homeScore = strOrEmpty(obj, "home_score"),
            homeOvers = strOrEmpty(obj, "home_overs"),
            awayName = strOrEmpty(obj, "away_team"),
            awayScore = strOrEmpty(obj, "away_score"),
            awayOvers = strOrEmpty(obj, "away_overs"),
            batsmen = entries("batsmen"),
            bowlers = entries("bowlers"),
            lastSyncedAt = strOrEmpty(obj, "last_synced_at"),
            extras = parseExtrasText(obj),
            scorecard = parseScorecard(obj),
            fallOfWickets = parseFallOfWickets(obj)
        )
    }

    /**
     * api_score "extras": a plain string/number, or an object with a
     * "text"/"total" field. Null when absent, blank, or any other
     * shape — extras are shown only when the feed states them.
     */
    private fun parseExtrasText(obj: JSONObject): String? {
        val v = obj.opt("extras") ?: return null
        if (v === JSONObject.NULL) return null
        return when (v) {
            is String -> v.trim().takeIf { it.isNotEmpty() }
            is Number -> v.toString()
            is JSONObject -> v.optString("text", "").trim()
                .ifBlank { v.optString("total", "").trim() }
                .takeIf { it.isNotEmpty() }
            else -> null
        }
    }

    /**
     * api_score "fall_of_wickets": an object keyed by the exact
     * scorecard innings label, each value a list of
     * {score, batsman, fall} in STORED order. Entries with a blank
     * score or batsman are dropped (the website's rule); each kept
     * list is sorted by the numeric fall overs ascending so the
     * line reads 1st to last. Absent/empty/misshapen input yields
     * an empty map — the FoW line stays hidden, gracefully.
     */
    private fun parseFallOfWickets(obj: JSONObject): Map<String, List<FallOfWicket>> {
        val fowObj = obj.optJSONObject("fall_of_wickets") ?: return emptyMap()
        val out = LinkedHashMap<String, List<FallOfWicket>>()
        val keys = fowObj.keys()
        while (keys.hasNext()) {
            val label = keys.next()
            val arr = fowObj.optJSONArray(label) ?: continue
            val entries = mutableListOf<FallOfWicket>()
            for (i in 0 until arr.length()) {
                val row = arr.optJSONObject(i) ?: continue
                val score = rowVal(row, "score")
                val batsman = rowVal(row, "batsman")
                if (score.isBlank() || batsman.isBlank()) continue
                entries.add(FallOfWicket(score, batsman, rowVal(row, "fall")))
            }
            if (entries.isNotEmpty()) {
                // Stable sort: unparseable falls sort last, stored
                // order kept among ties.
                out[label] = entries.sortedBy { fallOvers(it.fall) }
            }
        }
        return out
    }

    /**
     * Leading numeric overs in a fall string ("52.6 ov" -> 52.6),
     * Float.MAX_VALUE when no leading number (website's rule: such
     * entries sort last).
     */
    private fun fallOvers(fall: String): Float {
        val match = Regex("^([0-9]+(?:\\.[0-9]+)?)").find(fall.trim())
        return match?.groupValues?.get(1)?.toFloatOrNull() ?: Float.MAX_VALUE
    }

    /**
     * Parses api_score.scorecard.scorecard: the stored get_events
     * payload nests the innings map one level down
     * (scorecard -> scorecard -> { "Team N INN": [rows] }).
     * Keys are read in feed order and stable-sorted by innings
     * number only. Innings with no player rows are dropped, so an
     * empty map degrades to the flat batsmen/bowlers fallback.
     */
    private fun parseScorecard(apiObj: JSONObject): List<ScorecardInnings> {
        val inner = apiObj.optJSONObject("scorecard")?.optJSONObject("scorecard")
            ?: return emptyList()
        val labels = mutableListOf<String>()
        val keys = inner.keys()
        while (keys.hasNext()) labels.add(keys.next())
        val parsed = labels.mapNotNull { label ->
            parseScorecardInnings(label, inner.optJSONArray(label))
        }
        return parsed.sortedBy { it.inningsNumber }
    }

    private fun parseScorecardInnings(label: String, arr: JSONArray?): ScorecardInnings? {
        if (arr == null) return null
        // "Australia 1 INN" -> team "Australia", number 1,
        // heading "Australia 1st Innings" (website's exact rule).
        val labelMatch = Regex("^(.*?)\\s+(\\d+)\\s+INN$", RegexOption.IGNORE_CASE)
            .find(label.trim())
        val teamName = labelMatch?.groupValues?.get(1)?.trim().orEmpty()
        val number = labelMatch?.groupValues?.get(2)?.toIntOrNull() ?: 0
        val heading = if (labelMatch != null) {
            val ordinal = when (number) {
                1 -> "1st"
                2 -> "2nd"
                3 -> "3rd"
                else -> "${number}th"
            }
            "$teamName $ordinal Innings"
        } else {
            label
        }
        val batsmen = mutableListOf<ScorecardBatsman>()
        val bowlers = mutableListOf<ScorecardBowler>()
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val player = rowVal(row, "player")
            if (player.isBlank()) continue
            when (rowVal(row, "type").lowercase(Locale.US)) {
                "batsman", "batsmen" -> parseScorecardBatsman(row, player)?.let { batsmen.add(it) }
                "bowler", "bowlers" -> parseScorecardBowler(row, player)?.let { bowlers.add(it) }
                else -> Unit
            }
        }
        if (batsmen.isEmpty() && bowlers.isEmpty()) return null
        var runsSum = 0
        var dismissed = 0
        for (b in batsmen) {
            runsSum += b.runs.toIntOrNull() ?: 0
            if (b.isOut) dismissed++
        }
        return ScorecardInnings(
            label = label,
            heading = heading,
            teamName = teamName,
            inningsNumber = number,
            batsmen = batsmen,
            bowlers = bowlers,
            totalRuns = runsSum,
            wicketsFallen = dismissed
        )
    }

    private fun parseScorecardBatsman(row: JSONObject, player: String): ScorecardBatsman? {
        val status = rowVal(row, "status")
        // Website's exact rule: a status that is not "not out" /
        // "batting" means out; "not out" stays as the muted line.
        val isOut = status.isNotEmpty() &&
            status.lowercase(Locale.US) !in setOf("not out", "notout", "batting", "*")
        val dismissal = when {
            isOut -> status
            status.isNotEmpty() -> "not out"
            else -> ""
        }
        val runs = rowVal(row, "R").ifBlank { "0" }
        val balls = rowVal(row, "B").ifBlank { "0" }
        var sr = rowVal(row, "SR")
        if (sr.isBlank()) {
            // Website derives SR from R/B when the feed omits it.
            val r = runs.toDoubleOrNull()
            val b = balls.toDoubleOrNull()
            sr = if (r != null && b != null && b > 0) {
                "%.2f".format(Locale.US, r / b * 100)
            } else {
                "-"
            }
        }
        return ScorecardBatsman(
            name = player,
            dismissal = dismissal,
            isOut = isOut,
            runs = runs,
            balls = balls,
            fours = rowVal(row, "4s").ifBlank { "0" },
            sixes = rowVal(row, "6s").ifBlank { "0" },
            strikeRate = sr
        )
    }

    private fun parseScorecardBowler(row: JSONObject, player: String): ScorecardBowler? {
        val overs = rowVal(row, "O")
        val maidens = rowVal(row, "M")
        val runs = rowVal(row, "R")
        val wickets = rowVal(row, "W")
        if (overs.isBlank() && maidens.isBlank() && runs.isBlank() && wickets.isBlank()) return null
        var econ = rowVal(row, "ER")
        if (econ.isBlank()) {
            // Website derives economy from overs/runs when omitted.
            val parts = overs.split(".")
            val balls = (parts.getOrNull(0)?.toIntOrNull() ?: 0) * 6 +
                (parts.getOrNull(1)?.toIntOrNull() ?: 0)
            val r = runs.toDoubleOrNull()
            econ = if (balls > 0 && r != null) "%.2f".format(Locale.US, r * 6 / balls) else "-"
        }
        return ScorecardBowler(
            name = player,
            overs = overs.ifBlank { "0" },
            maidens = maidens.ifBlank { "0" },
            runs = runs.ifBlank { "0" },
            wickets = wickets.ifBlank { "0" },
            economy = econ
        )
    }

    /** One scorecard row field: JSON null/number/string all read as text. */
    private fun rowVal(row: JSONObject, name: String): String {
        val v = row.opt(name) ?: return ""
        if (v === JSONObject.NULL) return ""
        return v.toString().trim()
    }

    private fun parseNotices(root: JSONObject, position: String): List<SponsorNotice> {
        val noticesObj = root.optJSONObject("sponsor_notices") ?: return emptyList()
        val arr = noticesObj.optJSONArray(position) ?: return emptyList()
        val out = mutableListOf<SponsorNotice>()
        for (i in 0 until arr.length()) {
            val n = arr.optJSONObject(i) ?: continue
            out.add(
                SponsorNotice(
                    title = strOrEmpty(n, "title"),
                    content = strOrEmpty(n, "content"),
                    displayType = strOrEmpty(n, "display_type"),
                    textColor = strOrNull(n, "text_color"),
                    backgroundColor = strOrNull(n, "background_color")
                )
            )
        }
        return out
    }

    private fun parseSettings(obj: JSONObject?): DetailSettings {
        if (obj == null) return DetailSettings(120, false, null, false)
        val interval = intOrNull(obj, "api_sync_interval_seconds") ?: 120
        return DetailSettings(
            pollIntervalSeconds = interval,
            defaultIframeEnabled = boolOrFalse(obj, "default_iframe_enabled"),
            defaultIframeUrl = strOrNull(obj, "default_iframe_url"),
            maintenanceMode = boolOrFalse(obj, "maintenance_mode")
        )
    }

    /** One innings row from poll.php (same shape as feed_enrich). */
    fun parseInningsRow(inn: JSONObject): FeedInnings? {
        val batObj = inn.optJSONObject("batting_team")
        val battingTeam = if (batObj != null) {
            val nm = strOrEmpty(batObj, "name")
            FeedTeam(
                name = nm,
                shortName = strOrEmpty(batObj, "short_name"),
                logoUrl = strOrNull(batObj, "logo_url"),
                logoBackgroundColor = strOrNull(batObj, "logo_background_color"),
                initials = strOrNull(batObj, "initials") ?: HomeFeed.initialsOf(nm)
            )
        } else {
            val nm = strOrEmpty(inn, "batting_team_name")
            FeedTeam(
                name = nm,
                shortName = strOrEmpty(inn, "batting_team_short"),
                logoUrl = strOrNull(inn, "batting_team_logo"),
                logoBackgroundColor = strOrNull(inn, "batting_team_logo_bg"),
                initials = HomeFeed.initialsOf(nm)
            )
        }
        val oversRaw = inn.opt("overs")
        val oversFormatted = strOrNull(inn, "overs_formatted") ?: when (oversRaw) {
            null, JSONObject.NULL -> null
            else -> HomeFeed.formatOvers(oversRaw.toString())
        }
        return FeedInnings(
            inningsNumber = intOrNull(inn, "innings_number") ?: 0,
            runs = intOrNull(inn, "runs") ?: 0,
            wickets = intOrNull(inn, "wickets") ?: 0,
            oversFormatted = oversFormatted,
            declared = boolOrFalse(inn, "declared"),
            isCurrent = boolOrFalse(inn, "is_current"),
            extras = intOrNull(inn, "extras") ?: 0,
            battingTeam = battingTeam
        )
    }

    private fun parseScoreParts(obj: JSONObject?): FeedScoreParts? {
        if (obj == null || obj === JSONObject.NULL) return null
        val score = strOrNull(obj, "score") ?: return null
        return FeedScoreParts(
            score = score,
            overs = strOrNull(obj, "overs"),
            oversFormatted = strOrNull(obj, "overs_formatted")
        )
    }

    // ---- null-safe readers (DB ints/bools arrive as JSON numbers) ----

    internal fun strOrNull(obj: JSONObject, name: String): String? {
        val v = obj.opt(name) ?: return null
        if (v === JSONObject.NULL) return null
        val s = v.toString()
        return if (s.isBlank()) null else s
    }

    internal fun strOrEmpty(obj: JSONObject, name: String): String = strOrNull(obj, name) ?: ""

    internal fun boolOrFalse(obj: JSONObject, name: String): Boolean {
        val v = obj.opt(name) ?: return false
        return when (v) {
            is Boolean -> v
            is Number -> v.toInt() != 0
            is String -> v == "1" || v.equals("true", ignoreCase = true)
            else -> false
        }
    }

    internal fun intOrNull(obj: JSONObject, name: String): Int? {
        val v = obj.opt(name) ?: return null
        if (v === JSONObject.NULL) return null
        return when (v) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull()
            else -> null
        }
    }

    internal fun longOrNull(obj: JSONObject, name: String): Long? {
        val v = obj.opt(name) ?: return null
        if (v === JSONObject.NULL) return null
        return when (v) {
            is Number -> v.toLong()
            is String -> v.toLongOrNull()
            else -> null
        }
    }
}
