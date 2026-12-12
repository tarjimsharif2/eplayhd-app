package net.eplayhd.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Html
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.chip.ChipGroup
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import java.util.Locale

/**
 * Match info section shown BELOW the video in StreamPlayerActivity
 * (portrait), in website order: header card, server selector,
 * sponsor notices, football tabs (pitch / goals / substitutions),
 * cricket scorecard + API live score + Playing XI, points-table
 * button. Every section mirrors pages/match.php + the shared
 * renderers in index.php, fed by the read-only feed on
 * my.eplayhd.net (match.php / poll.php / match-servers.php). All
 * fetches go through the same CaptureGuard guarded path as the
 * home feed: when capture tools are active the section shows the
 * plain block message and never falls back silently.
 *
 * Playback lives in the host (StreamPlayerActivity, direct-only,
 * as before): server chips switch servers through the host
 * callback, the default-iframe chip and the points-table button
 * ask the host to open a URL in the WebView, and the host's own
 * fallback result (no native playback possible) is untouched.
 */
class MatchDetailSection(
    private val activity: AppCompatActivity,
    private val root: View,
    private val callbacks: Callbacks
) {

    /** Host callbacks (StreamPlayerActivity): server switching,
     * WebView jumps (points table / default iframe), close. */
    interface Callbacks {
        fun onServerSelected(serverId: String)
        fun onOpenInWebView(url: String)
        fun onClose()
    }

    private var slug: String = ""
    private var webUrl: String = ""

    private var detailData: MatchDetailData? = null
    private var match: FeedMatch? = null
    private var detailGoalsA: List<DetailGoal> = emptyList()
    private var detailGoalsB: List<DetailGoal> = emptyList()
    private var substitutions: List<DetailSubstitution> = emptyList()
    private var playingXi: List<PlayingXiPlayer> = emptyList()
    private var apiScore: ApiScore? = null
    private var apiScoreEnabled: Boolean = false
    private var hasPointsTable: Boolean = false

    /**
     * Scorecard innings the user expanded, by raw feed label.
     * Until the user toggles a bar, the last (current) innings is
     * expanded by default; once touched, the set is the user's
     * choice and survives refetches while its labels still exist.
     */
    private val expandedScorecardLabels = LinkedHashSet<String>()
    private var scorecardExpandTouched: Boolean = false

    private var servers: List<FeedServerInfo> = emptyList()
    private var activeServerId: String = ""
    private var selectedServerId: String = ""
    private var defaultIframe: DefaultIframe? = null
    private var serversLoaded: Boolean = false

    private var pollIntervalSeconds: Int = 120
    private var pollSeq: Int = 0
    private var previousLineupBadge: Boolean = false
    private var lineupRefetchDone: Boolean = false
    private var completedFinalRefreshDone: Boolean = false
    private var secondsCounter: Int = 0
    private var currentTab: Int = 0
    /** Playing XI / squad team switch selection (0 = team A, 1 = team B).
     * Kept across poll re-renders so a tap survives refetches, like the
     * website's tab state; the website defaults to the first team. */
    private var xiSelectedTeam: Int = 0
    private var loadSeq: Int = 0
    private var detailDone: Boolean = false
    private var serversDone: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val tickRunnable = object : Runnable {
        override fun run() {
            tickClock()
            mainHandler.postDelayed(this, 1000)
        }
    }
    private val pollRunnable = object : Runnable {
        override fun run() {
            runPoll()
        }
    }

    // ---- views ----
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var loadingView: View
    private lateinit var errorView: View
    private lateinit var errorText: TextView
    private lateinit var notFoundView: View
    private lateinit var contentView: View

    /**
     * Bind views and start loading. Called once by the host (the
     * player activity) after inflating the detail layout below the
     * video.
     */
    fun start(slug: String, webUrl: String) {
        this.slug = slug
        this.webUrl = webUrl

        swipeRefresh = root.findViewById(R.id.detailSwipeRefresh)
        loadingView = root.findViewById(R.id.detailLoadingView)
        errorView = root.findViewById(R.id.detailErrorView)
        errorText = root.findViewById(R.id.detailErrorText)
        notFoundView = root.findViewById(R.id.detailNotFoundView)
        contentView = root.findViewById(R.id.detailContent)

        root.findViewById<Button>(R.id.detailRetryButton).setOnClickListener { loadAll() }
        root.findViewById<Button>(R.id.detailHomeButton).setOnClickListener { callbacks.onClose() }

        // Discreet escape hatch at the bottom of the detail content:
        // the ONE "Open in web view" affordance. It lives inside
        // detailContent, so it never shows on 404/error states.
        root.findViewById<TextView>(R.id.detailOpenWebViewButton).apply {
            visibility = if (webUrl.isNotBlank()) View.VISIBLE else View.GONE
            setOnClickListener { finishWithFallback() }
        }

        // Card backgrounds (Stitch surface + outline), as the home card.
        val cardBg = roundedBg(
            COLOR_SURFACE_CONTAINER, dp(16).toFloat(), COLOR_OUTLINE_VARIANT, dp(1)
        )
        root.findViewById<View>(R.id.detailHeaderCard).background = cardBg
        root.findViewById<View>(R.id.detailPlayerCard).background = cardBg
        root.findViewById<View>(R.id.detailApiScoreCard).background = cardBg
        root.findViewById<View>(R.id.detailFootballCard).background = cardBg
        root.findViewById<View>(R.id.detailXiCard).background = cardBg
        root.findViewById<View>(R.id.detailInningsCard).background = cardBg

        swipeRefresh.setColorSchemeColors(ContextCompat.getColor(activity, R.color.primary))
        swipeRefresh.setOnRefreshListener { loadAll() }

        root.findViewById<Button>(R.id.detailTabLineups).setOnClickListener { selectTab(0) }
        root.findViewById<Button>(R.id.detailTabGoals).setOnClickListener { selectTab(1) }
        root.findViewById<Button>(R.id.detailTabSubs).setOnClickListener { selectTab(2) }

        if (slug.isBlank()) {
            showNotFound()
        } else {
            loadAll()
        }
    }

    /** Host is visible: tick the clock and poll for live updates. */
    fun onResume() {
        mainHandler.post(tickRunnable)
        schedulePoll()
    }

    /** Host is hidden: stop the clock tick and polling. */
    fun onPause() {
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.removeCallbacks(pollRunnable)
        pollSeq++
    }

    /** Host is going away: stop all callbacks for good. */
    fun onDestroy() {
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.removeCallbacks(pollRunnable)
        pollSeq++
        loadSeq++
    }

    // ---- loading ----

    private fun loadAll() {
        val seq = ++loadSeq
        detailDone = false
        serversDone = false
        lineupRefetchDone = false
        completedFinalRefreshDone = false
        if (detailData == null) {
            loadingView.visibility = View.VISIBLE
            errorView.visibility = View.GONE
            notFoundView.visibility = View.GONE
            contentView.visibility = View.GONE
        }
        root.findViewById<TextView>(R.id.detailServersLoadingText).apply {
            visibility = View.VISIBLE
            text = "Finding servers…"
        }
        root.findViewById<View>(R.id.detailServerScroll).visibility = View.VISIBLE
        MatchDetailFeed.fetchDetail(activity, slug) { result ->
            if (seq != loadSeq || activity.isFinishing || activity.isDestroyed) return@fetchDetail
            detailDone = true
            maybeStopRefresh()
            result.onSuccess { data ->
                onDetailLoaded(data)
            }.onFailure { ex ->
                if (detailData == null) {
                    if (ex is MatchNotFoundException) {
                        showNotFound()
                    } else {
                        showError(ex)
                    }
                } else {
                    Toast.makeText(
                        activity, "Couldn't refresh — showing the last loaded match.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        MatchDetailFeed.fetchServers(activity, slug) { result ->
            if (seq != loadSeq || activity.isFinishing || activity.isDestroyed) return@fetchServers
            serversDone = true
            maybeStopRefresh()
            result.onSuccess { data ->
                servers = data.servers
                activeServerId = data.activeServerId
                defaultIframe = data.defaultIframe
                serversLoaded = true
                if (selectedServerId.isBlank()) {
                    selectedServerId = activeServerId.ifBlank { servers.firstOrNull()?.id.orEmpty() }
                }
                renderServers()
            }.onFailure { ex ->
                root.findViewById<TextView>(R.id.detailServersLoadingText).apply {
                    visibility = View.VISIBLE
                    text = if (ex is CaptureBlockedException) {
                        CaptureGuard.BLOCK_MESSAGE
                    } else {
                        "Could not load servers. Pull to refresh and try again."
                    }
                }
                root.findViewById<View>(R.id.detailServerScroll).visibility = View.GONE
            }
        }
    }

    private fun maybeStopRefresh() {
        if (detailDone && serversDone) swipeRefresh.isRefreshing = false
    }

    private fun onDetailLoaded(data: MatchDetailData) {
        detailData = data
        val m = data.match
        if (m == null) {
            showNotFound()
            return
        }
        if (data.settings.maintenanceMode) {
            loadingView.visibility = View.GONE
            contentView.visibility = View.GONE
            notFoundView.visibility = View.GONE
            errorView.visibility = View.VISIBLE
            errorText.text = "ePlayHD is under maintenance."
            return
        }
        match = m
        previousLineupBadge = m.lineupAnnouncedBadge
        detailGoalsA = data.goalsA
        detailGoalsB = data.goalsB
        substitutions = data.substitutions
        playingXi = data.playingXi
        apiScore = data.apiScore
        apiScoreEnabled = data.apiScoreEnabled
        hasPointsTable = data.hasPointsTable
        pollIntervalSeconds = data.settings.pollIntervalSeconds
        secondsCounter = 0
        loadingView.visibility = View.GONE
        errorView.visibility = View.GONE
        notFoundView.visibility = View.GONE
        contentView.visibility = View.VISIBLE
        renderAll()
        schedulePoll()
    }

    private fun showNotFound() {
        loadingView.visibility = View.GONE
        errorView.visibility = View.GONE
        contentView.visibility = View.GONE
        swipeRefresh.isRefreshing = false
        notFoundView.visibility = View.VISIBLE
    }

    private fun showError(ex: Throwable) {
        loadingView.visibility = View.GONE
        contentView.visibility = View.GONE
        notFoundView.visibility = View.GONE
        swipeRefresh.isRefreshing = false
        errorView.visibility = View.VISIBLE
        errorText.text = if (ex is CaptureBlockedException) {
            CaptureGuard.BLOCK_MESSAGE
        } else {
            "Could not load this match. Check your connection and try again."
        }
    }

    // ---- polling ----

    private fun schedulePoll() {
        mainHandler.removeCallbacks(pollRunnable)
        val m = match ?: return
        if (detailData == null) return
        if (m.effectiveStatus == "completed") return
        val intervalMs = run {
            val s = pollIntervalSeconds
            if (s <= 0) 30_000L else s * 1000L
        }
        mainHandler.postDelayed(pollRunnable, intervalMs)
    }

    private fun runPoll() {
        val m = match ?: return
        if (m.effectiveStatus == "completed") return
        val seq = ++pollSeq
        val id = m.id
        MatchDetailFeed.fetchPoll(activity, id) { result ->
            if (seq != pollSeq || activity.isFinishing || activity.isDestroyed) {
                schedulePoll()
                return@fetchPoll
            }
            result.onSuccess { poll -> applyPoll(poll) }.onFailure {
                // A failed poll never clears the page; retry next round.
            }
            schedulePoll()
        }
    }

    private fun applyPoll(poll: PollData) {
        val m = match ?: return
        val wasCompleted = m.effectiveStatus == "completed"
        val wasBadge = previousLineupBadge
        val updated = m.copy(
            effectiveStatus = poll.effectiveStatus,
            scoreA = poll.scoreA,
            scoreB = poll.scoreB,
            scoreAParts = poll.scoreAParts,
            scoreBParts = poll.scoreBParts,
            matchMinute = poll.matchMinute,
            isHalfTime = poll.isHalfTime,
            isStumps = poll.isStumps,
            resultText = poll.resultText,
            resultMargin = poll.resultMargin,
            tossWinnerName = poll.tossWinnerName,
            tossDecision = poll.tossDecision,
            goalsA = poll.goalsA,
            goalsB = poll.goalsB,
            lineupAnnouncedBadge = poll.lineupAnnouncedBadge,
            innings = poll.innings
        )
        match = updated
        detailGoalsA = poll.detailGoalsA
        detailGoalsB = poll.detailGoalsB
        previousLineupBadge = poll.lineupAnnouncedBadge
        secondsCounter = 0
        renderHeader()
        renderGoalsTab()
        renderInnings()
        if (!wasBadge && poll.lineupAnnouncedBadge && !lineupRefetchDone) {
            // Lineups arrived: one full refetch for the XI rows.
            lineupRefetchDone = true
            refreshDetailOnly()
        }
        if (!wasCompleted && poll.effectiveStatus == "completed" && !completedFinalRefreshDone) {
            // One final refresh, then polling stops (schedulePoll
            // returns early for completed matches).
            completedFinalRefreshDone = true
            refreshDetailOnly()
        }
    }

    /** Full match.php refetch without touching the server list. */
    private fun refreshDetailOnly() {
        val seq = ++loadSeq
        detailDone = false
        MatchDetailFeed.fetchDetail(activity, slug) { result ->
            if (seq != loadSeq || activity.isFinishing || activity.isDestroyed) return@fetchDetail
            detailDone = true
            maybeStopRefresh()
            result.onSuccess { data ->
                // Keep the poll-updated match row: the refetch only
                // refreshes the detail-only extras (XI, subs, notices).
                val current = match
                detailGoalsA = data.goalsA
                detailGoalsB = data.goalsB
                substitutions = data.substitutions
                playingXi = data.playingXi
                apiScore = data.apiScore
                apiScoreEnabled = data.apiScoreEnabled
                hasPointsTable = data.hasPointsTable
                detailData = data.copy(match = current ?: data.match)
                renderAll()
            }.onFailure {
                // Extras stay as they were; the header is already fresh.
            }
        }
    }

    // ---- 1s clock tick (countdown boxes + football minute) ----

    private fun tickClock() {
        val m = match ?: return
        secondsCounter = (secondsCounter + 1) % 60
        val countdownBoxes = root.findViewById<View>(R.id.detailCountdownBoxes)
        if (countdownBoxes.visibility == View.VISIBLE && m.startTs != null) {
            val diff = (m.startTs - System.currentTimeMillis() / 1000).coerceAtLeast(0)
            root.findViewById<TextView>(R.id.detailCdH).text =
                "%02d".format(Locale.US, diff / 3600)
            root.findViewById<TextView>(R.id.detailCdM).text =
                "%02d".format(Locale.US, (diff % 3600) / 60)
            root.findViewById<TextView>(R.id.detailCdS).text =
                "%02d".format(Locale.US, diff % 60)
        }
        val centerPill = root.findViewById<TextView>(R.id.detailCenterPill)
        if (centerPill.visibility == View.VISIBLE &&
            m.isFootball && m.effectiveStatus == "live" &&
            !m.isHalfTime && m.matchMinute != null
        ) {
            centerPill.text = "${m.matchMinute}′:${"%02d".format(Locale.US, secondsCounter)}"
        }
    }

    // ---- rendering ----

    private fun renderAll() {
        renderHeader()
        renderNotices(
            root.findViewById(R.id.detailNoticesBeforeStream),
            detailData?.noticesBeforeStream.orEmpty()
        )
        renderServers()
        renderNotices(
            root.findViewById(R.id.detailNoticesBeforeServers),
            detailData?.noticesBeforeServers.orEmpty()
        )
        renderApiScore()
        renderNotices(
            root.findViewById(R.id.detailNoticesBeforeScoreboard),
            detailData?.noticesBeforeScoreboard.orEmpty()
        )
        renderFootballSection()
        renderPointsButton()
        renderXiSection()
        renderInnings()
    }

    private fun renderHeader() {
        val m = match ?: return
        val data = detailData
        val ctx = activity
        val primary = ContextCompat.getColor(ctx, R.color.primary)
        val onSurface = ContextCompat.getColor(ctx, R.color.text_primary)

        val tourn = m.tournament
        root.findViewById<TextView>(R.id.detailTournamentName).text =
            if (tourn != null && tourn.name.isNotBlank()) tourn.name else m.sportNameResolved
        val logoVisible = tourn != null && !tourn.logoUrl.isNullOrBlank()
        root.findViewById<View>(R.id.detailTournLogoWrap).visibility =
            if (logoVisible) View.VISIBLE else View.GONE
        // No end padding: the logo tile is in-flow at the left of the
        // title row now (website structure), not overlaid top-right.
        if (logoVisible) {
            root.findViewById<View>(R.id.detailTournLogoWrap).background = roundedBg(
                logoTileBg(tourn!!.logoBackgroundColor, Color.parseColor("#1E293B")),
                dp(12).toFloat(), COLOR_OUTLINE_VARIANT, dp(1)
            )
            ImageLoader.load(
                tourn.logoUrl,
                root.findViewById(R.id.detailTournLogo),
                root.findViewById(R.id.detailTournInitials),
                tourn.initials, 128
            )
        }
        val seasonParts = mutableListOf<String>()
        if (tourn != null && !tourn.season.isNullOrBlank()) seasonParts.add(tourn.season)
        if (m.matchNumberLabel.isNotBlank()) seasonParts.add(m.matchNumberLabel)
        val seasonLine = seasonParts.joinToString(" • ")
        val seasonRow = root.findViewById<View>(R.id.detailSeasonRow)
        if (seasonLine.isBlank()) {
            seasonRow.visibility = View.GONE
        } else {
            seasonRow.visibility = View.VISIBLE
            root.findViewById<TextView>(R.id.detailSeasonText).text = seasonLine
        }

        root.findViewById<View>(R.id.detailSportPill).background = roundedBg(
            COLOR_SURFACE_CONTAINER_HIGH, 999f, COLOR_OUTLINE_VARIANT, dp(1)
        )
        root.findViewById<TextView>(R.id.detailSportPillText).text = m.sportNameResolved
        root.findViewById<View>(R.id.detailLineupBadge).visibility =
            if (m.lineupAnnouncedBadge) View.VISIBLE else View.GONE

        // Test Day N badge (home-card rule: cricket Test, not upcoming).
        val fmtKey = m.matchFormat.lowercase().replace(' ', '_').replace('-', '_')
        val dayBadge = root.findViewById<TextView>(R.id.detailTestDayBadge)
        if (m.isCricket && fmtKey == "test" && m.effectiveStatus != "upcoming") {
            dayBadge.visibility = View.VISIBLE
            dayBadge.text = "Day ${effectiveTestDay(data, m) ?: 1}"
            val gradient = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#F59E0B"), Color.parseColor("#EA580C"))
            )
            gradient.cornerRadius = 999f
            dayBadge.background = gradient
            dayBadge.setTextColor(Color.WHITE)
        } else {
            dayBadge.visibility = View.GONE
        }

        // Badges row shows only when at least one badge shows; the row
        // itself is in-flow below the title row.
        root.findViewById<View>(R.id.detailBadgesRow).visibility =
            if (root.findViewById<View>(R.id.detailLineupBadge).visibility == View.VISIBLE ||
                dayBadge.visibility == View.VISIBLE
            ) View.VISIBLE else View.GONE

        root.findViewById<View>(R.id.detailLogoWrapA).background = roundedBg(
            logoTileBg(m.teamA.logoBackgroundColor, Color.parseColor("#1E293B")),
            dp(8).toFloat(), COLOR_OUTLINE_VARIANT, dp(1)
        )
        root.findViewById<View>(R.id.detailLogoWrapB).background = roundedBg(
            logoTileBg(m.teamB.logoBackgroundColor, Color.parseColor("#1E293B")),
            dp(8).toFloat(), COLOR_OUTLINE_VARIANT, dp(1)
        )
        ImageLoader.load(
            m.teamA.logoUrl, root.findViewById(R.id.detailLogoA),
            root.findViewById(R.id.detailInitialsA), m.teamA.initials
        )
        ImageLoader.load(
            m.teamB.logoUrl, root.findViewById(R.id.detailLogoB),
            root.findViewById(R.id.detailInitialsB), m.teamB.initials
        )
        root.findViewById<TextView>(R.id.detailNameA).text = m.teamA.name
        root.findViewById<TextView>(R.id.detailNameB).text = m.teamB.name

        // Header scores: manual-scoreboard rule hides them for
        // manual-source matches unless the admin opted in. Website
        // card rule (render_match_card): Tests never show the big
        // per-team totals under the names — the innings lines below
        // are the score display.
        val showScores = data?.showHeaderScores ?: m.showScores
        val showA = showScores && m.scoreAParts != null && fmtKey != "test"
        val showB = showScores && m.scoreBParts != null && fmtKey != "test"
        val scoreTextA = root.findViewById<TextView>(R.id.detailScoreTextA)
        val oversTextA = root.findViewById<TextView>(R.id.detailOversTextA)
        val scoreTextB = root.findViewById<TextView>(R.id.detailScoreTextB)
        val oversTextB = root.findViewById<TextView>(R.id.detailOversTextB)
        scoreTextA.visibility = if (showA) View.VISIBLE else View.GONE
        oversTextA.visibility =
            if (showA && m.scoreAParts?.oversFormatted != null) View.VISIBLE else View.GONE
        scoreTextB.visibility = if (showB) View.VISIBLE else View.GONE
        oversTextB.visibility =
            if (showB && m.scoreBParts?.oversFormatted != null) View.VISIBLE else View.GONE
        if (showA) {
            scoreTextA.text = m.scoreAParts!!.score
            scoreTextA.setTextColor(onSurface)
            oversTextA.text = "(${m.scoreAParts.oversFormatted} ov)"
        }
        if (showB) {
            scoreTextB.text = m.scoreBParts!!.score
            scoreTextB.setTextColor(onSurface)
            oversTextB.text = "(${m.scoreBParts.oversFormatted} ov)"
        }

        // Centre column: exactly one block visible (mirror the card).
        val centerScore = root.findViewById<TextView>(R.id.detailCenterScore)
        val centerPill = root.findViewById<TextView>(R.id.detailCenterPill)
        val startsInLabel = root.findViewById<View>(R.id.detailStartsInLabel)
        val countdownBoxes = root.findViewById<View>(R.id.detailCountdownBoxes)
        val resultCenterText = root.findViewById<TextView>(R.id.detailResultCenterText)
        val vsBadge = root.findViewById<View>(R.id.detailVsBadge)
        centerScore.visibility = View.GONE
        centerPill.visibility = View.GONE
        startsInLabel.visibility = View.GONE
        countdownBoxes.visibility = View.GONE
        resultCenterText.visibility = View.GONE
        vsBadge.visibility = View.GONE
        val isFootballScore = m.isFootball &&
            (m.effectiveStatus == "live" || m.effectiveStatus == "completed")
        val resultLine = if (!m.resultText.isNullOrBlank()) {
            if (!m.resultMargin.isNullOrBlank()) "${m.resultText} by ${m.resultMargin}" else m.resultText
        } else {
            null
        }
        var showResultBelow = false
        when {
            isFootballScore -> {
                centerScore.visibility = View.VISIBLE
                centerScore.text = "${m.scoreA ?: "0"} : ${m.scoreB ?: "0"}"
                centerPill.visibility = View.VISIBLE
                if (m.effectiveStatus == "completed") {
                    centerPill.text = "FT"
                    centerPill.background = roundedBg(Color.parseColor("#334155"), 999f)
                    centerPill.setTextColor(Color.WHITE)
                } else if (m.isHalfTime) {
                    centerPill.text = "HT"
                    centerPill.background = roundedBg(Color.parseColor("#DC2626"), 999f)
                    centerPill.setTextColor(Color.WHITE)
                } else {
                    centerPill.background = roundedBg(COLOR_SURFACE_CONTAINER_HIGH, 999f)
                    centerPill.setTextColor(primary)
                }
                showResultBelow = m.effectiveStatus == "completed" && resultLine != null
            }
            m.effectiveStatus == "upcoming" -> {
                val diff = m.startTs?.let { it - System.currentTimeMillis() / 1000 }
                if (diff != null && diff > 0 && diff <= 48L * 3600L) {
                    startsInLabel.visibility = View.VISIBLE
                    countdownBoxes.visibility = View.VISIBLE
                    root.findViewById<TextView>(R.id.detailCdH).typeface = Typeface.MONOSPACE
                    root.findViewById<TextView>(R.id.detailCdM).typeface = Typeface.MONOSPACE
                    root.findViewById<TextView>(R.id.detailCdS).typeface = Typeface.MONOSPACE
                    root.findViewById<View>(R.id.detailCdH).background = roundedBg(
                        COLOR_SURFACE_CONTAINER_HIGH, dp(8).toFloat(),
                        COLOR_OUTLINE_VARIANT, dp(1)
                    )
                    root.findViewById<View>(R.id.detailCdM).background = roundedBg(
                        COLOR_SURFACE_CONTAINER_HIGH, dp(8).toFloat(),
                        COLOR_OUTLINE_VARIANT, dp(1)
                    )
                    root.findViewById<View>(R.id.detailCdS).background = roundedBg(
                        COLOR_SURFACE_CONTAINER_HIGH, dp(8).toFloat(),
                        COLOR_OUTLINE_VARIANT, dp(1)
                    )
                    centerScore.typeface = Typeface.MONOSPACE
                    centerPill.typeface = Typeface.MONOSPACE
                    tickClock()
                } else {
                    vsBadge.visibility = View.VISIBLE
                }
            }
            m.effectiveStatus == "completed" && m.isCricket && resultLine != null -> {
                resultCenterText.visibility = View.VISIBLE
                resultCenterText.text = resultLine
            }
            else -> {
                vsBadge.visibility = View.VISIBLE
            }
        }
        root.findViewById<View>(R.id.detailVsBadge).background = ovalBg(COLOR_SURFACE_CONTAINER_HIGH)

        // Football goals grid in the header (either team has goals).
        val scorersRow = root.findViewById<LinearLayout>(R.id.detailScorersRow)
        val scorersA = root.findViewById<LinearLayout>(R.id.detailScorersA)
        val scorersB = root.findViewById<LinearLayout>(R.id.detailScorersB)
        scorersA.removeAllViews()
        scorersB.removeAllViews()
        if (!isFootballScore || (m.goalsA.isEmpty() && m.goalsB.isEmpty())) {
            scorersRow.visibility = View.GONE
        } else {
            scorersRow.visibility = View.VISIBLE
            for (goal in m.goalsA) scorersA.addView(goalText(goal, onSurface, leftAligned = true))
            for (goal in m.goalsB) scorersB.addView(goalText(goal, onSurface, leftAligned = false))
            scorersA.visibility = if (m.goalsA.isEmpty()) View.INVISIBLE else View.VISIBLE
            scorersB.visibility = if (m.goalsB.isEmpty()) View.INVISIBLE else View.VISIBLE
        }

        // Toss line (cricket only, site card rule). The match-level
        // columns are null for API imports, so the website's toss
        // sentence (feed toss_text / api_score.toss) is parsed the
        // same way as on the home card.
        val tossText = root.findViewById<TextView>(R.id.detailTossText)
        val toss = if (m.isCricket) resolveToss(m) else null
        if (toss != null) {
            tossText.visibility = View.VISIBLE
            val decision = if (toss.second.equals("bat", ignoreCase = true)) "Bat" else "Bowl"
            tossText.text = "${toss.first} elected to $decision"
        } else {
            tossText.visibility = View.GONE
        }

        val resultText = root.findViewById<TextView>(R.id.detailResultText)
        if (showResultBelow) {
            resultText.visibility = View.VISIBLE
            resultText.text = resultLine
        } else {
            resultText.visibility = View.GONE
        }

        val venueRow = root.findViewById<View>(R.id.detailVenueRow)
        if (m.venue.isBlank()) {
            venueRow.visibility = View.GONE
        } else {
            venueRow.visibility = View.VISIBLE
            root.findViewById<TextView>(R.id.detailVenueText).text = m.venue
        }
        val timePart = formatClockTime(m.startTs).ifBlank { data?.matchTime.orEmpty() }
        val dateTimeText = root.findViewById<TextView>(R.id.detailDateTimeText)
        val dateLabel = m.dateLabel.ifBlank { data?.matchDate.orEmpty() }
        if (dateLabel.isBlank() && timePart.isBlank()) {
            dateTimeText.visibility = View.GONE
        } else {
            dateTimeText.visibility = View.VISIBLE
            val sb = SpannableStringBuilder()
            val muted = ContextCompat.getColor(ctx, R.color.text_secondary)
            if (dateLabel.isNotBlank()) {
                sb.append("📅 ")
                val start = sb.length
                sb.append(dateLabel)
                sb.setSpan(ForegroundColorSpan(primary), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (timePart.isNotBlank()) {
                if (sb.isNotEmpty()) {
                    val start = sb.length
                    sb.append(" • ")
                    sb.setSpan(ForegroundColorSpan(muted), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                sb.append("🕐 ")
                val start = sb.length
                sb.append(timePart)
                sb.setSpan(ForegroundColorSpan(muted), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (m.startTs != null) {
                    val tzStart = sb.length
                    sb.append(" (${tzOffsetLabel(m.startTs)})")
                    sb.setSpan(ForegroundColorSpan(primary), tzStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            dateTimeText.text = sb
        }

        applyStatusBadge(root.findViewById(R.id.detailStatusBadge), m.effectiveStatus, m.isStumps)
    }

    private fun goalText(goal: FeedGoal, textColor: Int, leftAligned: Boolean): TextView {
        val minute = if (goal.minute.isBlank()) "" else " ${goal.minute}′"
        return TextView(activity).apply {
            text = if (leftAligned) "⚽ ${goal.player}$minute" else "${goal.player}$minute ⚽"
            textSize = 10f
            setTextColor(textColor)
            gravity = if (leftAligned) Gravity.START else Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
    }

    // ---- sponsor notices ----

    private fun renderNotices(container: LinearLayout, notices: List<SponsorNotice>) {
        container.removeAllViews()
        if (notices.isEmpty()) {
            container.visibility = View.GONE
            return
        }
        container.visibility = View.VISIBLE
        for (notice in notices) {
            val bg = parseColorSafe(notice.backgroundColor, COLOR_SURFACE_CONTAINER)
            val fg = parseColorSafe(notice.textColor, Color.parseColor("#F1F5F9"))
            val view = TextView(activity).apply {
                text = htmlText(notice.content)
                textSize = 12f
                setTextColor(fg)
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(8), dp(16), dp(8))
                background = roundedBg(bg, dp(8).toFloat())
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (container.childCount > 0) topMargin = dp(8)
                }
            }
            container.addView(view)
        }
    }

    /** Sanitised HTML from the feed rendered as styled text. The
     * feed already applies the site's sanitisation allowlist; the
     * fallback strips tags to plain text. */
    private fun htmlText(html: String): CharSequence {
        if (html.isBlank()) return ""
        return try {
            @Suppress("DEPRECATION")
            Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY)
        } catch (_: Exception) {
            html.replace(Regex("<[^>]*>"), "")
        }
    }

    /**
     * DB team ids from the raw match row (feed_enrich passes the
     * columns through; FeedTeam carries no id). Used to split
     * playing-XI rows and substitutions by team, exactly as the
     * site splits on match_playing_xi.team_id.
     */
    private fun teamAId(): String {
        val json = detailData?.matchJson ?: return ""
        return json.optString("ta_id", "").ifBlank { json.optString("team_a_id", "") }
    }

    private fun teamBId(): String {
        val json = detailData?.matchJson ?: return ""
        return json.optString("tb_id", "").ifBlank { json.optString("team_b_id", "") }
    }

    /** Playing-XI rows split by team id; rows with an unknown or
     * blank team id land in neither list. */
    private fun splitXiByTeam(): Pair<List<PlayingXiPlayer>, List<PlayingXiPlayer>> {
        val aId = teamAId()
        val bId = teamBId()
        if (aId.isBlank() && bId.isBlank()) return emptyList<PlayingXiPlayer>() to emptyList()
        val aList = playingXi.filter { it.teamId.isNotBlank() && it.teamId == aId }
        val bList = playingXi.filter { it.teamId.isNotBlank() && it.teamId == bId }
        return aList to bList
    }

    // ---- servers / player area ----

    /**
     * Server selector, mirroring the website's render_server_selector:
     * it returns NOTHING when the servers list is empty. The whole
     * SELECT FEED card hides in that case — the "No streaming servers
     * available" message lives only in the player area above, exactly
     * once on the screen. The card stays visible while loading, and
     * when a default-iframe chip exists.
     */
    private fun renderServers() {
        val playerCard = root.findViewById<View>(R.id.detailPlayerCard)
        val chipsRow = root.findViewById<ChipGroup>(R.id.detailServerChips)
        val countText = root.findViewById<TextView>(R.id.detailServerCount)
        val loadingText = root.findViewById<TextView>(R.id.detailServersLoadingText)
        val scroll = root.findViewById<View>(R.id.detailServerScroll)

        chipsRow.removeAllViews()
        if (!serversLoaded) {
            playerCard.visibility = View.VISIBLE
            loadingText.visibility = View.VISIBLE
            scroll.visibility = View.VISIBLE
            countText.text = ""
            return
        }
        loadingText.visibility = View.GONE
        if (servers.isEmpty() && defaultIframe == null) {
            playerCard.visibility = View.GONE
            countText.text = ""
            return
        }
        playerCard.visibility = View.VISIBLE
        scroll.visibility = View.VISIBLE
        countText.text = if (servers.isNotEmpty()) {
            "${servers.size} Streams Available"
        } else {
            ""
        }
        for (server in servers) {
            chipsRow.addView(serverChip(server))
        }
        if (defaultIframe != null) {
            chipsRow.addView(defaultIframeChip())
        }
    }

    /** The host player switched servers (overlay chip /
     * auto-advance after an error): keep this selector's checkmark
     * in sync without re-rendering anything else. */
    fun onPlayerServerChanged(serverId: String) {
        if (serverId.isBlank() || serverId == selectedServerId) return
        selectedServerId = serverId
        if (serversLoaded) renderServers()
    }

    private fun serverChip(server: FeedServerInfo): View {
        val selected = server.id == selectedServerId
        val nameView = TextView(activity).apply {
            text = if (selected) "✓ ${server.name}" else server.name
            textSize = 11f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val subView = TextView(activity).apply {
            text = "HD LIVE"
            textSize = 8f
            setTextColor(Color.parseColor("#FFFFFFB3"))
            gravity = Gravity.CENTER
            visibility = if (selected) View.VISIBLE else View.GONE
        }
        val chip = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = roundedBg(
                if (selected) Color.parseColor("#FF7A2F") else COLOR_SURFACE_CONTAINER_HIGH,
                dp(12).toFloat(),
                if (selected) null else COLOR_OUTLINE_VARIANT,
                dp(1)
            )
            layoutParams = ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            addView(nameView)
            addView(subView)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                selectedServerId = server.id
                renderServers()
                callbacks.onServerSelected(server.id)
            }
        }
        return chip
    }

    /** Default-iframe fallback: a WebView chip, never native playback. */
    private fun defaultIframeChip(): View {
        val nameView = TextView(activity).apply {
            text = "Default"
            textSize = 11f
            setTextColor(Color.parseColor("#F1F5F9"))
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        val subView = TextView(activity).apply {
            text = "WEBVIEW"
            textSize = 8f
            setTextColor(Color.parseColor("#94A3B8"))
            gravity = Gravity.CENTER
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = roundedBg(
                COLOR_SURFACE_CONTAINER_HIGH, dp(12).toFloat(),
                COLOR_OUTLINE_VARIANT, dp(1)
            )
            layoutParams = ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            addView(nameView)
            addView(subView)
            isClickable = true
            isFocusable = true
            setOnClickListener { finishWithFallback() }
        }
    }

    private fun openPointsTable() {
        val m = match ?: return
        val tournSlug = m.tournament?.slug.orEmpty()
        if (tournSlug.isBlank()) return
        // The tournament page URL comes from the feed (tournament.php
        // builds web_url server-side); never constructed in the app.
        MatchDetailFeed.fetchTournamentWebUrl(activity, tournSlug) { url ->
            if (url != null) {
                callbacks.onOpenInWebView(url)
            } else {
                Toast.makeText(
                    activity, "Could not open the points table.", Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    /** Default-iframe chip: open the match page in the host's
     * WebView fallback path (never native playback). */
    private fun finishWithFallback() {
        callbacks.onOpenInWebView(webUrl)
    }

    // ---- API live-score section ----

    private fun renderApiScore() {
        val card = root.findViewById<View>(R.id.detailApiScoreCard)
        val score = apiScore
        if (!apiScoreEnabled || score == null) {
            card.visibility = View.GONE
            return
        }
        card.visibility = View.VISIBLE
        val m = match
        val statusView = root.findViewById<TextView>(R.id.detailApiScoreStatus)
        if (score.status.isNotBlank()) {
            statusView.visibility = View.VISIBLE
            statusView.text = score.status.uppercase(Locale.US)
            statusView.background = roundedBg(
                Color.parseColor("#1AFF7A2F"), 999f
            )
            statusView.setTextColor(ContextCompat.getColor(activity, R.color.primary))
        } else {
            statusView.visibility = View.GONE
        }
        val rows = root.findViewById<LinearLayout>(R.id.detailApiScoreRows)
        rows.removeAllViews()
        val pairs = listOf(
            Triple(score.homeName.ifBlank { m?.teamA?.name.orEmpty() }, score.homeScore, true) to (m?.teamA),
            Triple(score.awayName.ifBlank { m?.teamB?.name.orEmpty() }, score.awayScore, false) to (m?.teamB)
        )
        for ((info, team) in pairs) {
            val (name, scoreText, isHome) = info
            // Overs only when they unambiguously belong to this
            // total (teamRowOvers): never a 1st-innings total paired
            // with current-innings overs.
            val overs = teamRowOvers(name, isHome, score)
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            // Logo tile with initials fallback (detail-header pattern):
            // the website shows the event flag here; the feed exposes
            // no flag URL on api_score, so the team logo/initials tile
            // is the app's equivalent.
            val tile = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
                background = roundedBg(
                    logoTileBg(team?.logoBackgroundColor, Color.parseColor("#1E293B")),
                    dp(6).toFloat(), COLOR_OUTLINE_VARIANT, dp(1)
                )
            }
            val initialsView = TextView(activity).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                )
                gravity = Gravity.CENTER
                text = team?.initials.orEmpty()
                textSize = 10f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(activity, R.color.primary))
            }
            val logo = ImageView(activity).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                )
                setPadding(dp(2), dp(2), dp(2), dp(2))
            }
            tile.addView(initialsView)
            tile.addView(logo)
            ImageLoader.load(team?.logoUrl, logo, initialsView, team?.initials.orEmpty(), 64)
            val nameView = TextView(activity).apply {
                text = name
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#F1F5F9"))
                setPadding(dp(8), 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val scoreView = TextView(activity).apply {
                textSize = 13f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                text = scoreWithOvers(scoreText, overs)
                setTextColor(Color.parseColor("#F1F5F9"))
            }
            row.addView(tile)
            row.addView(nameView)
            row.addView(scoreView)
            rows.addView(row)
        }
        val tossView = root.findViewById<TextView>(R.id.detailApiScoreToss)
        if (score.toss.isNotBlank()) {
            tossView.visibility = View.VISIBLE
            // Website: "Toss:" muted, the toss text in foreground.
            val label = "Toss: "
            val spanned = SpannableStringBuilder(label + score.toss)
            spanned.setSpan(
                ForegroundColorSpan(Color.parseColor("#94A3B8")),
                0, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            tossView.text = spanned
        } else {
            tossView.visibility = View.GONE
        }
        val infoView = root.findViewById<TextView>(R.id.detailApiScoreInfo)
        if (score.statusInfo.isNotBlank()) {
            infoView.visibility = View.VISIBLE
            infoView.text = score.statusInfo
        } else {
            infoView.visibility = View.GONE
        }
        val tables = root.findViewById<LinearLayout>(R.id.detailApiScoreTables)
        renderScorecardTables(tables, score)
        val syncedView = root.findViewById<TextView>(R.id.detailApiScoreSynced)
        if (score.lastSyncedAt.isNotBlank()) {
            syncedView.visibility = View.VISIBLE
            syncedView.text = "Last synced: ${score.lastSyncedAt}"
        } else {
            syncedView.visibility = View.GONE
        }
    }

    // ---- website-style scorecard: innings bars + tables ----
    // Mirrors render_api_live_score() in index.php: one dark bar per
    // innings (heading + computed totals + orange round chevron),
    // expanding to the Cricbuzz-style Batsmen/Bowlers tables, with
    // the flat batsmen/bowlers columns as the fallback when the
    // scorecard payload is absent. Portrait detail only, inside the
    // existing API-score card; poll refetches re-render through
    // renderAll()/renderApiScore() and the expanded set survives.

    /** Score bold + " (112.4 ov)" muted; the overs part omitted when blank. */
    private fun scoreWithOvers(scoreText: String, overs: String): SpannableStringBuilder {
        val spanned = SpannableStringBuilder(scoreText)
        if (overs.isNotBlank()) {
            val tail = " ($overs ov)"
            val start = spanned.length
            spanned.append(tail)
            spanned.setSpan(
                ForegroundColorSpan(Color.parseColor("#94A3B8")),
                start, spanned.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        return spanned
    }

    private val dayNumberRegex = Regex("\\bday\\s*(\\d)\\b", RegexOption.IGNORE_CASE)

    /**
     * Test Day N from an API status text ("Day 4 - Australia lead by
     * 84 runs."), mirroring the website test_state() regex
     * (/\bday\s*(\d)\b/i, clamped 1-5). Null when the text carries
     * no day — a day number is never invented.
     */
    private fun parseDayFromStatusText(text: String): Int? {
        if (text.isBlank()) return null
        val d = dayNumberRegex.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: return null
        return if (d in 1..5) d else null
    }

    /**
     * Single freshest-source Test day rule, shared by the info-card
     * and innings-card badges: the api_score status text first (the
     * website's test_state API branch), then the feed's
     * test_day_effective, then the stored test_day. Both badges must
     * agree with the WebView status line.
     */
    private fun effectiveTestDay(data: MatchDetailData?, m: FeedMatch?): Int? {
        val apiText = "${data?.apiScore?.statusInfo.orEmpty()} ${data?.apiScore?.status.orEmpty()}"
        parseDayFromStatusText(apiText)?.let { return it }
        m?.testDayEffective?.let { return it }
        return data?.testDay ?: m?.testDay
    }

    /**
     * Toss winner + decision for the info-card toss line, freshest
     * source first: the match-level columns (already resolved from
     * the feed toss_text at parse time), then the raw feed toss
     * sentence, then the api_score toss sentence. Null when no
     * source carries a toss — the line stays hidden.
     */
    private fun resolveToss(m: FeedMatch): Pair<String, String>? {
        if (m.tossWinnerName.isNotBlank() && m.tossDecision.isNotBlank()) {
            return m.tossWinnerName to m.tossDecision
        }
        HomeFeed.parseTossSentence(m.tossText)?.let { return it }
        HomeFeed.parseTossSentence(apiScore?.toss.orEmpty())?.let { return it }
        return null
    }

    /**
     * Overs for a Live Score team row, under the same unambiguous
     * rule as the innings dropdowns: the api_score home/away overs
     * belong to the displayed total only when that team has exactly
     * ONE innings in the scorecard. A multi-innings team shows its
     * total with no overs (the overs live in the dropdowns) — this
     * fixes a 1st-innings total paired with current-innings overs.
     * With no scorecard payload the flat fallback is a single
     * innings, so the overs belong to the totals.
     */
    private fun teamRowOvers(rowName: String, isHome: Boolean, score: ApiScore): String {
        val overs = if (isHome) score.homeOvers else score.awayOvers
        if (score.scorecard.isEmpty()) return overs
        val key = (if (isHome) score.homeName else score.awayName).ifBlank { rowName }
        val teamInnings = score.scorecard.count { it.teamName.equals(key, ignoreCase = true) }
        return if (teamInnings == 1) overs else ""
    }

    /**
     * Overs for one innings, under the unambiguous rule: the
     * api_score home/away overs belong to a team only when that team
     * has exactly ONE innings in the scorecard (home overs map to
     * the home team's innings, away overs to the away team's). A
     * team with two innings gets no overs — never invented, never
     * guessed from the other innings or from comments.
     */
    private fun inningsOvers(inn: ScorecardInnings, score: ApiScore): String {
        if (inn.teamName.isBlank()) return ""
        val teamInnings = score.scorecard.count {
            it.teamName.equals(inn.teamName, ignoreCase = true)
        }
        if (teamInnings != 1) return ""
        return when {
            inn.teamName.equals(score.homeName, ignoreCase = true) -> score.homeOvers
            inn.teamName.equals(score.awayName, ignoreCase = true) -> score.awayOvers
            else -> ""
        }
    }

    private fun renderScorecardTables(container: LinearLayout, score: ApiScore) {
        container.removeAllViews()
        val innings = score.scorecard
        if (innings.isEmpty()) {
            // No scorecard payload: the website's single-innings
            // fallback — flat batsmen/bowlers rows, no dropdown.
            addScoreTable(container, "Batsmen", score.batsmen)
            addScoreTable(container, "Bowlers", score.bowlers)
            return
        }
        // Prune expanded labels that no longer exist; until the user
        // toggles a bar, the last (current) innings is expanded.
        expandedScorecardLabels.retainAll(innings.map { it.label }.toSet())
        val expanded = if (scorecardExpandTouched) {
            expandedScorecardLabels.toSet()
        } else {
            setOf(innings.last().label)
        }
        val topGap = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(12)
            )
        }
        container.addView(topGap)
        for ((index, inn) in innings.withIndex()) {
            val overs = inningsOvers(inn, score)
            val isExpanded = inn.label in expanded
            container.addView(scorecardBar(inn, overs, isExpanded) {
                scorecardExpandTouched = true
                if (isExpanded) expandedScorecardLabels.remove(inn.label)
                else expandedScorecardLabels.add(inn.label)
                renderScorecardTables(container, score)
            })
            if (isExpanded) {
                val showExtras = inn.label == innings.last().label
                container.addView(scorecardTablesView(inn, overs, score, showExtras))
            }
            if (index < innings.size - 1) {
                val gap = View(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(12)
                    )
                }
                container.addView(gap)
            }
        }
    }

    /**
     * One innings bar: dark rounded row, heading + computed totals
     * + LARGE ORANGE ROUND chevron button (▶ collapsed / ▼
     * expanded). The whole bar toggles; the button is display-only.
     */
    private fun scorecardBar(
        inn: ScorecardInnings,
        overs: String,
        isExpanded: Boolean,
        onToggle: () -> Unit
    ): View {
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(
                COLOR_SURFACE_CONTAINER_HIGH, dp(12).toFloat(), COLOR_OUTLINE_VARIANT, dp(1)
            )
            setPadding(dp(14), dp(12), dp(12), dp(12))
            isClickable = true
            isFocusable = true
            setOnClickListener { onToggle() }
        }
        val heading = TextView(activity).apply {
            text = inn.heading
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F1F5F9"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        bar.addView(heading)
        val totals = TextView(activity).apply {
            text = "${inn.totalRuns}/${inn.wicketsFallen}"
            textSize = 13f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#F1F5F9"))
        }
        bar.addView(totals)
        if (overs.isNotBlank()) {
            val oversView = TextView(activity).apply {
                text = " ($overs ov)"
                textSize = 12f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(dp(2), 0, 0, 0)
            }
            bar.addView(oversView)
        }
        val chevron = TextView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).apply {
                marginStart = dp(12)
            }
            background = roundedBg(
                ContextCompat.getColor(activity, R.color.primary), 999f
            )
            gravity = Gravity.CENTER
            text = if (isExpanded) "▼" else "▶"
            textSize = 13f
            setTextColor(Color.WHITE)
            isClickable = false
            isFocusable = false
        }
        bar.addView(chevron)
        bar.contentDescription = "${inn.heading}, ${inn.totalRuns}/${inn.wicketsFallen}" +
            if (isExpanded) ", expanded" else ", collapsed"
        return bar
    }

    /** Batsmen + Total + Bowlers tables for one expanded innings. */
    private fun scorecardTablesView(
        inn: ScorecardInnings,
        overs: String,
        score: ApiScore,
        showExtras: Boolean
    ): View {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        if (inn.batsmen.isNotEmpty()) {
            root.addView(tableHeading("Batsmen", 0))
            root.addView(tableHeaderRow("BATTER", listOf("R" to 34, "B" to 42, "4S" to 30, "6S" to 30, "SR" to 56)))
            root.addView(dividerView())
            for ((index, batsman) in inn.batsmen.withIndex()) {
                root.addView(batsmanRow(batsman))
                if (index < inn.batsmen.size - 1) root.addView(dividerView())
            }
            // Extras belong to the current (last) innings only: the
            // feed's extras field is match-level, not per-innings.
            if (showExtras && !score.extras.isNullOrBlank()) {
                root.addView(dividerView())
                root.addView(extrasRow(score.extras))
            }
            root.addView(dividerView())
            root.addView(totalRow(inn, overs))
        }
        if (inn.bowlers.isNotEmpty()) {
            root.addView(tableHeading("Bowlers", 16))
            root.addView(tableHeaderRow("BOWLER", listOf("O" to 46, "M" to 26, "R" to 36, "W" to 26, "ECON" to 50)))
            root.addView(dividerView())
            for ((index, bowler) in inn.bowlers.withIndex()) {
                root.addView(bowlerRow(bowler))
                if (index < inn.bowlers.size - 1) root.addView(dividerView())
            }
        }
        // Fall of Wickets for THIS innings only, under the selected
        // (expanded) innings' tables. Hidden when the feed exposes
        // nothing for this innings — the live feed does not yet, so
        // absence is normal and breaks nothing. Batsman strings are
        // trimmed at render (stored values carry stray spaces and
        // artifacts); entries render verbatim otherwise, in the
        // fall-overs order the parser already sorted.
        val fowEntries = score.fallOfWickets[inn.label].orEmpty()
        if (fowEntries.isNotEmpty()) {
            val fow = TextView(activity).apply {
                textSize = 12f
                setPadding(0, dp(12), 0, 0)
            }
            val label = "Fall of Wickets: "
            val body = fowEntries.joinToString(", ") { entry ->
                val batsman = entry.batsman.trim()
                val fall = entry.fall.trim()
                entry.score + " (" + batsman +
                    (if (fall.isNotEmpty()) ", $fall" else "") + ")"
            }
            val spanned = SpannableStringBuilder(label + body)
            spanned.setSpan(
                ForegroundColorSpan(Color.parseColor("#94A3B8")),
                0, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            spanned.setSpan(
                ForegroundColorSpan(Color.parseColor("#F1F5F9")),
                label.length, spanned.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            fow.text = spanned
            root.addView(fow)
        }
        return root
    }

    private fun tableHeading(text: String, topDp: Int): TextView {
        return TextView(activity).apply {
            this.text = text
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F1F5F9"))
            setPadding(0, dp(topDp), 0, dp(6))
        }
    }

    /** Muted small-caps header row; [columns] are label to width-dp. */
    private fun tableHeaderRow(nameLabel: String, columns: List<Pair<String, Int>>): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        val nameCell = TextView(activity).apply {
            text = nameLabel
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#94A3B8"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(nameCell)
        for ((label, widthDp) in columns) {
            row.addView(headerCell(label, widthDp))
        }
        return row
    }

    private fun headerCell(text: String, widthDp: Int): TextView {
        return TextView(activity).apply {
            this.text = text
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.END
            setTextColor(Color.parseColor("#94A3B8"))
            layoutParams = LinearLayout.LayoutParams(dp(widthDp), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    /** Right-aligned mono figure cell of fixed width. */
    private fun figureCell(text: String, widthDp: Int, bold: Boolean): TextView {
        return TextView(activity).apply {
            this.text = text
            textSize = 12f
            setTypeface(Typeface.MONOSPACE, if (bold) Typeface.BOLD else Typeface.NORMAL)
            gravity = Gravity.END
            setTextColor(Color.parseColor("#F1F5F9"))
            layoutParams = LinearLayout.LayoutParams(dp(widthDp), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun dividerView(): View {
        return View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
            )
            setBackgroundColor(COLOR_OUTLINE_VARIANT)
        }
    }

    /** Name bold + dismissal muted below it; R bold, B/4s/6s/SR plain. */
    private fun batsmanRow(batsman: ScorecardBatsman): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(7), 0, dp(7))
        }
        val nameBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val nameView = TextView(activity).apply {
            text = batsman.name
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F1F5F9"))
        }
        nameBox.addView(nameView)
        if (batsman.dismissal.isNotBlank()) {
            val dismissalView = TextView(activity).apply {
                text = batsman.dismissal
                textSize = 11f
                setTextColor(Color.parseColor("#94A3B8"))
            }
            nameBox.addView(dismissalView)
        }
        row.addView(nameBox)
        row.addView(figureCell(batsman.runs, 34, bold = true))
        row.addView(figureCell(batsman.balls, 42, bold = false))
        row.addView(figureCell(batsman.fours, 30, bold = false))
        row.addView(figureCell(batsman.sixes, 30, bold = false))
        row.addView(figureCell(batsman.strikeRate, 56, bold = false))
        return row
    }

    /** Name bold; O/M/R plain, W bold, ECON plain — all mono. */
    private fun bowlerRow(bowler: ScorecardBowler): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(7), 0, dp(7))
        }
        val nameView = TextView(activity).apply {
            text = bowler.name
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F1F5F9"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(nameView)
        row.addView(figureCell(bowler.overs, 46, bold = false))
        row.addView(figureCell(bowler.maidens, 26, bold = false))
        row.addView(figureCell(bowler.runs, 36, bold = false))
        row.addView(figureCell(bowler.wickets, 26, bold = true))
        row.addView(figureCell(bowler.economy, 50, bold = false))
        return row
    }

    /** "Total" left, computed "runs/wkts (+ overs)" right. */
    private fun totalRow(inn: ScorecardInnings, overs: String): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(2))
        }
        val label = TextView(activity).apply {
            text = "Total"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F1F5F9"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(label)
        val totals = TextView(activity).apply {
            text = "${inn.totalRuns}/${inn.wicketsFallen}"
            textSize = 13f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#F1F5F9"))
        }
        row.addView(totals)
        if (overs.isNotBlank()) {
            val oversView = TextView(activity).apply {
                text = " ($overs ov)"
                textSize = 12f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(dp(2), 0, 0, 0)
            }
            row.addView(oversView)
        }
        return row
    }

    private fun extrasRow(extras: String): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(7), 0, dp(7))
        }
        val label = TextView(activity).apply {
            text = "Extras"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(label)
        val value = TextView(activity).apply {
            text = extras
            textSize = 12f
            setTextColor(Color.parseColor("#F1F5F9"))
        }
        row.addView(value)
        return row
    }

    /**
     * Flat fallback (no scorecard payload): the website's
     * single-innings tables — name left, value right, dividers
     * between rows. The flat names already carry the dismissal in
     * parentheses and the values are "R (B)" / "O-M-R-W" strings.
     */
    private fun addScoreTable(container: LinearLayout, label: String, entries: List<ApiScoreEntry>) {
        if (entries.isEmpty()) return
        val heading = TextView(activity).apply {
            text = label
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F1F5F9"))
            setPadding(0, dp(12), 0, dp(4))
        }
        container.addView(heading)
        for ((index, entry) in entries.withIndex()) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(7), 0, dp(7))
            }
            val nameView = TextView(activity).apply {
                text = entry.name
                textSize = 12f
                setTextColor(Color.parseColor("#F1F5F9"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val valueView = TextView(activity).apply {
                text = entry.value
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#F1F5F9"))
            }
            row.addView(nameView)
            row.addView(valueView)
            container.addView(row)
            if (index < entries.size - 1) container.addView(dividerView())
        }
    }

    // ---- football tabs ----

    private fun renderFootballSection() {
        val m = match ?: return
        val card = root.findViewById<View>(R.id.detailFootballCard)
        if (!m.isFootball) {
            card.visibility = View.GONE
            return
        }
        card.visibility = View.VISIBLE
        val statusText = buildString {
            append("Status: ${m.effectiveStatus}")
            if (m.matchMinute != null) append(" • Minute: ${m.matchMinute}′")
        }
        root.findViewById<TextView>(R.id.detailFootballStatus).text = statusText
        selectTab(currentTab, force = true)
        renderLineupsTab()
        renderGoalsTab()
        renderSubsTab()
    }

    private fun selectTab(index: Int, force: Boolean = false) {
        if (!force && index == currentTab) return
        currentTab = index
        val lineupsBtn = root.findViewById<Button>(R.id.detailTabLineups)
        val goalsBtn = root.findViewById<Button>(R.id.detailTabGoals)
        val subsBtn = root.findViewById<Button>(R.id.detailTabSubs)
        styleTabButton(lineupsBtn, index == 0)
        styleTabButton(goalsBtn, index == 1)
        styleTabButton(subsBtn, index == 2)
        root.findViewById<View>(R.id.detailTabLineupsPanel).visibility =
            if (index == 0) View.VISIBLE else View.GONE
        root.findViewById<View>(R.id.detailTabGoalsPanel).visibility =
            if (index == 1) View.VISIBLE else View.GONE
        root.findViewById<View>(R.id.detailTabSubsPanel).visibility =
            if (index == 2) View.VISIBLE else View.GONE
    }

    private fun styleTabButton(button: Button, selected: Boolean) {
        if (selected) {
            button.background = roundedBg(Color.parseColor("#FF7A2F"), 999f)
            button.setTextColor(Color.parseColor("#1C0B00"))
        } else {
            button.background = roundedBg(
                COLOR_SURFACE_CONTAINER_HIGH, 999f, COLOR_OUTLINE_VARIANT, dp(1)
            )
            button.setTextColor(Color.parseColor("#F1F5F9"))
        }
    }

    private fun renderLineupsTab() {
        val m = match ?: return
        val panel = root.findViewById<LinearLayout>(R.id.detailTabLineupsPanel)
        panel.removeAllViews()
        val (aList, bList) = splitXiByTeam()
        if (aList.isEmpty() && bList.isEmpty() && playingXi.isNotEmpty()) {
            // Rows exist but carry no usable team id: show them as
            // one combined list rather than hiding the lineups.
            panel.addView(listHeading("Players (${playingXi.size})"))
            for (player in playingXi) {
                panel.addView(benchRow(player, showRoleChip = true, roleChipText = player.role))
            }
            return
        }
        val aStarters = PitchLineup.starters(aList)
        val bStarters = PitchLineup.starters(bList)
        if (aStarters.isEmpty() && bStarters.isEmpty() &&
            PitchLineup.bench(aList).isEmpty() && PitchLineup.bench(bList).isEmpty()
        ) {
            panel.addView(emptyText("Lineups will be announced before kickoff."))
            return
        }
        if (PitchLineup.isPitchUsable(aStarters + bStarters)) {
            panel.addView(
                buildPitchView(aStarters, bStarters, m)
            )
            panel.addView(buildBenchColumns(aList, bList, m))
        } else {
            // No formation / roles: list view, same as render_playing_xi
            // (including its legend footer, as the website returns it).
            panel.addView(buildXiListView(aList, bList, m, footballFallback = true))
            panel.addView(legendView())
        }
    }

    private fun buildPitchView(
        aStarters: List<PlayingXiPlayer>,
        bStarters: List<PlayingXiPlayer>,
        m: FeedMatch
    ): View {
        val rowsA = PitchLineup.buildRows(aStarters)
        val rowsB = PitchLineup.buildRows(bStarters)
        val subsA = substitutions.filter { it.teamId.isNotBlank() && it.teamId == teamAId() }
        val subsB = substitutions.filter { it.teamId.isNotBlank() && it.teamId == teamBId() }

        val pitch = FrameLayout(activity).apply {
            minimumHeight = dp(520)
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.parseColor("#14532d"),
                    Color.parseColor("#166534"),
                    Color.parseColor("#16a34a"),
                    Color.parseColor("#166534"),
                    Color.parseColor("#14532d")
                )
            ).apply { cornerRadius = dp(16).toFloat() }
            clipToOutline = true
        }
        pitch.addView(
            PitchMarkingsView(activity).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
        )
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        // Team B on top.
        content.addView(pitchHead(m.teamB, rowsB.formationLabel, PitchLineup.COLORS_B))
        val topHalf = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        for (row in rowsB.rows) {
            topHalf.addView(pitchRow(row, detailGoalsB, subsB, PitchLineup.COLORS_B))
        }
        content.addView(topHalf)
        val divider = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
            )
            setBackgroundColor(Color.parseColor("#33FFFFFF"))
        }
        content.addView(divider)
        val bottomHalf = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        for (row in rowsA.rows.asReversed()) {
            bottomHalf.addView(pitchRow(row, detailGoalsA, subsA, PitchLineup.COLORS_A))
        }
        content.addView(bottomHalf)
        content.addView(pitchHead(m.teamA, rowsA.formationLabel, PitchLineup.COLORS_A))
        pitch.addView(content)
        return pitch
    }

    private fun pitchHead(team: FeedTeam, label: String, colors: Pair<String, String>): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(2))
        }
        val logo = ImageView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
        }
        ImageLoader.load(team.logoUrl, logo, null, "", 64)
        val nameView = TextView(activity).apply {
            text = team.shortName.ifBlank { team.name }.uppercase(Locale.US)
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(6), 0, dp(6), 0)
            setShadowLayer(4f, 0f, 1f, Color.parseColor("#99000000"))
        }
        row.addView(logo)
        row.addView(nameView)
        if (label.isNotBlank()) {
            val labelView = TextView(activity).apply {
                text = label
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.parseColor(colors.second))
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = roundedBg(Color.parseColor(colors.first), dp(4).toFloat())
            }
            row.addView(labelView)
        }
        return row
    }

    /** One pitch row: chips spread evenly (the site's flex
     * justify-around); the parsed side only orders the cells. */
    private fun pitchRow(
        row: List<PitchCell>,
        goals: List<DetailGoal>,
        subs: List<DetailSubstitution>,
        colors: Pair<String, String>
    ): View {
        val rowLayout = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(0, dp(2), 0, dp(2))
        }
        for (cell in row) {
            val chip = playerChip(cell.player, goals, subs, colors)
            chip.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            rowLayout.addView(chip)
        }
        return rowLayout
    }

    private fun playerChip(
        player: PlayingXiPlayer,
        goals: List<DetailGoal>,
        subs: List<DetailSubstitution>,
        colors: Pair<String, String>
    ): View {
        val scored = PitchLineup.goalsScored(player, goals)
        val subOut = PitchLineup.subbedOff(player, subs)
        val stack = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val badgeHost = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(52), dp(52))
        }
        val jersey = JerseyView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(dp(36), dp(39), Gravity.CENTER)
            setColors(colors.first, colors.second)
            number = player.jerseyNumber
        }
        badgeHost.addView(jersey)
        if (scored > 0) {
            badgeHost.addView(TextView(activity).apply {
                text = "⚽" + if (scored > 1) "×$scored" else ""
                textSize = 11f
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END
                )
            })
        }
        if (subOut != null) {
            badgeHost.addView(TextView(activity).apply {
                text = "⬇${subOut.minute}′"
                textSize = 7f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(1), dp(4), dp(1))
                background = roundedBg(Color.parseColor("#DC2626"), 999f)
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END
                )
            })
        }
        if (player.isCaptain || player.isViceCaptain) {
            badgeHost.addView(TextView(activity).apply {
                text = if (player.isCaptain) "C" else "V"
                textSize = 8f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.BLACK)
                gravity = Gravity.CENTER
                background = ovalBg(if (player.isCaptain) Color.parseColor("#FACC15") else Color.parseColor("#E5E7EB"))
                layoutParams = FrameLayout.LayoutParams(dp(16), dp(16), Gravity.TOP or Gravity.START)
            })
        }
        stack.addView(badgeHost)
        stack.addView(TextView(activity).apply {
            text = player.name
            textSize = 9f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setShadowLayer(3f, 0f, 1f, Color.parseColor("#99000000"))
            setPadding(dp(2), 0, dp(2), 0)
        })
        if (player.role.isNotBlank()) {
            stack.addView(TextView(activity).apply {
                text = player.role
                textSize = 7f
                setTextColor(Color.parseColor("#80FFFFFF"))
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(2), 0, dp(2), 0)
            })
        }
        return stack
    }

    /** Football bench lists below the pitch. The website's bench grid
     * is single-column on phone widths (grid md:grid-cols-2), so each
     * team's list is FULL WIDTH, stacked vertically — the old
     * side-by-side columns squeezed names into "…" truncation. */
    private fun buildBenchColumns(
        aList: List<PlayingXiPlayer>,
        bList: List<PlayingXiPlayer>,
        m: FeedMatch
    ): View {
        val aBench = PitchLineup.bench(aList)
        val bBench = PitchLineup.bench(bList)
        if (aBench.isEmpty() && bBench.isEmpty()) {
            return View(activity).apply { visibility = View.GONE }
        }
        val columns = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        columns.addView(benchColumn(m.teamA, aBench).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })
        columns.addView(benchColumn(m.teamB, bBench).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        })
        return columns
    }

    private fun benchColumn(team: FeedTeam, bench: List<PlayingXiPlayer>): View {
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
        }
        column.addView(TextView(activity).apply {
            text = team.name
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F1F5F9"))
        })
        if (bench.isNotEmpty()) {
            column.addView(TextView(activity).apply {
                text = "BENCH (${bench.size})"
                textSize = 10f
                setTextColor(ContextCompat.getColor(context, R.color.primary))
                setPadding(0, dp(6), 0, dp(2))
            })
            for (player in bench) {
                column.addView(benchRow(player, showRoleChip = true, roleChipText = player.role))
            }
        }
        return column
    }

    /** Bench / XI list row: avatar, name, C/VC/WK badges, role chip.
     * The avatar image rule mirrors the site: URLs containing
     * icon512.png or placeholder are treated as no image.
     * [roleChipText] is the chip text: the full role for football
     * rows, the short roleLabel() form for cricket rows. */
    private fun benchRow(
        player: PlayingXiPlayer,
        showRoleChip: Boolean,
        roleChipText: String,
        orderNumber: Int? = null,
        roleKind: String = "",
        cricketStyle: Boolean = false
    ): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedBg(Color.parseColor("#33FFFFFF"), dp(8).toFloat())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        }
        if (orderNumber != null) {
            row.addView(TextView(activity).apply {
                text = if (orderNumber < 10) "0$orderNumber" else "$orderNumber"
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#94A3B8"))
                layoutParams = LinearLayout.LayoutParams(dp(22), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(6)
                }
            })
        }
        val avatarSize = if (cricketStyle) dp(44) else dp(36)
        val avatarWrap = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(avatarSize, avatarSize)
            background = ovalBg(COLOR_SURFACE_CONTAINER_HIGH)
        }
        val avatar = ImageView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        val fallback = TextView(activity).apply {
            // Name initials in every list view (website list-view
            // convention). The old role-initial fallback made every
            // football sub show a uniform "S" (role "SUB") with no
            // photo, hiding which player the row was.
            text = nameInitials(player.name)
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        avatarWrap.addView(avatar)
        avatarWrap.addView(fallback)
        val imageOk = !player.image.isNullOrBlank() &&
            !player.image.contains("icon512.png") &&
            !player.image.contains("placeholder")
        if (imageOk) {
            ImageLoader.load(player.image, avatar, fallback, "")
        } else {
            avatar.visibility = View.GONE
            fallback.visibility = View.VISIBLE
        }
        row.addView(avatarWrap)
        val nameView = TextView(activity).apply {
            text = player.name
            textSize = 12f
            setTextColor(Color.parseColor("#F1F5F9"))
            setPadding(dp(8), 0, dp(4), 0)
            // Full names always: wrap to a second line, never "…".
            // (The old single-line ellipsis truncated subs like
            // "Pablo Cuñat" in the narrow side-by-side columns.)
            maxLines = 2
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(nameView)
        if (player.isCaptain) row.addView(miniBadge("C", "#F59E0B"))
        if (player.isViceCaptain) row.addView(miniBadge("VC", "#3B82F6"))
        if (player.isWicketKeeper) row.addView(miniBadge("WK", "#10B981"))
        if (showRoleChip && roleChipText.isNotBlank()) {
            row.addView(rolePillView(roleChipText, roleKind))
        }
        return row
    }

    /** Initials from the first letters of the first two name words
     * (website avatar fallback), else "P". */
    private fun nameInitials(name: String): String {
        val words = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val initials = words.take(2).mapNotNull { it.firstOrNull()?.uppercaseChar() }.joinToString("")
        return initials.ifBlank { "P" }
    }

    /** Role pill, website role_pill() rule: kind-coloured pill with a
     * bat/ball/both/keeper icon for cricket kinds, else the plain
     * muted pill (football rows and unknown roles). */
    private fun rolePillView(chipText: String, kind: String): View {
        val style = when (kind) {
            "batsman" -> Triple("🏏", "#34D399", "#2610B981" to "#4D10B981")
            "bowler" -> Triple("⚾", "#FB7185", "#26F43F5E" to "#4DF43F5E")
            "allrounder" -> Triple("🏏⚾", "#FBBF24", "#26F59E0B" to "#4DF59E0B")
            "keeper" -> Triple("🧤", "#38BDF8", "#260EA5E9" to "#4D0EA5E9")
            else -> null
        }
        if (style == null) {
            return TextView(activity).apply {
                text = chipText
                textSize = 8f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = roundedBg(COLOR_SURFACE_CONTAINER_HIGH, dp(4).toFloat())
            }
        }
        val (icon, textHex, colors) = style
        val (bgHex, borderHex) = colors
        return TextView(activity).apply {
            text = "$icon $chipText"
            textSize = 8f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(textHex))
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = roundedBg(Color.parseColor(bgHex), 999f, Color.parseColor(borderHex), dp(1))
        }
    }

    private fun miniBadge(text: String, colorHex: String): View {
        return TextView(activity).apply {
            this.text = text
            textSize = 8f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(1), dp(4), dp(1))
            background = roundedBg(Color.parseColor(colorHex), 999f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(4) }
        }
    }

    private fun renderGoalsTab() {
        val m = match ?: return
        val panel = root.findViewById<LinearLayout>(R.id.detailTabGoalsPanel)
        panel.removeAllViews()
        if (detailGoalsA.isEmpty() && detailGoalsB.isEmpty()) {
            panel.addView(emptyText("No goals yet."))
            return
        }
        for ((goals, team) in listOf(detailGoalsA to m.teamA, detailGoalsB to m.teamB)) {
            if (goals.isEmpty()) continue
            val block = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val head = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, dp(4))
            }
            val logo = ImageView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
            }
            ImageLoader.load(team.logoUrl, logo, null, "", 64)
            head.addView(logo)
            head.addView(TextView(activity).apply {
                text = team.shortName.ifBlank { team.name }
                textSize = 12f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(dp(6), 0, 0, 0)
            })
            block.addView(head)
            for (goal in goals) {
                val suffix = buildString {
                    if (goal.type == "penalty") append(" (P)")
                    if (goal.type == "own_goal") append(" (OG)")
                    if (goal.assist.isNotBlank()) append(" (a: ${goal.assist})")
                }
                block.addView(TextView(activity).apply {
                    text = "⚽ ${goal.player} ${goal.minute}′$suffix"
                    textSize = 12f
                    setTextColor(Color.parseColor("#F1F5F9"))
                    setPadding(0, dp(3), 0, dp(3))
                })
            }
            panel.addView(block)
        }
    }

    private fun renderSubsTab() {
        val panel = root.findViewById<LinearLayout>(R.id.detailTabSubsPanel)
        panel.removeAllViews()
        if (substitutions.isEmpty()) {
            panel.addView(emptyText("No substitutions yet."))
            return
        }
        for (sub in substitutions) {
            panel.addView(TextView(activity).apply {
                text = "${sub.minute}′ — ${sub.playerOut} off, ${sub.playerIn} on"
                textSize = 12f
                setTextColor(Color.parseColor("#F1F5F9"))
                setPadding(0, dp(3), 0, dp(3))
            })
        }
    }

    private fun emptyText(text: String): View {
        return TextView(activity).apply {
            this.text = text
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(4), 0, dp(4))
        }
    }

    // ---- points table button ----

    private fun renderPointsButton() {
        val m = match ?: return
        val button = root.findViewById<Button>(R.id.detailPointsButton)
        if (!hasPointsTable || m.tournament?.slug.isNullOrBlank()) {
            button.visibility = View.GONE
            return
        }
        button.visibility = View.VISIBLE
        button.background = roundedBg(Color.parseColor("#1AFF7A2F"), dp(8).toFloat())
        button.setTextColor(ContextCompat.getColor(activity, R.color.primary))
    }

    // ---- Playing XI list (non-football) ----

    private fun renderXiSection() {
        val m = match ?: return
        val card = root.findViewById<View>(R.id.detailXiCard)
        val data = detailData
        if (m.isFootball || data == null || !data.showPlayingXi || playingXi.isEmpty()) {
            card.visibility = View.GONE
            return
        }
        card.visibility = View.VISIBLE
        val (aList, bList) = splitXiByTeam()
        val lists = root.findViewById<LinearLayout>(R.id.detailXiLists)
        lists.removeAllViews()
        if (aList.isEmpty() && bList.isEmpty()) {
            // Rows exist but carry no usable team id: one combined
            // list rather than hiding the XI.
            root.findViewById<TextView>(R.id.detailXiTitle).text = "Playing XI"
            root.findViewById<TextView>(R.id.detailXiSubtitle).text = "Starting lineup for both teams"
            lists.addView(listHeading("Players (${playingXi.size})"))
            for ((idx, player) in playingXi.withIndex()) {
                lists.addView(
                    benchRow(
                        player,
                        showRoleChip = true,
                        roleChipText = xiChipText(player),
                        orderNumber = idx + 1,
                        roleKind = PitchLineup.roleKind(player.role),
                        cricketStyle = true
                    )
                )
            }
            lists.addView(legendView())
            return
        }
        val hasXi = PitchLineup.starters(aList).isNotEmpty() || PitchLineup.starters(bList).isNotEmpty()
        root.findViewById<TextView>(R.id.detailXiTitle).text = if (hasXi) "Playing XI" else "Full Squad"
        root.findViewById<TextView>(R.id.detailXiSubtitle).text =
            if (hasXi) "Starting lineup for both teams" else "Squad players for both teams"
        lists.addView(buildXiListView(aList, bList, m, footballFallback = false))
        if (aList.isNotEmpty() || bList.isNotEmpty()) {
            lists.addView(legendView())
        }
    }

    /** Cricket role-chip text, website role_pill() rule: the short
     * label for a known kind, else the raw role (max 12 chars). */
    private fun xiChipText(player: PlayingXiPlayer): String {
        if (PitchLineup.roleKind(player.role).isNotEmpty()) {
            return PitchLineup.roleLabel(player.role).ifBlank { player.role }
        }
        return player.role.take(12)
    }

    /** Legend footer, mirroring the website section's legend row. */
    private fun legendView(): View {
        val wrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        wrap.addView(TextView(activity).apply {
            text = "LEGEND"
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 0, 0, dp(6))
        })
        val row1 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row1.addView(legendPill("🏏", "Bat", "#34D399", "#2610B981", "#4D10B981"))
        row1.addView(legendPill("⚾", "Bowl", "#FB7185", "#26F43F5E", "#4DF43F5E"))
        val row2 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        row2.addView(legendPill("🏏⚾", "All-Rounder", "#FBBF24", "#26F59E0B", "#4DF59E0B"))
        row2.addView(legendPill("🧤", "Wicket-Keeper", "#38BDF8", "#260EA5E9", "#4D0EA5E9"))
        wrap.addView(row1)
        wrap.addView(row2)
        return wrap
    }

    private fun legendPill(icon: String, label: String, textHex: String, bgHex: String, borderHex: String): View {
        return TextView(activity).apply {
            text = "$icon $label"
            textSize = 10f
            setTextColor(Color.parseColor(textHex))
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = roundedBg(Color.parseColor(bgHex), 999f, Color.parseColor(borderHex), dp(1))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
        }
    }

    /** List view shared by the football fallback and the cricket XI.
     * Mirrors the website's team switch (render_playing_xi): a caption,
     * a segmented pill bar with the FULL team names, and one team's
     * lists visible at a time. The website animates panels with
     * xiPanelIn (.28s fade + rise); switching here runs the same
     * .28s alpha/translation animation on the newly shown panel.
     * Poll re-renders keep the selected team and show it without
     * re-animating. */
    private fun buildXiListView(
        aList: List<PlayingXiPlayer>,
        bList: List<PlayingXiPlayer>,
        m: FeedMatch,
        footballFallback: Boolean
    ): View {
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        container.addView(TextView(activity).apply {
            text = "👥 Choose a team to view its squad"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(2), 0, dp(8))
        })
        val panelA = buildXiTeamPanel(m.teamA, aList, footballFallback)
        val panelB = buildXiTeamPanel(m.teamB, bList, footballFallback)
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(COLOR_SURFACE_CONTAINER_HIGH, 999f, COLOR_OUTLINE_VARIANT, dp(1))
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) }
        }
        val btnA = xiSwitchButton(m.teamA.name.ifBlank { "Team A" })
        val btnB = xiSwitchButton(m.teamB.name.ifBlank { "Team B" })
        (btnA.layoutParams as LinearLayout.LayoutParams).marginEnd = dp(4)
        bar.addView(btnA)
        bar.addView(btnB)
        container.addView(bar)
        container.addView(panelA)
        container.addView(panelB)
        fun applySelection(selected: Int, animate: Boolean) {
            styleXiSwitchButton(btnA, selected == 0)
            styleXiSwitchButton(btnB, selected == 1)
            val show = if (selected == 0) panelA else panelB
            val hide = if (selected == 0) panelB else panelA
            hide.visibility = View.GONE
            show.visibility = View.VISIBLE
            if (animate) animateXiPanel(show)
        }
        applySelection(xiSelectedTeam, animate = false)
        btnA.setOnClickListener {
            if (xiSelectedTeam != 0) { xiSelectedTeam = 0; applySelection(0, animate = true) }
        }
        btnB.setOnClickListener {
            if (xiSelectedTeam != 1) { xiSelectedTeam = 1; applySelection(1, animate = true) }
        }
        return container
    }

    /** One switch button: full team name, single line, website
     * truncate behaviour for over-long names. Press feedback mirrors
     * the website's active:scale-[0.97]. */
    private fun xiSwitchButton(label: String): TextView {
        return TextView(activity).apply {
            text = label
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> { v.scaleX = 0.97f; v.scaleY = 0.97f }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.scaleX = 1f; v.scaleY = 1f }
                }
                false
            }
        }
    }

    private fun styleXiSwitchButton(button: TextView, selected: Boolean) {
        if (selected) {
            button.background = roundedBg(Color.parseColor("#FF7A2F"), 999f)
            button.setTextColor(Color.WHITE)
        } else {
            button.background = null
            button.setTextColor(Color.parseColor("#94A3B8"))
        }
    }

    /** Website xiPanelIn keyframes: .28s fade + 5px rise. */
    private fun animateXiPanel(panel: View) {
        panel.alpha = 0f
        panel.translationY = dp(5).toFloat()
        panel.animate().alpha(1f).translationY(0f).setDuration(280).start()
    }

    /** One team's lists inside the switch: logo + name + count heading,
     * then PLAYING XI / BENCH (or FULL SQUAD) lists, website order.
     * The heading renders even when the team has no rows, as the
     * website's render_team does. */
    private fun buildXiTeamPanel(
        team: FeedTeam,
        list: List<PlayingXiPlayer>,
        footballFallback: Boolean
    ): View {
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val xi = PitchLineup.starters(list)
        val bench = PitchLineup.bench(list)
        val head = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(4))
        }
        val logo = ImageView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
        }
        ImageLoader.load(team.logoUrl, logo, null, "", 64)
        head.addView(logo)
        head.addView(TextView(activity).apply {
            text = "${team.name} (${xi.size + bench.size})"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F1F5F9"))
            setPadding(dp(8), 0, 0, 0)
        })
        panel.addView(head)
        if (xi.isNotEmpty()) {
            panel.addView(listHeading("Playing XI (${xi.size})"))
            for ((idx, player) in xi.withIndex()) {
                panel.addView(xiListRow(player, footballFallback, idx + 1))
            }
        }
        if (bench.isNotEmpty()) {
            panel.addView(listHeading(if (xi.isNotEmpty()) "Bench (${bench.size})" else "Full Squad (${bench.size})"))
            for ((idx, player) in bench.withIndex()) {
                panel.addView(xiListRow(player, footballFallback, idx + 1))
            }
        }
        return panel
    }

    private fun listHeading(text: String): View {
        return TextView(activity).apply {
            this.text = text.uppercase(Locale.US)
            textSize = 10f
            setTextColor(ContextCompat.getColor(context, R.color.primary))
            setPadding(0, dp(8), 0, dp(2))
        }
    }

    private fun xiListRow(player: PlayingXiPlayer, footballFallback: Boolean, orderNumber: Int): View {
        // The list view shows the full role text for football rows
        // (site rule); cricket rows show the short roleLabel() form
        // with the kind-coloured icon pill.
        if (footballFallback) {
            return benchRow(player, showRoleChip = true, roleChipText = player.role)
        }
        return benchRow(
            player,
            showRoleChip = true,
            roleChipText = xiChipText(player),
            orderNumber = orderNumber,
            roleKind = PitchLineup.roleKind(player.role),
            cricketStyle = true
        )
    }

    // ---- innings scorecard ----

    private fun renderInnings() {
        val m = match ?: return
        val data = detailData
        val card = root.findViewById<View>(R.id.detailInningsCard)
        if (!m.isCricket) {
            card.visibility = View.GONE
            return
        }
        val innings = m.innings
        if (innings.isEmpty()) {
            // Completed with a result but no innings: the result card
            // (ManualScoreCard), lowercase "won" as on the site.
            if (m.effectiveStatus == "completed") {
                val resultRaw = data?.matchJson?.optString("match_result", "").orEmpty()
                val resultText = when (resultRaw) {
                    "team_a_won" -> "${m.teamA.name} won"
                    "team_b_won" -> "${m.teamB.name} won"
                    "tied" -> "Match Tied"
                    "draw" -> "Match Drawn"
                    "no_result" -> "No Result"
                    else -> if (resultRaw.isNotBlank()) "Completed" else null
                }
                if (resultText != null) {
                    card.visibility = View.VISIBLE
                    root.findViewById<View>(R.id.detailInningsDayBadge).visibility = View.GONE
                    root.findViewById<View>(R.id.detailInningsStatusBadge).visibility = View.GONE
                    root.findViewById<View>(R.id.detailTestDayInfo).visibility = View.GONE
                    root.findViewById<LinearLayout>(R.id.detailInningsRows).removeAllViews()
                    val resultView = root.findViewById<TextView>(R.id.detailResultCardText)
                    resultView.visibility = View.VISIBLE
                    resultView.text = "🏆 $resultText"
                    return
                }
            }
            card.visibility = View.GONE
            return
        }
        card.visibility = View.VISIBLE
        root.findViewById<TextView>(R.id.detailResultCardText).visibility = View.GONE
        val fmt = m.matchFormat.lowercase()
        val isTest = fmt == "test"
        val dayBadge = root.findViewById<TextView>(R.id.detailInningsDayBadge)
        val effectiveDay = effectiveTestDay(data, m)
        if (isTest && effectiveDay != null) {
            dayBadge.visibility = View.VISIBLE
            dayBadge.text = "Day $effectiveDay"
            dayBadge.background = roundedBg(COLOR_SURFACE_CONTAINER_HIGH, 999f, COLOR_OUTLINE_VARIANT, dp(1))
            dayBadge.setTextColor(Color.parseColor("#F1F5F9"))
        } else {
            dayBadge.visibility = View.GONE
        }
        val statusBadge = root.findViewById<TextView>(R.id.detailInningsStatusBadge)
        val hasCurrent = innings.any { it.isCurrent }
        when {
            isTest && m.isStumps && m.effectiveStatus == "live" -> {
                statusBadge.visibility = View.VISIBLE
                statusBadge.text = "STUMPS"
                statusBadge.background = roundedBg(Color.parseColor("#78350F"), 999f)
                statusBadge.setTextColor(Color.parseColor("#FBBF24"))
            }
            (m.effectiveStatus == "live" || hasCurrent) && !m.isStumps -> {
                statusBadge.visibility = View.VISIBLE
                statusBadge.text = "● LIVE"
                statusBadge.background = roundedBg(Color.parseColor("#DC2626"), 999f)
                statusBadge.setTextColor(Color.WHITE)
            }
            m.effectiveStatus == "completed" && !hasCurrent -> {
                statusBadge.visibility = View.VISIBLE
                statusBadge.text = "COMPLETED"
                statusBadge.background = roundedBg(Color.parseColor("#334155"), 999f)
                statusBadge.setTextColor(Color.WHITE)
            }
            else -> statusBadge.visibility = View.GONE
        }
        // Test day info (Next Day Starts / Stumps at / Day Start).
        val infoView = root.findViewById<TextView>(R.id.detailTestDayInfo)
        if (isTest && m.effectiveStatus == "live") {
            val parts = ArrayList<String>()
            if (m.isStumps && !data?.nextDayStart.isNullOrBlank()) {
                parts.add("Next Day Starts: ${formatDayTime(data?.nextDayStart)}")
            }
            if (!m.isStumps && !data?.stumpsTime.isNullOrBlank()) {
                parts.add("Stumps at: ${formatDayTime(data?.stumpsTime)}")
            }
            if (!data?.dayStartTime.isNullOrBlank()) {
                parts.add("Day Start: ${data?.dayStartTime}")
            }
            if (parts.isNotEmpty()) {
                infoView.visibility = View.VISIBLE
                infoView.text = parts.joinToString("   •   ")
            } else {
                infoView.visibility = View.GONE
            }
        } else {
            infoView.visibility = View.GONE
        }
        val rows = root.findViewById<LinearLayout>(R.id.detailInningsRows)
        rows.removeAllViews()
        for (inn in innings) {
            rows.addView(inningsRow(inn))
        }
    }

    private fun formatDayTime(value: String?): String {
        if (value.isNullOrBlank()) return ""
        return try {
            val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            val date = fmt.parse(value) ?: return value
            val out = java.text.SimpleDateFormat("h:mm a", Locale.US)
            out.format(date)
        } catch (_: Exception) {
            value
        }
    }

    private fun inningsRow(inn: FeedInnings): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedBg(
                if (inn.isCurrent) Color.parseColor("#1AFF7A2F") else Color.parseColor("#0FFFFFFF"),
                dp(8).toFloat(),
                if (inn.isCurrent) Color.parseColor("#FF7A2F") else null,
                dp(1)
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        val ordinal = when (inn.inningsNumber) {
            1 -> "1st"
            2 -> "2nd"
            3 -> "3rd"
            4 -> "4th"
            else -> "${inn.inningsNumber}th"
        }
        row.addView(TextView(activity).apply {
            text = ordinal
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
            layoutParams = LinearLayout.LayoutParams(dp(40), ViewGroup.LayoutParams.WRAP_CONTENT)
        })
        val logo = ImageView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
        }
        ImageLoader.load(inn.battingTeam.logoUrl, logo, null, "", 64)
        row.addView(logo)
        val left = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        left.addView(TextView(activity).apply {
            text = inn.battingTeam.shortName.ifBlank { inn.battingTeam.name }
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F1F5F9"))
        })
        if (inn.isCurrent) {
            left.addView(miniBadge("BATTING", "#16A34A"))
        }
        if (inn.declared) {
            left.addView(miniBadge("DEC", "#475569"))
        }
        row.addView(left)
        if (inn.extras > 0) {
            row.addView(TextView(activity).apply {
                text = "Extras: ${inn.extras}"
                textSize = 10f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = roundedBg(Color.parseColor("#0FFFFFFF"), dp(4).toFloat())
            })
        }
        val scoreTxt = "${inn.runs}${if (inn.wickets == 10) "" else "/${inn.wickets}"}${if (inn.declared) "d" else ""}"
        row.addView(TextView(activity).apply {
            text = scoreTxt
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(
                if (inn.isCurrent) ContextCompat.getColor(context, R.color.primary)
                else Color.parseColor("#F1F5F9")
            )
            setPadding(dp(8), 0, 0, 0)
        })
        row.addView(TextView(activity).apply {
            text = "(${inn.oversFormatted ?: "0.0"} ov)"
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(dp(4), 0, 0, 0)
        })
        return row
    }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()
}

/**
 * Jersey chip, drawn from the SVG paths in pitch_jersey_svg()
 * (viewport 52x56): sleeves, body, collar and the number.
 * No drawable resources are involved, so team colours are exact.
 */
private class JerseyView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var primaryColor: Int = Color.parseColor("#1e3a8a")
    private var secondaryColor: Int = Color.WHITE
    var number: String = ""

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    fun setColors(primaryHex: String, secondaryHex: String) {
        primaryColor = parseJerseyColor(primaryHex, Color.parseColor("#1e3a8a"))
        secondaryColor = parseJerseyColor(secondaryHex, Color.WHITE)
        invalidate()
    }

    private fun parseJerseyColor(hex: String, fallback: Int): Int {
        return try {
            Color.parseColor(hex)
        } catch (_: Exception) {
            fallback
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val scale = minOf(width / 52f, height / 56f)
        val dx = (width - 52f * scale) / 2f
        val dy = (height - 56f * scale) / 2f
        canvas.save()
        canvas.translate(dx, dy)
        canvas.scale(scale, scale)
        fillPaint.color = primaryColor
        strokePaint.color = secondaryColor
        strokePaint.strokeWidth = 1.2f
        // Sleeves.
        canvas.drawPath(Path().apply {
            moveTo(0f, 12f); lineTo(6f, 8f); lineTo(16f, 16f); lineTo(14f, 26f); lineTo(4f, 24f); close()
        }, fillPaint)
        canvas.drawPath(Path().apply {
            moveTo(0f, 12f); lineTo(6f, 8f); lineTo(16f, 16f); lineTo(14f, 26f); lineTo(4f, 24f); close()
        }, strokePaint)
        canvas.drawPath(Path().apply {
            moveTo(52f, 12f); lineTo(46f, 8f); lineTo(36f, 16f); lineTo(38f, 26f); lineTo(48f, 24f); close()
        }, fillPaint)
        canvas.drawPath(Path().apply {
            moveTo(52f, 12f); lineTo(46f, 8f); lineTo(36f, 16f); lineTo(38f, 26f); lineTo(48f, 24f); close()
        }, strokePaint)
        // Body.
        val body = Path().apply {
            moveTo(16f, 4f)
            cubicTo(18f, 1f, 22f, 0f, 26f, 0f)
            cubicTo(30f, 0f, 34f, 1f, 36f, 4f)
            lineTo(46f, 8f); lineTo(36f, 16f); lineTo(36f, 54f); lineTo(16f, 54f)
            lineTo(16f, 16f); lineTo(6f, 8f); close()
        }
        canvas.drawPath(body, fillPaint)
        canvas.drawPath(body, strokePaint)
        // Collar + sleeve seams.
        strokePaint.strokeWidth = 1.5f
        canvas.drawPath(Path().apply {
            moveTo(19f, 3f); quadTo(26f, 8f, 33f, 3f)
        }, strokePaint)
        strokePaint.strokeWidth = 1f
        strokePaint.alpha = 153
        canvas.drawLine(5f, 17f, 14f, 22f, strokePaint)
        canvas.drawLine(47f, 17f, 38f, 22f, strokePaint)
        strokePaint.alpha = 255
        // Number.
        if (number.isNotBlank()) {
            textPaint.color = secondaryColor
            textPaint.textSize = 15f
            val y = 38f - (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText(number, 26f, y, textPaint)
        }
        canvas.restore()
    }
}

/**
 * Pitch line markings, ported from the SVG overlay in pitch_render()
 * (viewBox 0 0 100 200, stretched to the view bounds): outer rect,
 * halfway line, centre circle + spot, both boxes, six-yard boxes,
 * penalty spots and goals.
 */
private class PitchMarkingsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#40FFFFFF")
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#59FFFFFF")
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val sx = width / 100f
        val sy = height / 200f
        fun x(v: Float) = v * sx
        fun y(v: Float) = v * sy
        strokePaint.strokeWidth = maxOf(1f, width * 0.005f)
        // Outer rect + halfway line.
        canvas.drawRect(x(3f), y(2f), x(97f), y(198f), strokePaint)
        canvas.drawLine(x(3f), y(100f), x(97f), y(100f), strokePaint)
        // Centre circle + spot.
        val radius = 13f * sx
        canvas.drawCircle(x(50f), y(100f), radius, strokePaint)
        canvas.drawCircle(x(50f), y(100f), 1.2f * sx, fillPaint)
        // Top box, six-yard box, spot, goal.
        canvas.drawRect(x(20f), y(2f), x(80f), y(24f), strokePaint)
        canvas.drawRect(x(35f), y(2f), x(65f), y(12f), strokePaint)
        canvas.drawCircle(x(50f), y(9f), 1f * sx, fillPaint)
        canvas.drawRect(x(40f), y(0f), x(60f), y(3f), strokePaint)
        // Bottom box, six-yard box, spot, goal.
        canvas.drawRect(x(20f), y(176f), x(80f), y(198f), strokePaint)
        canvas.drawRect(x(35f), y(188f), x(65f), y(198f), strokePaint)
        canvas.drawCircle(x(50f), y(191f), 1f * sx, fillPaint)
        canvas.drawRect(x(40f), y(197f), x(60f), y(200f), strokePaint)
        // Mowing stripes (site's repeating gradient), subtle.
        val stripePaint = Paint().apply { color = Color.parseColor("#0A000000") }
        var top = 0f
        var on = true
        while (top < height) {
            if (on) canvas.drawRect(0f, top, width.toFloat(), minOf(top + 28f, height.toFloat()), stripePaint)
            top += 56f
            on = !on
        }
    }
}
