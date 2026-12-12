package net.eplayhd.app

import android.animation.Keyframe
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Native home list (Stitch rebuild). Sections in site order:
 * banner carousel, sport chips + status pills, the match/event list
 * (ALL event cards first, then ALL match cards, as on the site),
 * Sports Channels preview, Live Tournaments preview.
 *
 * Filters mirror the site's JS (assets/js/app.js applyMatchFilters):
 * they hide match cards only — event cards stay visible — status
 * "upcoming" also matches postponed, "completed" also matches
 * abandoned. Counts on the pills are the feed totals, as on the site.
 *
 * The visual system is Sharif's Stitch demo: surface-container cards
 * (#171F2E) with outline-variant hairlines, solid orange selected
 * chips, mono scores/timers, 48dp team tiles, footer Watch/Details
 * actions. All data rules from Phase 1/1.1 are preserved: countdown
 * window, frozen-HT badge, TEST Day N, lineup badge, STUMPS,
 * innings/toss/result text, pale-logo blending, breakStrategy.
 */

// ---- shared drawing helpers (code-built drawables, no new resources) ----

// Stitch palette (mirrors colors.xml). Kept as constants here because
// most home styling is built in code, not in layout XML.
internal val COLOR_SURFACE_CONTAINER: Int = Color.parseColor("#171F2E")
internal val COLOR_SURFACE_CONTAINER_HIGH: Int = Color.parseColor("#1E293B")
internal val COLOR_SURFACE_CONTAINER_HIGHEST: Int = Color.parseColor("#283548")
internal val COLOR_OUTLINE_VARIANT: Int = Color.parseColor("#263244")
internal val COLOR_OUTLINE: Int = Color.parseColor("#475569")
internal val COLOR_ON_PRIMARY: Int = Color.parseColor("#1C0B00")
internal val COLOR_PRIMARY_ORANGE: Int = Color.parseColor("#FF7A2F")

// Legacy aliases (same values as the Stitch tokens now).
internal val COLOR_SURFACE: Int = COLOR_SURFACE_CONTAINER
internal val COLOR_SURFACE_RAISED: Int = COLOR_SURFACE_CONTAINER_HIGH
internal val COLOR_BORDER: Int = COLOR_OUTLINE_VARIANT
internal val COLOR_MUTED: Int = Color.parseColor("#94A3B8")

internal fun roundedBg(
    color: Int,
    radiusPx: Float,
    strokeColor: Int? = null,
    strokePx: Int = 2
): GradientDrawable {
    return GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx
        setColor(color)
        if (strokeColor != null) setStroke(strokePx, strokeColor)
    }
}

internal fun blendColor(from: Int, to: Int, ratio: Float): Int {
    val inv = 1f - ratio
    return Color.argb(
        255,
        (Color.red(from) * inv + Color.red(to) * ratio).toInt(),
        (Color.green(from) * inv + Color.green(to) * ratio).toInt(),
        (Color.blue(from) * inv + Color.blue(to) * ratio).toInt()
    )
}

/**
 * Logo-tile background from a feed colour: the feed colour is kept
 * when it is dark/mid-tone, but a very light colour (e.g. a pale
 * club tile) is blended 62% toward the dark tile colour so the tile
 * never reads as a washed-out pale square on the dark card.
 */
internal fun logoTileBg(hex: String?, fallback: Int): Int {
    val base = parseColorSafe(hex, fallback)
    val luminance = 0.299f * Color.red(base) / 255f +
        0.587f * Color.green(base) / 255f +
        0.114f * Color.blue(base) / 255f
    return if (luminance > 0.72f) {
        blendColor(base, Color.parseColor("#1C2530"), 0.62f)
    } else {
        base
    }
}

internal fun ovalBg(color: Int): GradientDrawable {
    return GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }
}

internal fun parseColorSafe(hex: String?, fallback: Int): Int {
    if (hex.isNullOrBlank()) return fallback
    return try {
        Color.parseColor(hex.trim())
    } catch (_: Exception) {
        fallback
    }
}

internal fun View.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

internal fun formatCountdown(diffSeconds: Long): String {
    val d = diffSeconds.coerceAtLeast(0)
    val h = d / 3600
    val m = (d % 3600) / 60
    val s = d % 60
    return "%02d:%02d:%02d".format(Locale.US, h, m, s)
}

internal fun formatClockTime(startTs: Long?): String {
    if (startTs == null) return ""
    val fmt = SimpleDateFormat("h:mm a", Locale.US)
    fmt.timeZone = TimeZone.getDefault()
    return fmt.format(Date(startTs * 1000))
}

internal fun formatShortDate(startTs: Long?): String {
    if (startTs == null) return ""
    val fmt = SimpleDateFormat("d MMM", Locale.US)
    fmt.timeZone = TimeZone.getDefault()
    return fmt.format(Date(startTs * 1000))
}

internal fun tzAbbr(): String {
    return try {
        TimeZone.getDefault().getDisplayName(false, TimeZone.SHORT, Locale.US)
    } catch (_: Exception) {
        ""
    }
}

/** GMT offset label as the site shows it in the card footer, e.g.
 * "GMT+6" / "GMT-5" / "GMT+5:30" — the device zone's offset at the
 * match start (falls back to "now" when no start time is known). */
internal fun tzOffsetLabel(atTs: Long?): String {
    val atMs = (atTs ?: System.currentTimeMillis() / 1000) * 1000
    val totalMin = TimeZone.getDefault().getOffset(atMs) / 60000
    val sign = if (totalMin < 0) "-" else "+"
    val abs = kotlin.math.abs(totalMin)
    val h = abs / 60
    val m = abs % 60
    return if (m == 0) "GMT$sign$h" else "GMT$sign$h:%02d".format(Locale.US, m)
}

internal fun formatEventDate(startTs: Long?): String {
    if (startTs == null) return ""
    val fmt = SimpleDateFormat("d MMM yyyy, h:mm a", Locale.US)
    fmt.timeZone = TimeZone.getDefault()
    return fmt.format(Date(startTs * 1000))
}

/** Sport icon drawable for a feed sport name (emoji kept in labels). */
internal fun sportIconRes(sportName: String): Int {
    val s = sportName.lowercase()
    return when {
        s.contains("cricket") -> R.drawable.ic_sport_cricket
        s.contains("football") || s.contains("soccer") -> R.drawable.ic_sport_soccer
        else -> R.drawable.ic_nav_trophy
    }
}

/** Icon tint: cricket/trophy orange, football sky (as in the demo). */
internal fun sportIconTintRes(sportName: String): Int {
    val s = sportName.lowercase()
    return when {
        s.contains("football") || s.contains("soccer") -> R.color.tertiary
        else -> R.color.primary
    }
}

internal fun statusBadgeColors(status: String, isStumps: Boolean): Pair<Int, String> {
    if (isStumps) return Pair(Color.parseColor("#92400E"), "STUMPS")
    return when (status) {
        "live" -> Pair(Color.parseColor("#DC2626"), "LIVE")
        "completed" -> Pair(Color.parseColor("#334155"), "COMPLETED")
        "abandoned" -> Pair(Color.parseColor("#334155"), "ABANDONED")
        "postponed" -> Pair(Color.parseColor("#92400E"), "POSTPONED")
        else -> Pair(Color.parseColor("#1D4ED8"), "UPCOMING")
    }
}

internal fun applyStatusBadge(view: TextView, status: String, isStumps: Boolean) {
    val (bg, label) = statusBadgeColors(status, isStumps)
    view.text = if (status == "live" && !isStumps) "● $label" else label
    view.background = roundedBg(bg, 999f)
    view.setTextColor(Color.WHITE)
    view.letterSpacing = 0.05f
}

// internal (not private): the internal ViewHolders' bind() functions take
// HomeItem subtypes, and a private-in-file type must not leak through
// an internal function — kotlinc rejects it (this broke the v1.0.5 build).
internal sealed interface HomeItem {
    data class Banner(val banners: List<FeedBanner>, val durationSeconds: Int) : HomeItem
    data class Filters(val sports: List<String>, val counts: FeedCounts) : HomeItem
    data class EventItem(val event: FeedEvent) : HomeItem
    data class MatchItem(val match: FeedMatch) : HomeItem
    data class Header(val title: String, val showViewAll: Boolean, val targetScreen: String) : HomeItem
    data class ChannelItem(val channel: FeedChannel) : HomeItem
    data class TournamentItem(val tournament: FeedTournamentPreview) : HomeItem
    data class Empty(val text: String) : HomeItem
}

class HomeAdapter(
    private val onOpenUrl: (String) -> Unit,
    private val onOpenExternal: (String) -> Unit,
    private val onPlay: (kind: String, slug: String, title: String, webUrl: String) -> Unit,
    private val onShowList: (String) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        private const val TYPE_BANNER = 0
        private const val TYPE_FILTERS = 1
        private const val TYPE_EVENT = 2
        private const val TYPE_MATCH = 3
        private const val TYPE_HEADER = 4
        private const val TYPE_CHANNEL = 5
        private const val TYPE_TOURNAMENT = 6
        private const val TYPE_EMPTY = 7

        /** Grid span count used by MainActivity's GridLayoutManager. */
        const val SPAN_COUNT = 6
        private const val COUNTDOWN_WINDOW_SECONDS = 48L * 3600L
    }

    private var data: HomeFeedData? = null
    private var items: List<HomeItem> = emptyList()
    private var selectedSport: String = "all"
    private var selectedStatus: String = "all"
    private var nowSeconds: Long = System.currentTimeMillis() / 1000
    private var tickSeconds: Int = 0
    private var homeVisible: Boolean = true
    private var attachedRecyclerView: RecyclerView? = null

    // ---- whole-app TV Mode ----
    // tvMode: text/tile scaling + focus rings (see TvMode). twoColumn:
    // on wide screens in TV Mode the cards use two columns instead of
    // the phone's single column, so a TV never shows one narrow
    // phone-width column. Both are set by MainActivity before the
    // adapter is attached; setTvMode() also covers a live toggle.
    private var tvMode: Boolean = false
    private var twoColumn: Boolean = false

    fun setTvMode(enabled: Boolean, wide: Boolean) {
        if (tvMode == enabled && twoColumn == wide) return
        tvMode = enabled
        twoColumn = wide
        notifyDataSetChanged()
    }

    fun setHomeVisible(visible: Boolean) {
        homeVisible = visible
    }

    fun isHomeVisible(): Boolean = homeVisible

    fun setData(newData: HomeFeedData) {
        data = newData
        rebuild()
    }

    fun selectSport(sport: String) {
        if (selectedSport == sport) return
        selectedSport = sport
        rebuild()
    }

    fun selectStatus(status: String) {
        if (selectedStatus == status) return
        selectedStatus = status
        rebuild()
    }

    fun selectedSport(): String = selectedSport
    fun selectedStatus(): String = selectedStatus

    private fun statusGroup(status: String): String = when (status) {
        "postponed" -> "upcoming"
        "abandoned" -> "completed"
        else -> status
    }

    private fun matchVisible(match: FeedMatch): Boolean {
        if (selectedStatus != "all" && statusGroup(match.effectiveStatus) != selectedStatus) return false
        if (selectedSport != "all" && match.sportNameResolved != selectedSport) return false
        return true
    }

    private fun rebuild() {
        val d = data
        if (d == null) {
            items = emptyList()
            notifyDataSetChanged()
            return
        }
        val list = mutableListOf<HomeItem>()
        if (d.banners.isNotEmpty()) {
            list.add(HomeItem.Banner(d.banners, d.settings.sliderDurationSeconds))
        }
        list.add(HomeItem.Filters(d.sports, d.counts))
        // Site grid order: all event cards first, then all match cards.
        for (event in d.events) list.add(HomeItem.EventItem(event))
        val visibleMatches = d.matches.filter { matchVisible(it) }
        for (match in visibleMatches) list.add(HomeItem.MatchItem(match))
        if (visibleMatches.isEmpty()) {
            if (d.matches.isEmpty() && d.events.isEmpty()) {
                list.add(HomeItem.Empty("No matches scheduled yet."))
            } else {
                list.add(HomeItem.Empty("No matches in this view at the moment."))
            }
        }
        if (d.channels.isNotEmpty()) {
            list.add(
                HomeItem.Header(
                    "Sports Channels",
                    d.channelsTotal > d.channelsLimit,
                    ListsAdapter.KIND_CHANNELS
                )
            )
            for (channel in d.channels) list.add(HomeItem.ChannelItem(channel))
        }
        if (d.tournaments.isNotEmpty()) {
            list.add(
                HomeItem.Header(
                    "Live Tournaments",
                    d.tournamentsTotal > d.tournamentsLimit,
                    ListsAdapter.KIND_TOURNAMENTS
                )
            )
            for (tournament in d.tournaments) list.add(HomeItem.TournamentItem(tournament))
        }
        items = list
        notifyDataSetChanged()
    }

    /** One Handler tick from MainActivity: update visible countdowns and
        football clocks. Does nothing when the home view is hidden. */
    fun tick(nowSec: Long) {
        if (!homeVisible) return
        nowSeconds = nowSec
        tickSeconds = (tickSeconds + 1) % 60
        val rv = attachedRecyclerView ?: return
        for (i in 0 until rv.childCount) {
            val holder = rv.getChildViewHolder(rv.getChildAt(i))
            when (holder) {
                is BannerViewHolder -> holder.updateTick(nowSec)
                is MatchViewHolder -> holder.updateTick(nowSec, tickSeconds)
                is EventViewHolder -> holder.updateTick(nowSec)
            }
        }
    }

    // Single-column list, exactly like the site's mobile home — one
    // match/event/channel/tournament card per row. The old
    // half/third-width spans squeezed team names until words broke
    // mid-word ("Totte/nham"). Every item takes the full span.
    // TV Mode on a wide screen is the one exception: cards take half
    // the span (two columns), so the grid uses the TV's width
    // instead of one narrow phone column. Narrow TV-mode screens
    // (a phone with the mode on) stay single-column.
    fun spanSize(position: Int): Int {
        if (!tvMode || !twoColumn) return SPAN_COUNT
        return when (items.getOrNull(position)) {
            is HomeItem.MatchItem,
            is HomeItem.EventItem,
            is HomeItem.ChannelItem,
            is HomeItem.TournamentItem -> SPAN_COUNT / 2
            else -> SPAN_COUNT
        }
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        attachedRecyclerView = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        if (attachedRecyclerView === recyclerView) attachedRecyclerView = null
    }

    override fun getItemCount(): Int = items.size

    override fun getItemViewType(position: Int): Int = when (items[position]) {
        is HomeItem.Banner -> TYPE_BANNER
        is HomeItem.Filters -> TYPE_FILTERS
        is HomeItem.EventItem -> TYPE_EVENT
        is HomeItem.MatchItem -> TYPE_MATCH
        is HomeItem.Header -> TYPE_HEADER
        is HomeItem.ChannelItem -> TYPE_CHANNEL
        is HomeItem.TournamentItem -> TYPE_TOURNAMENT
        is HomeItem.Empty -> TYPE_EMPTY
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_BANNER -> BannerViewHolder(
                inflater.inflate(R.layout.item_home_banner, parent, false), this
            )
            TYPE_FILTERS -> FiltersViewHolder(
                inflater.inflate(R.layout.item_home_filters, parent, false), this
            )
            TYPE_EVENT -> EventViewHolder(
                inflater.inflate(R.layout.item_event_card, parent, false), this
            )
            TYPE_MATCH -> MatchViewHolder(
                inflater.inflate(R.layout.item_match_card, parent, false), this
            )
            TYPE_HEADER -> HeaderViewHolder(
                inflater.inflate(R.layout.item_home_section_header, parent, false), this
            )
            TYPE_CHANNEL -> ChannelViewHolder(
                inflater.inflate(R.layout.item_list_channel, parent, false), this
            )
            TYPE_TOURNAMENT -> TournamentViewHolder(
                inflater.inflate(R.layout.item_list_tournament, parent, false), this
            )
            else -> EmptyViewHolder(
                inflater.inflate(R.layout.item_home_empty, parent, false)
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = items[position]) {
            is HomeItem.Banner -> (holder as BannerViewHolder).bind(item)
            is HomeItem.Filters -> (holder as FiltersViewHolder).bind(item)
            is HomeItem.EventItem -> (holder as EventViewHolder).bind(item.event)
            is HomeItem.MatchItem -> (holder as MatchViewHolder).bind(item.match)
            is HomeItem.Header -> (holder as HeaderViewHolder).bind(item)
            is HomeItem.ChannelItem -> (holder as ChannelViewHolder).bind(item.channel)
            is HomeItem.TournamentItem -> (holder as TournamentViewHolder).bind(item.tournament)
            is HomeItem.Empty -> (holder as EmptyViewHolder).bind(item.text)
        }
        // Freshly bound holders show the current clock immediately.
        when (holder) {
            is BannerViewHolder -> holder.updateTick(nowSeconds)
            is MatchViewHolder -> holder.updateTick(nowSeconds, tickSeconds)
            is EventViewHolder -> holder.updateTick(nowSeconds)
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        super.onViewRecycled(holder)
        if (holder is BannerViewHolder) holder.stopAutoAdvance()
        if (holder is ChannelViewHolder) holder.stopPulse()
        if (holder is MatchViewHolder) holder.stopBadgeAnimation()
        if (holder is MatchViewHolder) holder.stopTossAnimation()
    }

    override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
        super.onViewDetachedFromWindow(holder)
        if (holder is BannerViewHolder) holder.stopAutoAdvance()
    }

    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
        super.onViewAttachedToWindow(holder)
        if (holder is BannerViewHolder) holder.startAutoAdvance()
    }

    internal fun openMatch(match: FeedMatch) {
        // Site link rule: page_type "page" opens the match page; otherwise
        // a match_link opens externally; otherwise the match page.
        // Native player (v1.0.7): playable matches play directly in
        // StreamPlayerActivity with the match info below the video;
        // it falls back to the WebView itself when no server can
        // play natively.
        if (match.pageType == "page" || match.matchLink.isBlank()) {
            val slug = match.slug.ifBlank { match.id }
            if (slug.isNotBlank()) {
                onPlay(
                    "match",
                    slug,
                    "${match.teamA.name} vs ${match.teamB.name}",
                    match.webUrl
                )
            } else if (match.webUrl.isNotBlank()) {
                onOpenUrl(match.webUrl)
            }
        } else {
            onOpenExternal(match.matchLink)
        }
    }

    internal fun openBanner(banner: FeedBanner) {
        val link = banner.link
        when (link.kind) {
            "external" -> {
                // NOTE: the feed's link.web_url is "https://eplayhd.net" +
                // href even for external links, so use the raw url here.
                val url = link.url.orEmpty()
                if (url.isNotBlank()) onOpenExternal(url)
            }
            "match", "tournament", "internal" -> {
                val webUrl = link.webUrl.orEmpty()
                if (webUrl.startsWith("https://eplayhd.net")) {
                    onOpenUrl(webUrl)
                } else {
                    val url = link.url.orEmpty()
                    if (url.startsWith("/")) onOpenUrl("https://eplayhd.net$url")
                    else if (url.isNotBlank()) onOpenExternal(url)
                }
            }
            else -> Unit
        }
    }

    // ---- banner carousel ----

    private inner class BannerSlideAdapter(
        private val banners: List<FeedBanner>
    ) : RecyclerView.Adapter<BannerSlideAdapter.SlideHolder>() {

        inner class SlideHolder(view: View) : RecyclerView.ViewHolder(view) {
            val image: ImageView = view.findViewById(R.id.slideImage)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SlideHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_home_banner_slide, parent, false)
            return SlideHolder(view)
        }

        override fun getItemCount(): Int = banners.size

        override fun onBindViewHolder(holder: SlideHolder, position: Int) {
            val banner = banners[position]
            // The slide reserves its height with the dark background
            // (see the layout); the artwork fades in when it arrives
            // instead of popping in over an empty frame.
            val url = banner.imageUrl.orEmpty()
            holder.image.alpha = 0f
            ImageLoader.loadBanner(url, holder.image) {
                if (holder.image.tag == url) {
                    holder.image.animate().alpha(1f).setDuration(180).start()
                }
            }
            holder.itemView.setOnClickListener { openBanner(banner) }
        }
    }

    internal inner class BannerViewHolder(
        view: View,
        private val adapter: HomeAdapter
    ) : RecyclerView.ViewHolder(view) {
        private val cardView: FrameLayout = view.findViewById(R.id.bannerCard)
        private val pager: RecyclerView = view.findViewById(R.id.bannerPager)
        private val scrim: View = view.findViewById(R.id.bannerScrim)
        private val teamLogosRow: LinearLayout = view.findViewById(R.id.bannerTeamLogos)
        private val teamLogoA: ImageView = view.findViewById(R.id.bannerTeamLogoA)
        private val teamLogoB: ImageView = view.findViewById(R.id.bannerTeamLogoB)
        private val badgeText: TextView = view.findViewById(R.id.bannerBadge)
        private val fixtureText: TextView = view.findViewById(R.id.bannerFixture)
        private val titleText: TextView = view.findViewById(R.id.bannerTitle)
        private val subtitleText: TextView = view.findViewById(R.id.bannerSubtitle)
        private val countdownText: TextView = view.findViewById(R.id.bannerCountdown)
        private val prevButton: TextView = view.findViewById(R.id.bannerPrev)
        private val nextButton: TextView = view.findViewById(R.id.bannerNext)
        private val dotsRow: LinearLayout = view.findViewById(R.id.bannerDots)
        private val layoutManager =
            LinearLayoutManager(view.context, LinearLayoutManager.HORIZONTAL, false)
        private val autoHandler = Handler(Looper.getMainLooper())
        private var banners: List<FeedBanner> = emptyList()
        private var durationSeconds: Int = 6
        private var currentIndex: Int = 0
        private var autoRunnable: Runnable? = null
        private val dotWidthAnimators = HashMap<View, ValueAnimator>()

        init {
            pager.layoutManager = layoutManager
            PagerSnapHelper().attachToRecyclerView(pager)
            // Stitch hero card: 16dp radius, outline-variant hairline,
            // artwork clipped to the card's corners.
            cardView.background = roundedBg(
                COLOR_SURFACE_CONTAINER,
                cardView.dp(16).toFloat(),
                COLOR_OUTLINE_VARIANT,
                cardView.dp(1)
            )
            cardView.clipToOutline = true
            val circleBg = ContextCompat.getDrawable(
                cardView.context, R.drawable.bg_circle_outline
            )
            prevButton.background = circleBg
            nextButton.background = circleBg
            teamLogoA.background = roundedBg(
                Color.parseColor("#CC0B0F17"),
                teamLogoA.dp(10).toFloat()
            )
            teamLogoA.setPadding(teamLogoA.dp(4), teamLogoA.dp(4), teamLogoA.dp(4), teamLogoA.dp(4))
            teamLogoB.background = roundedBg(
                Color.parseColor("#CC0B0F17"),
                teamLogoB.dp(10).toFloat()
            )
            teamLogoB.setPadding(teamLogoB.dp(4), teamLogoB.dp(4), teamLogoB.dp(4), teamLogoB.dp(4))
            // Three-stop scrim: clear at the top, deep at the bottom,
            // so the title stays readable over any artwork.
            val gradient = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.TRANSPARENT,
                    Color.parseColor("#66000000"),
                    Color.parseColor("#E6000000")
                )
            )
            scrim.background = gradient
            pager.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                    if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                        val pos = layoutManager.findFirstVisibleItemPosition()
                        if (pos >= 0 && pos != currentIndex) {
                            currentIndex = pos
                            showOverlay()
                            updateDots()
                        }
                        restartAutoAdvance()
                    }
                }
            })
            prevButton.setOnClickListener { moveTo(currentIndex - 1) }
            nextButton.setOnClickListener { moveTo(currentIndex + 1) }
        }

        fun bind(item: HomeItem.Banner) {
            stopAutoAdvance()
            applySixteenNineCardHeight()
            banners = item.banners
            durationSeconds = if (item.durationSeconds > 0) item.durationSeconds else 6
            currentIndex = 0
            pager.adapter = BannerSlideAdapter(banners)
            pager.scrollToPosition(0)
            val single = banners.size <= 1
            prevButton.visibility = if (single) View.GONE else View.VISIBLE
            nextButton.visibility = if (single) View.GONE else View.VISIBLE
            dotsRow.visibility = if (single) View.GONE else View.VISIBLE
            buildDots()
            showOverlay()
            updateDots()
            startAutoAdvance()
            // TV Mode: scale the overlay texts; the slide itself is
            // image-only. Prev/next arrows become D-pad-focusable.
            TvMode.applyTextSizes(itemView, tvMode)
            TvMode.makeFocusable(prevButton, tvMode)
            TvMode.makeFocusable(nextButton, tvMode)
        }

        /** Website hero: the card is 16:9 of its measured width
         * (never shorter than the old 176dp floor), so the
         * cover artwork fills the card exactly like the site
         * slider. Re-measured on every bind, so rotation
         * re-fits the card. */
        private fun applySixteenNineCardHeight() {
            cardView.post {
                val w = cardView.width
                if (w <= 0) return@post
                val params = cardView.layoutParams
                params.height = maxOf(cardView.dp(176), w * 9 / 16)
                cardView.layoutParams = params
            }
        }

        private fun buildDots() {
            dotWidthAnimators.values.forEach { it.cancel() }
            dotWidthAnimators.clear()
            dotsRow.removeAllViews()
            val ctx = dotsRow.context
            for (i in banners.indices) {
                val dot = View(ctx)
                val size = dot.dp(6)
                dot.layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    marginStart = dot.dp(3)
                    marginEnd = dot.dp(3)
                }
                dotsRow.addView(dot)
            }
            updateDots()
        }

        private fun updateDots() {
            for (i in 0 until dotsRow.childCount) {
                val dot = dotsRow.getChildAt(i)
                val active = i == currentIndex
                val color = if (active) {
                    ContextCompat.getColor(dot.context, R.color.primary)
                } else {
                    COLOR_OUTLINE
                }
                val targetWidth = if (active) dot.dp(24) else dot.dp(6)
                val params = dot.layoutParams as LinearLayout.LayoutParams
                params.height = dot.dp(6)
                params.marginStart = dot.dp(3)
                params.marginEnd = dot.dp(3)
                dot.background = roundedBg(color, 999f)
                // Animate the active-dot widening (site: transition-all
                // w-6 vs w-2) instead of swapping widths instantly.
                // When the width is already right (e.g. scroll-idle
                // refires), skip the animation entirely.
                dotWidthAnimators.remove(dot)?.cancel()
                if (params.width == targetWidth) {
                    params.width = targetWidth
                    dot.layoutParams = params
                } else {
                    val animator = ValueAnimator.ofInt(params.width, targetWidth).apply {
                        duration = 200
                        addUpdateListener { animation ->
                            val lp = dot.layoutParams as LinearLayout.LayoutParams
                            lp.width = animation.animatedValue as Int
                            dot.layoutParams = lp
                        }
                    }
                    dotWidthAnimators[dot] = animator
                    dot.layoutParams = params
                    animator.start()
                }
            }
        }

        private fun showOverlay() {
            val banner = banners.getOrNull(currentIndex) ?: return
            // Orange fixture pill (top-right) only when the banner
            // carries a real match: "BAN vs MAS • 25 Sep". Otherwise
            // the team logos take the top-right corner, as before.
            val match = banner.match
            val hasFixture = match != null &&
                match.teamA.name.isNotBlank() && match.teamB.name.isNotBlank()
            if (hasFixture && match != null) {
                fixtureText.visibility = View.VISIBLE
                val shortA = match.teamA.shortName.ifBlank { match.teamA.initials }
                val shortB = match.teamB.shortName.ifBlank { match.teamB.initials }
                val date = formatShortDate(match.startTs)
                fixtureText.text = if (date.isBlank()) {
                    "$shortA vs $shortB"
                } else {
                    "$shortA vs $shortB • $date"
                }
                fixtureText.typeface = Typeface.MONOSPACE
                fixtureText.background = roundedBg(COLOR_PRIMARY_ORANGE, 999f)
                fixtureText.setTextColor(COLOR_ON_PRIMARY)
                teamLogosRow.visibility = View.GONE
            } else {
                fixtureText.visibility = View.GONE
                if (banner.teamLogos.isNotEmpty()) {
                    teamLogosRow.visibility = View.VISIBLE
                    ImageLoader.loadBanner(banner.teamLogos.getOrNull(0), teamLogoA)
                    if (banner.teamLogos.size > 1) {
                        teamLogoB.visibility = View.VISIBLE
                        ImageLoader.loadBanner(banner.teamLogos[1], teamLogoB)
                    } else {
                        teamLogoB.visibility = View.GONE
                    }
                } else {
                    teamLogosRow.visibility = View.GONE
                }
            }
            // Badge pill (top-left): the feed label, or a red LIVE
            // pill for live banners without a label.
            val label = banner.badgeLabel.orEmpty()
            if (label.isBlank() && !banner.isLive) {
                badgeText.visibility = View.GONE
            } else {
                badgeText.visibility = View.VISIBLE
                badgeText.text = if (label.isBlank()) "● LIVE" else label
                val bg = when {
                    banner.isLive || banner.badgeType == "live" -> Color.parseColor("#DC2626")
                    banner.badgeType == "watch_now" -> COLOR_PRIMARY_ORANGE
                    else -> COLOR_SURFACE_CONTAINER_HIGHEST
                }
                badgeText.background = if (bg == COLOR_SURFACE_CONTAINER_HIGHEST) {
                    roundedBg(bg, 999f, COLOR_OUTLINE_VARIANT, badgeText.dp(1))
                } else {
                    roundedBg(bg, 999f)
                }
                badgeText.setTextColor(Color.WHITE)
            }
            titleText.text = banner.title
            if (banner.subtitle.isBlank()) {
                subtitleText.visibility = View.GONE
            } else {
                subtitleText.visibility = View.VISIBLE
                subtitleText.text = banner.subtitle
            }
            updateTick(System.currentTimeMillis() / 1000)
        }

        fun updateTick(nowSec: Long) {
            val banner = banners.getOrNull(currentIndex) ?: return
            if (banner.badgeType == "upcoming" && banner.countdownTargetTs != null) {
                countdownText.visibility = View.VISIBLE
                val diff = banner.countdownTargetTs - nowSec
                countdownText.text = "Starts in " + formatCountdown(diff)
            } else {
                countdownText.visibility = View.GONE
            }
        }

        private fun moveTo(index: Int) {
            if (banners.isEmpty()) return
            val target = ((index % banners.size) + banners.size) % banners.size
            currentIndex = target
            pager.smoothScrollToPosition(target)
            showOverlay()
            updateDots()
            restartAutoAdvance()
        }

        fun startAutoAdvance() {
            if (banners.size <= 1) return
            stopAutoAdvance()
            val runnable = object : Runnable {
                override fun run() {
                    if (adapter.isHomeVisible() && banners.size > 1) {
                        moveTo(currentIndex + 1)
                    } else {
                        restartAutoAdvance()
                    }
                }
            }
            autoRunnable = runnable
            autoHandler.postDelayed(runnable, durationSeconds * 1000L)
        }

        private fun restartAutoAdvance() {
            if (autoRunnable == null) return
            startAutoAdvance()
        }

        fun stopAutoAdvance() {
            autoRunnable?.let { autoHandler.removeCallbacks(it) }
            autoRunnable = null
        }
    }

    // ---- filters ----

    internal inner class FiltersViewHolder(
        view: View,
        private val adapter: HomeAdapter
    ) : RecyclerView.ViewHolder(view) {
        private val sportChips: LinearLayout = view.findViewById(R.id.sportChips)
        private val statusPills: LinearLayout = view.findViewById(R.id.statusPills)
        private val sportRow: View = view.findViewById(R.id.sportChipsRow)

        fun bind(item: HomeItem.Filters) {
            val ctx = itemView.context
            val primary = ContextCompat.getColor(ctx, R.color.primary)
            val onPrimary = ContextCompat.getColor(ctx, R.color.on_primary)
            val onSurface = ContextCompat.getColor(ctx, R.color.text_primary)
            val onSurfaceVariant = ContextCompat.getColor(ctx, R.color.text_secondary)

            // Stitch chips: selected = solid orange with dark text;
            // unselected = surface-container-high with an
            // outline-variant hairline. Sport chips show only the
            // emoji already in the feed sport name; the Live pill
            // carries a red dot. The two states must be unmistakable
            // at a glance.
            fun chipBackground(active: Boolean) = if (active) {
                roundedBg(primary, 999f)
            } else {
                roundedBg(COLOR_SURFACE_CONTAINER_HIGH, 999f, COLOR_OUTLINE_VARIANT, itemView.dp(1))
            }

            sportRow.visibility = if (item.sports.size > 1) View.VISIBLE else View.GONE
            sportChips.removeAllViews()
            if (item.sports.size > 1) {
                val names = listOf("All Sports") + item.sports
                for (name in names) {
                    val key = if (name == "All Sports") "all" else name
                    val active = adapter.selectedSport() == key
                    val chip = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(tvDp(16), tvDp(8), tvDp(16), tvDp(8))
                        background = chipBackground(active)
                    }
                    chip.layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = chip.tvDp(8) }
                    // No vector icon: the feed sport name already
                    // carries its emoji (e.g. "🏏 Cricket"), which is
                    // the icon Sharif wants. Adding the vector too
                    // showed a doubled icon.
                    val label = TextView(ctx).apply {
                        text = name
                        textSize = 11f
                        setTextColor(if (active) onPrimary else onSurface)
                        typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                        letterSpacing = 0.02f
                    }
                    chip.addView(label)
                    chip.setOnClickListener { adapter.selectSport(key) }
                    sportChips.addView(chip)
                }
            }

            statusPills.removeAllViews()
            // Status chips carry the count inside a small dark circle,
            // as in Sharif's screenshot ("All ⑭", "Live ⓪"): label +
            // circle. Selected chip = solid orange with a darker
            // circle; unselected = dark pill + slate circle.
            val pills = listOf(
                Triple("all", "All", item.counts.all),
                Triple("live", "Live", item.counts.live),
                Triple("upcoming", "Upcoming", item.counts.upcoming),
                Triple("completed", "Completed", item.counts.completed)
            )
            for ((key, label, count) in pills) {
                val active = adapter.selectedStatus() == key
                val pill = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(tvDp(10), tvDp(6), tvDp(10), tvDp(6))
                    background = chipBackground(active)
                }
                val labelView = TextView(ctx).apply {
                    text = label
                    textSize = 11f
                    setTextColor(if (active) onPrimary else onSurfaceVariant)
                    typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    letterSpacing = 0.02f
                }
                pill.addView(labelView)
                val countView = TextView(ctx).apply {
                    text = count.toString()
                    textSize = 10f
                    setTextColor(if (active) Color.WHITE else onSurfaceVariant)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    minWidth = tvDp(20)
                    setPadding(tvDp(5), 0, tvDp(5), 0)
                    background = ovalBg(
                        if (active) Color.parseColor("#7C2D12")
                        else COLOR_SURFACE_CONTAINER_HIGHEST
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        tvDp(20)
                    ).apply { marginStart = tvDp(6) }
                }
                pill.addView(countView)
                pill.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = pill.tvDp(6) }
                pill.setOnClickListener { adapter.selectStatus(key) }
                statusPills.addView(pill)
            }
            // TV Mode: chips/pills are rebuilt on every bind, so
            // focus flags are set here and text scales via the walk.
            for (i in 0 until sportChips.childCount) {
                TvMode.makeFocusable(sportChips.getChildAt(i), tvMode)
            }
            for (i in 0 until statusPills.childCount) {
                TvMode.makeFocusable(statusPills.getChildAt(i), tvMode)
            }
            TvMode.applyTextSizes(itemView, tvMode)
        }
    }

    // ---- event card ----

    internal inner class EventViewHolder(
        view: View,
        private val adapter: HomeAdapter
    ) : RecyclerView.ViewHolder(view) {
        private val logoWrap: FrameLayout = view.findViewById(R.id.eventLogoWrap)
        private val logoImage: ImageView = view.findViewById(R.id.eventLogo)
        private val logoFallback: TextView = view.findViewById(R.id.eventLogoFallback)
        private val nameText: TextView = view.findViewById(R.id.eventName)
        private val typeLabel: TextView = view.findViewById(R.id.eventTypeLabel)
        private val yearText: TextView = view.findViewById(R.id.eventYear)
        private val dateText: TextView = view.findViewById(R.id.eventDateLine)
        private val statusBadge: TextView = view.findViewById(R.id.eventStatusBadge)
        private val featuredBadge: TextView = view.findViewById(R.id.eventFeaturedBadge)
        private val descriptionText: TextView = view.findViewById(R.id.eventDescription)
        private val countdownRow: LinearLayout = view.findViewById(R.id.eventCountdownRow)
        private val countdownH: TextView = view.findViewById(R.id.eventCountdownH)
        private val countdownM: TextView = view.findViewById(R.id.eventCountdownM)
        private val countdownS: TextView = view.findViewById(R.id.eventCountdownS)
        private val footerText: TextView = view.findViewById(R.id.eventFooterText)
        private var event: FeedEvent? = null

        init {
            view.background = roundedBg(
                COLOR_SURFACE_CONTAINER,
                view.dp(16).toFloat(),
                COLOR_OUTLINE_VARIANT,
                view.dp(1)
            )
            logoWrap.background = ovalBg(COLOR_SURFACE_CONTAINER_HIGH)
            typeLabel.background = roundedBg(COLOR_SURFACE_CONTAINER_HIGH, 999f)
            typeLabel.letterSpacing = 0.05f
            countdownH.typeface = Typeface.MONOSPACE
            countdownM.typeface = Typeface.MONOSPACE
            countdownS.typeface = Typeface.MONOSPACE
            view.setOnClickListener {
                event?.let { adapter.onPlay("event", it.slug, it.name, it.webUrl) }
            }
        }

        fun bind(ev: FeedEvent) {
            event = ev
            ImageLoader.load(ev.logoUrl, logoImage, logoFallback, "E")
            nameText.text = ev.name
            if (ev.year.isNullOrBlank()) {
                yearText.visibility = View.GONE
            } else {
                yearText.visibility = View.VISIBLE
                yearText.text = ev.year
            }
            val dateLine = formatEventDate(ev.startTs)
            dateText.text = if (ev.location.isBlank()) dateLine else "$dateLine • ${ev.location}"
            dateText.visibility = if (dateLine.isBlank() && ev.location.isBlank()) View.GONE else View.VISIBLE
            applyStatusBadge(statusBadge, ev.effectiveStatus, false)
            featuredBadge.visibility = if (ev.isPriority) View.VISIBLE else View.GONE
            if (ev.description.isBlank()) {
                descriptionText.visibility = View.GONE
            } else {
                descriptionText.visibility = View.VISIBLE
                descriptionText.text = ev.description
            }
            countdownRow.visibility = if (ev.effectiveStatus == "upcoming") View.VISIBLE else View.GONE
            footerText.visibility = when (ev.effectiveStatus) {
                "live" -> {
                    footerText.text = "Watch now →"
                    footerText.setTextColor(
                        ContextCompat.getColor(footerText.context, R.color.primary)
                    )
                    View.VISIBLE
                }
                "completed" -> {
                    footerText.text = "Event ended"
                    footerText.setTextColor(
                        ContextCompat.getColor(footerText.context, R.color.text_secondary)
                    )
                    View.VISIBLE
                }
                else -> View.GONE
            }
            updateTick(System.currentTimeMillis() / 1000)
            // TV Mode: bigger logo tile, scaled text, orange focus ring.
            TvMode.resizeSquare(logoWrap, 48)
            TvMode.applyTextSizes(itemView, tvMode)
            TvMode.applyFocusRing(itemView, 16)
        }

        fun updateTick(nowSec: Long) {
            val ev = event ?: return
            if (ev.effectiveStatus != "upcoming" || ev.startTs == null) return
            val diff = (ev.startTs - nowSec).coerceAtLeast(0)
            countdownH.text = "%02d".format(Locale.US, diff / 3600)
            countdownM.text = "%02d".format(Locale.US, (diff % 3600) / 60)
            countdownS.text = "%02d".format(Locale.US, diff % 60)
        }
    }

    // ---- match card (Stitch 3-column grid) ----

    internal inner class MatchViewHolder(
        view: View,
        private val adapter: HomeAdapter
    ) : RecyclerView.ViewHolder(view) {
        private val headerColumn: LinearLayout = view.findViewById(R.id.headerColumn)
        private val formatBadge: TextView = view.findViewById(R.id.formatBadge)
        private val testDayBadge: TextView = view.findViewById(R.id.testDayBadge)
        private val matchLabelBadge: TextView = view.findViewById(R.id.matchLabelBadge)
        private val tournLogoWrap: FrameLayout = view.findViewById(R.id.tournLogoWrap)
        private val tournLogo: ImageView = view.findViewById(R.id.tournLogo)
        private val tournInitials: TextView = view.findViewById(R.id.tournInitials)
        private val tournamentName: TextView = view.findViewById(R.id.tournamentName)
        private val seasonRow: LinearLayout = view.findViewById(R.id.seasonRow)
        private val seasonText: TextView = view.findViewById(R.id.seasonText)
        private val sportPill: LinearLayout = view.findViewById(R.id.sportPill)
        private val sportPillText: TextView = view.findViewById(R.id.sportPillText)
        private val statusBadge: TextView = view.findViewById(R.id.statusBadge)
        private val lineupBadge: TextView = view.findViewById(R.id.lineupBadge)
        private val priorityStar: TextView = view.findViewById(R.id.priorityStar)

        private val logoWrapA: FrameLayout = view.findViewById(R.id.logoWrapA)
        private val logoA: ImageView = view.findViewById(R.id.logoA)
        private val initialsA: TextView = view.findViewById(R.id.initialsA)
        private val nameA: TextView = view.findViewById(R.id.nameA)
        private val scoreTextA: TextView = view.findViewById(R.id.scoreTextA)
        private val oversTextA: TextView = view.findViewById(R.id.oversTextA)
        private val logoWrapB: FrameLayout = view.findViewById(R.id.logoWrapB)
        private val logoB: ImageView = view.findViewById(R.id.logoB)
        private val initialsB: TextView = view.findViewById(R.id.initialsB)
        private val nameB: TextView = view.findViewById(R.id.nameB)
        private val scoreTextB: TextView = view.findViewById(R.id.scoreTextB)
        private val oversTextB: TextView = view.findViewById(R.id.oversTextB)

        private val centerScore: TextView = view.findViewById(R.id.centerScore)
        private val centerPill: TextView = view.findViewById(R.id.centerPill)
        private val startsInLabel: TextView = view.findViewById(R.id.startsInLabel)
        private val countdownBoxes: LinearLayout = view.findViewById(R.id.countdownBoxes)
        private val cdH: TextView = view.findViewById(R.id.cdH)
        private val cdM: TextView = view.findViewById(R.id.cdM)
        private val cdS: TextView = view.findViewById(R.id.cdS)
        private val resultLabel: TextView = view.findViewById(R.id.resultLabel)
        private val resultCenterText: TextView = view.findViewById(R.id.resultCenterText)
        private val vsBadge: TextView = view.findViewById(R.id.vsBadge)

        private val scorersRow: LinearLayout = view.findViewById(R.id.scorersRow)
        private val scorersA: LinearLayout = view.findViewById(R.id.scorersA)
        private val scorersB: LinearLayout = view.findViewById(R.id.scorersB)
        private val inningsContainer: LinearLayout = view.findViewById(R.id.inningsContainer)
        private val tossText: LinearLayout = view.findViewById(R.id.tossText)
        private val tossCoin: TextView = view.findViewById(R.id.tossCoin)
        private val tossLabel: TextView = view.findViewById(R.id.tossLabel)
        private val resultText: TextView = view.findViewById(R.id.resultText)
        private val venueRow: LinearLayout = view.findViewById(R.id.venueRow)
        private val venueText: TextView = view.findViewById(R.id.venueText)
        private val dateTimeText: TextView = view.findViewById(R.id.dateTimeText)

        private var match: FeedMatch? = null
        private var badgePulse: ObjectAnimator? = null
        private var tossCoinFlip: ObjectAnimator? = null
        private var tossWasVisible = false

        init {
            view.background = roundedBg(
                COLOR_SURFACE_CONTAINER,
                view.dp(16).toFloat(),
                COLOR_OUTLINE_VARIANT,
                view.dp(1)
            )
            vsBadge.background = ovalBg(COLOR_SURFACE_CONTAINER_HIGH)
            sportPill.background = roundedBg(
                COLOR_SURFACE_CONTAINER_HIGH, 999f, COLOR_OUTLINE_VARIANT, sportPill.dp(1)
            )
            val countdownBoxBg = roundedBg(
                COLOR_SURFACE_CONTAINER_HIGH, cdH.dp(8).toFloat(),
                COLOR_OUTLINE_VARIANT, cdH.dp(1)
            )
            cdH.background = countdownBoxBg
            cdM.background = countdownBoxBg
            cdS.background = countdownBoxBg
            centerScore.typeface = Typeface.MONOSPACE
            centerPill.typeface = Typeface.MONOSPACE
            cdH.typeface = Typeface.MONOSPACE
            cdM.typeface = Typeface.MONOSPACE
            cdS.typeface = Typeface.MONOSPACE
            scoreTextA.typeface = Typeface.MONOSPACE
            scoreTextB.typeface = Typeface.MONOSPACE
            view.setOnClickListener { match?.let { adapter.openMatch(it) } }
        }

        fun bind(m: FeedMatch) {
            match = m
            val ctx = itemView.context
            val primary = ContextCompat.getColor(ctx, R.color.primary)
            val onSurface = ContextCompat.getColor(ctx, R.color.text_primary)

            // Format badge (site colours), TEST + Day N when not
            // upcoming. These sit inline in the sport-pill row, so
            // no extra row is ever added to the card.
            val fmtKey = m.matchFormat.lowercase().replace(' ', '_').replace('-', '_')
            val formatLabel = mapOf(
                "test" to "TEST",
                "odi" to "ODI",
                "t20" to "T20",
                "t10" to "T10",
                "the_hundred" to "THE HUNDRED"
            )[fmtKey]
            val formatColor = mapOf(
                "test" to "#DC2626",
                "odi" to "#2563EB",
                "t20" to "#16A34A",
                "t10" to "#9333EA",
                "the_hundred" to "#EA580C"
            )[fmtKey]
            if (m.isCricket && formatLabel != null && formatColor != null) {
                formatBadge.visibility = View.VISIBLE
                formatBadge.text = formatLabel
                formatBadge.background = roundedBg(Color.parseColor(formatColor), 999f)
                formatBadge.setTextColor(Color.WHITE)
                if (fmtKey == "test" && m.effectiveStatus != "upcoming") {
                    testDayBadge.visibility = View.VISIBLE
                    // Freshest day first: the feed's test_day_effective
                    // (website test_state API day), then the stored
                    // test_day; the 1 default only fires when the feed
                    // carries no day at all, as before.
                    testDayBadge.text = "Day ${m.testDayEffective ?: m.testDay ?: 1}"
                    val gradient = GradientDrawable(
                        GradientDrawable.Orientation.LEFT_RIGHT,
                        intArrayOf(Color.parseColor("#F59E0B"), Color.parseColor("#EA580C"))
                    )
                    gradient.cornerRadius = 999f
                    testDayBadge.background = gradient
                    testDayBadge.setTextColor(Color.WHITE)
                } else {
                    testDayBadge.visibility = View.GONE
                }
            } else {
                formatBadge.visibility = View.GONE
                testDayBadge.visibility = View.GONE
            }

            // Centered tournament name (full name, wraps to 2 lines,
            // never cut) + centered orange season line with side
            // rules. The tournament logo tile overlays the top-right
            // corner; the name column leaves room for it only when
            // the tile is shown, so a logo-less card stays centered.
            val tourn = m.tournament
            tournamentName.text = if (tourn != null && tourn.name.isNotBlank()) {
                tourn.name
            } else {
                m.sportNameResolved
            }
            val logoVisible = tourn != null && !tourn.logoUrl.isNullOrBlank()
            tournLogoWrap.visibility = if (logoVisible) View.VISIBLE else View.GONE
            headerColumn.setPadding(
                0, 0, if (logoVisible) itemView.dp(56) else 0, 0
            )
            if (logoVisible) {
                tournLogoWrap.background = roundedBg(
                    logoTileBg(tourn!!.logoBackgroundColor, Color.parseColor("#1E293B")),
                    tournLogoWrap.dp(12).toFloat(),
                    COLOR_OUTLINE_VARIANT,
                    tournLogoWrap.dp(1)
                )
                ImageLoader.load(tourn.logoUrl, tournLogo, tournInitials, tourn.initials, 128)
            }
            // Season line: season, then the match number when the
            // feed carries one ("2026-27 • Match #12"); hidden when
            // both are absent. No separate row for the number.
            val seasonParts = mutableListOf<String>()
            if (tourn != null && !tourn.season.isNullOrBlank()) seasonParts.add(tourn.season)
            if (m.matchNumberLabel.isNotBlank()) seasonParts.add(m.matchNumberLabel)
            val seasonLine = seasonParts.joinToString(" • ")
            if (seasonLine.isBlank()) {
                seasonRow.visibility = View.GONE
            } else {
                seasonRow.visibility = View.VISIBLE
                seasonText.text = seasonLine
            }
            // Sport pill (top-left): feed sport name, emoji kept.
            sportPillText.text = m.sportNameResolved
            // Match label: small yellow -> orange gradient chip beside
            // the status pill in the centered bottom row.
            if (m.matchLabel.isBlank()) {
                matchLabelBadge.visibility = View.GONE
            } else {
                matchLabelBadge.visibility = View.VISIBLE
                matchLabelBadge.text = m.matchLabel.uppercase(Locale.US)
                val gradient = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(Color.parseColor("#EAB308"), Color.parseColor("#F97316"))
                )
                gradient.cornerRadius = 999f
                matchLabelBadge.background = gradient
                matchLabelBadge.setTextColor(Color.WHITE)
                matchLabelBadge.letterSpacing = 0.05f
            }
            applyStatusBadge(statusBadge, m.effectiveStatus, m.isStumps)

            // Status-badge animation (Sharif): entrance on every bind;
            // LIVE badges keep a gentle continuous pulse afterwards,
            // other states animate in once only. Any previous animation
            // is cancelled first so a recycled holder never carries a
            // stale pulse onto a rebound card.
            stopBadgeAnimation()
            val isLiveBadge = m.effectiveStatus == "live" && !m.isStumps
            statusBadge.alpha = 0f
            statusBadge.scaleX = 0.92f
            statusBadge.scaleY = 0.92f
            statusBadge.animate()
                .alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(250)
                .withEndAction {
                    if (isLiveBadge && match === m) startBadgePulse()
                }
                .start()

            // Lineup / priority badges (inline in the sport row).
            lineupBadge.visibility = if (m.lineupAnnouncedBadge) View.VISIBLE else View.GONE
            priorityStar.visibility = if (m.isPriority) View.VISIBLE else View.GONE

            // Team tiles (pale-bg blend kept) + names (never break
            // mid-word) + under-name scores for cricket/other sports.
            logoWrapA.background = roundedBg(
                teamLogoBg(m.teamA), logoWrapA.dp(8).toFloat(), COLOR_OUTLINE_VARIANT, logoWrapA.dp(1)
            )
            logoWrapB.background = roundedBg(
                teamLogoBg(m.teamB), logoWrapB.dp(8).toFloat(), COLOR_OUTLINE_VARIANT, logoWrapB.dp(1)
            )
            ImageLoader.load(m.teamA.logoUrl, logoA, initialsA, m.teamA.initials)
            ImageLoader.load(m.teamB.logoUrl, logoB, initialsB, m.teamB.initials)
            nameA.text = m.teamA.name
            nameB.text = m.teamB.name
            // Website card rule (render_match_card): Tests never show
            // the big per-team totals under the names — the innings
            // lines below are the score display. Other formats keep
            // the under-name scores exactly as before.
            val showA = m.showScores && m.scoreAParts != null && fmtKey != "test"
            val showB = m.showScores && m.scoreBParts != null && fmtKey != "test"
            scoreTextA.visibility = if (showA) View.VISIBLE else View.GONE
            oversTextA.visibility = if (showA && m.scoreAParts?.oversFormatted != null) View.VISIBLE else View.GONE
            scoreTextB.visibility = if (showB) View.VISIBLE else View.GONE
            oversTextB.visibility = if (showB && m.scoreBParts?.oversFormatted != null) View.VISIBLE else View.GONE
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

            // Centre column: exactly one block visible (recycled
            // holders must hide the rest first).
            centerScore.visibility = View.GONE
            centerPill.visibility = View.GONE
            startsInLabel.visibility = View.GONE
            countdownBoxes.visibility = View.GONE
            resultLabel.visibility = View.GONE
            resultCenterText.visibility = View.GONE
            vsBadge.visibility = View.GONE
            val isFootballScore = m.isFootball &&
                (m.effectiveStatus == "live" || m.effectiveStatus == "completed")
            val resultLine = if (!m.resultText.isNullOrBlank()) {
                if (!m.resultMargin.isNullOrBlank()) {
                    "${m.resultText} by ${m.resultMargin}"
                } else {
                    m.resultText
                }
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
                        // Frozen HT badge: no ticking seconds (site rule).
                        centerPill.text = "HT"
                        centerPill.background = roundedBg(Color.parseColor("#DC2626"), 999f)
                        centerPill.setTextColor(Color.WHITE)
                    } else {
                        centerPill.background = roundedBg(COLOR_SURFACE_CONTAINER_HIGH, 999f)
                        centerPill.setTextColor(primary)
                        // Text (minute + ticking seconds) is set by updateTick.
                    }
                    showResultBelow = m.effectiveStatus == "completed" && resultLine != null
                }
                m.effectiveStatus == "upcoming" -> {
                    // HRS:MIN:SEC boxes (site rule: upcoming + within
                    // 48h); values are set by updateTick every second.
                    val diff = m.startTs?.let { it - System.currentTimeMillis() / 1000 }
                    if (diff != null && diff > 0 && diff <= COUNTDOWN_WINDOW_SECONDS) {
                        startsInLabel.visibility = View.VISIBLE
                        countdownBoxes.visibility = View.VISIBLE
                    } else {
                        vsBadge.visibility = View.VISIBLE
                    }
                }
                m.effectiveStatus == "completed" && m.isCricket && resultLine != null -> {
                    resultLabel.visibility = View.VISIBLE
                    resultCenterText.visibility = View.VISIBLE
                    resultCenterText.text = resultLine
                }
                else -> {
                    vsBadge.visibility = View.VISIBLE
                }
            }

            // Scorers, per team (football live/completed only).
            scorersA.removeAllViews()
            scorersB.removeAllViews()
            if (!isFootballScore || (m.goalsA.isEmpty() && m.goalsB.isEmpty())) {
                scorersRow.visibility = View.GONE
            } else {
                scorersRow.visibility = View.VISIBLE
                val primaryText = onSurface
                for (goal in m.goalsA) {
                    scorersA.addView(goalText(ctx, goal, primaryText, leftAligned = true))
                }
                for (goal in m.goalsB) {
                    scorersB.addView(goalText(ctx, goal, primaryText, leftAligned = false))
                }
                scorersA.visibility = if (m.goalsA.isEmpty()) View.INVISIBLE else View.VISIBLE
                scorersB.visibility = if (m.goalsB.isEmpty()) View.INVISIBLE else View.VISIBLE
            }

            // Cricket innings rows.
            inningsContainer.removeAllViews()
            if (m.isCricket && m.innings.isNotEmpty()) {
                inningsContainer.visibility = View.VISIBLE
                for (inn in m.innings) inningsContainer.addView(inningsRow(ctx, inn, primary))
            } else {
                inningsContainer.visibility = View.GONE
            }

            // Toss line (cricket only, site rule): gold coin carrying
            // the decision symbol on its face + orange label. Symbol
            // follows the DECISION, not the team: bat -> cricket
            // bat-and-ball (U+1F3CF), bowl -> softball (U+1F94E).
            // Only the coin flips, like the website's
            // animate-coin-flip; the text stays still. The flip starts
            // once on the GONE -> VISIBLE transition; rebinds while
            // visible never restart it, and hiding stops it.
            if (m.isCricket && m.tossWinnerName.isNotBlank() && m.tossDecision.isNotBlank()) {
                val isBat = m.tossDecision.equals("bat", ignoreCase = true)
                val decision = if (isBat) "Bat" else "Bowl"
                val icon = if (isBat) "\uD83C\uDFCF" else "\uD83E\uDD4E"
                tossCoin.text = icon
                tossLabel.text = "${m.tossWinnerName} elected to $decision"
                if (!tossWasVisible) {
                    tossText.visibility = View.VISIBLE
                    startTossCoinFlip()
                }
                tossWasVisible = true
            } else {
                stopTossAnimation()
                tossText.visibility = View.GONE
            }

            // Result line below the grid (football completed; cricket
            // completed shows it in the centre column instead).
            if (showResultBelow) {
                resultText.visibility = View.VISIBLE
                resultText.text = resultLine
            } else {
                resultText.visibility = View.GONE
            }

            // Footer: centered venue line (pin icon) + centered date
            // line. The date label ("Today") and the GMT offset are
            // orange; the time itself is muted. No action button:
            // tapping the whole card opens the match, as before.
            if (m.venue.isBlank()) {
                venueRow.visibility = View.GONE
            } else {
                venueRow.visibility = View.VISIBLE
                venueText.text = m.venue
            }
            val timePart = formatClockTime(m.startTs).ifBlank { m.matchTime }
            val dateTime = if (m.dateLabel.isBlank() && timePart.isBlank()) {
                null
            } else {
                val sb = SpannableStringBuilder()
                val muted = ContextCompat.getColor(ctx, R.color.text_secondary)
                if (m.dateLabel.isNotBlank()) {
                    val start = sb.length
                    sb.append(m.dateLabel)
                    sb.setSpan(
                        ForegroundColorSpan(primary), start, sb.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    sb.setSpan(
                        StyleSpan(Typeface.BOLD), start, sb.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                if (timePart.isNotBlank()) {
                    if (sb.isNotEmpty()) {
                        val start = sb.length
                        sb.append(" • ")
                        sb.setSpan(
                            ForegroundColorSpan(muted), start, sb.length,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                    val start = sb.length
                    sb.append(timePart)
                    sb.setSpan(
                        ForegroundColorSpan(muted), start, sb.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    if (m.startTs != null) {
                        val tzStart = sb.length
                        sb.append(" (${tzOffsetLabel(m.startTs)})")
                        sb.setSpan(
                            ForegroundColorSpan(primary), tzStart, sb.length,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                }
                sb
            }
            if (dateTime == null) {
                dateTimeText.visibility = View.GONE
            } else {
                dateTimeText.visibility = View.VISIBLE
                dateTimeText.text = dateTime
            }

            updateTick(System.currentTimeMillis() / 1000, 0)
            // TV Mode: bigger team/tournament tiles, scaled text, and
            // the orange D-pad focus ring on the card.
            TvMode.resizeSquare(logoWrapA, 64)
            TvMode.resizeSquare(logoWrapB, 64)
            TvMode.resizeSquare(tournLogoWrap, 48)
            TvMode.applyTextSizes(itemView, tvMode)
            TvMode.applyFocusRing(itemView, 16)
        }

        private fun teamLogoBg(team: FeedTeam): Int =
            logoTileBg(team.logoBackgroundColor, Color.parseColor("#1E293B"))

        private fun goalText(
            ctx: Context,
            goal: FeedGoal,
            primaryText: Int,
            leftAligned: Boolean
        ): TextView {
            val minute = if (goal.minute.isBlank()) "" else " ${goal.minute}′"
            return TextView(ctx).apply {
                text = if (leftAligned) "⚽ ${goal.player}$minute" else "${goal.player}$minute ⚽"
                textSize = 10f
                setTextColor(primaryText)
                gravity = if (leftAligned) Gravity.START else Gravity.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
        }

        private fun inningsRow(ctx: Context, inn: FeedInnings, primary: Int): View {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(3), 0, dp(3))
            }
            val bat = inn.battingTeam
            val short = bat.shortName.ifBlank { bat.name }
            val ordinal = when (inn.inningsNumber) {
                1 -> "1st"
                2 -> "2nd"
                3 -> "3rd"
                4 -> "4th"
                else -> "${inn.inningsNumber}th"
            }
            val badges = buildString {
                if (inn.isCurrent) append(" BATTING")
                if (inn.declared) append(" DEC")
            }
            val logo = ImageView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
            }
            ImageLoader.load(bat.logoUrl, logo, null, "", 64)
            val left = TextView(ctx).apply {
                text = "$short ($ordinal)$badges"
                textSize = 11f
                setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
                setPadding(dp(6), 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val scoreTxt = "${inn.runs}${if (inn.wickets == 10) "" else "/${inn.wickets}"}${if (inn.declared) "d" else ""}"
            val extrasTxt = if (inn.extras > 0) ", Extras ${inn.extras}" else ""
            val oversTxt = inn.oversFormatted ?: "0.0"
            val right = TextView(ctx).apply {
                text = "$scoreTxt ($oversTxt ov$extrasTxt)"
                textSize = 11f
                setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
            }
            if (inn.isCurrent) left.setTextColor(primary)
            row.addView(logo)
            row.addView(left)
            row.addView(right)
            return row
        }

        /** Cancels the badge pulse and any in-flight entrance, and
         * restores the badge to its resting state. Called at the start
         * of every bind and from onViewRecycled, so a looping pulse can
         * never survive a rebind or leak onto a recycled card. */
        fun stopBadgeAnimation() {
            badgePulse?.cancel()
            badgePulse = null
            statusBadge.animate().cancel()
            statusBadge.alpha = 1f
            statusBadge.scaleX = 1f
            statusBadge.scaleY = 1f
        }

        private fun startBadgePulse() {
            badgePulse?.cancel()
            badgePulse = null
            badgePulse = ObjectAnimator.ofFloat(statusBadge, "alpha", 1f, 0.65f).apply {
                duration = 1200
                repeatMode = ObjectAnimator.REVERSE
                repeatCount = ObjectAnimator.INFINITE
                start()
            }
        }

        /** Starts the gold-coin flip, mirroring the website's
         * `coin-flip` keyframes (2.5s cycle, 3 spins): rotationX
         * 0 -> 1080deg at a constant rate with a small parabolic hop
         * (0, -3, -5, -6, -6, -5, 0dp) that rises, hangs, and lands
         * face-up with a brief rest at the end of each cycle. The hop
         * peaks at -6dp inside the chip's 8dp vertical padding, so
         * the coin never crosses the chip border. The flip repeats
         * while the chip is visible, as on the site; it is started
         * once per appearance only, never restarted by a rebind. A
         * 3D perspective comes from an explicit cameraDistance on
         * the coin. */
        private fun startTossCoinFlip() {
            if (tossCoinFlip?.isRunning == true) return
            tossCoin.cameraDistance = 8000f * tossCoin.resources.displayMetrics.density
            val flip = PropertyValuesHolder.ofKeyframe("rotationX",
                Keyframe.ofFloat(0f, 0f),
                Keyframe.ofFloat(0.15f, 180f),
                Keyframe.ofFloat(0.30f, 360f),
                Keyframe.ofFloat(0.45f, 540f),
                Keyframe.ofFloat(0.60f, 720f),
                Keyframe.ofFloat(0.75f, 900f),
                Keyframe.ofFloat(0.90f, 1080f),
                Keyframe.ofFloat(1f, 1080f))
            val bounce = PropertyValuesHolder.ofKeyframe("translationY",
                Keyframe.ofFloat(0f, 0f),
                Keyframe.ofFloat(0.15f, -tossCoin.dp(3).toFloat()),
                Keyframe.ofFloat(0.30f, -tossCoin.dp(5).toFloat()),
                Keyframe.ofFloat(0.45f, -tossCoin.dp(6).toFloat()),
                Keyframe.ofFloat(0.60f, -tossCoin.dp(6).toFloat()),
                Keyframe.ofFloat(0.75f, -tossCoin.dp(5).toFloat()),
                Keyframe.ofFloat(0.90f, 0f),
                Keyframe.ofFloat(1f, 0f))
            tossCoinFlip = ObjectAnimator.ofPropertyValuesHolder(tossCoin, flip, bounce).apply {
                duration = 2500L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                start()
            }
        }

        /** Cancels the coin flip and restores the coin to its resting
         * state. Called from the toss hide branch and from
         * onViewRecycled, so a flipping coin can never survive a
         * rebind or leak onto a recycled card; resetting
         * tossWasVisible here also guarantees the flip restarts
         * cleanly on the next appearance. */
        fun stopTossAnimation() {
            tossCoinFlip?.cancel()
            tossCoinFlip = null
            tossCoin.rotationX = 0f
            tossCoin.translationY = 0f
            tossWasVisible = false
        }

        fun updateTick(nowSec: Long, secondsCounter: Int) {
            val m = match ?: return
            // Upcoming HRS:MIN:SEC boxes, via the existing 1s tick.
            if (countdownBoxes.visibility == View.VISIBLE && m.startTs != null) {
                val diff = (m.startTs - nowSec).coerceAtLeast(0)
                cdH.text = "%02d".format(Locale.US, diff / 3600)
                cdM.text = "%02d".format(Locale.US, (diff % 3600) / 60)
                cdS.text = "%02d".format(Locale.US, diff % 60)
            }
            // Football live clock: minute + ticking :SS, frozen at HT.
            if (centerPill.visibility == View.VISIBLE &&
                m.isFootball && m.effectiveStatus == "live" &&
                !m.isHalfTime && m.matchMinute != null
            ) {
                centerPill.text = "${m.matchMinute}′:${"%02d".format(Locale.US, secondsCounter)}"
            }
        }
    }

    // ---- section header / previews / empty ----

    internal inner class HeaderViewHolder(
        view: View,
        private val adapter: HomeAdapter
    ) : RecyclerView.ViewHolder(view) {
        private val titleText: TextView = view.findViewById(R.id.sectionTitle)
        private val viewAllText: TextView = view.findViewById(R.id.sectionViewAll)
        private var targetScreen: String = ""

        init {
            viewAllText.setOnClickListener {
                if (targetScreen.isNotBlank()) adapter.onShowList(targetScreen)
            }
        }

        fun bind(item: HomeItem.Header) {
            titleText.text = item.title
            targetScreen = item.targetScreen
            viewAllText.visibility = if (item.showViewAll) View.VISIBLE else View.GONE
            TvMode.applyTextSizes(itemView, tvMode)
            TvMode.makeFocusable(viewAllText, tvMode)
        }
    }

    internal inner class ChannelViewHolder(
        view: View,
        private val adapter: HomeAdapter
    ) : RecyclerView.ViewHolder(view) {
        private val tile: FrameLayout = view.findViewById(R.id.channelTile)
        private val logoImage: ImageView = view.findViewById(R.id.channelLogo)
        private val logoFallback: TextView = view.findViewById(R.id.channelLogoFallback)
        private val nameText: TextView = view.findViewById(R.id.channelName)
        private val subtitleText: TextView = view.findViewById(R.id.channelSubtitle)
        private val watchButton: TextView = view.findViewById(R.id.channelWatch)
        private var pulse: ObjectAnimator? = null
        private var channel: FeedChannel? = null

        init {
            view.background = roundedBg(
                COLOR_SURFACE_CONTAINER,
                view.dp(16).toFloat(),
                COLOR_OUTLINE_VARIANT,
                view.dp(1)
            )
            // The home preview has no description: subtitle + HD chip
            // stay hidden (the feed preview model carries neither).
            subtitleText.visibility = View.GONE
            view.findViewById<TextView>(R.id.channelHdChip).visibility = View.GONE
            watchButton.background = roundedBg(Color.parseColor("#DC2626"), 999f)
            watchButton.setCompoundDrawablesRelativeWithIntrinsicBounds(
                R.drawable.ic_play, 0, 0, 0
            )
            watchButton.compoundDrawableTintList =
                android.content.res.ColorStateList.valueOf(Color.WHITE)
            val play = {
                channel?.let {
                    adapter.onPlay("channel", it.slug?.ifBlank { it.id } ?: it.id, it.name, it.webUrl)
                }
            }
            view.setOnClickListener { play() }
            watchButton.setOnClickListener { play() }
        }

        fun bind(ch: FeedChannel) {
            channel = ch
            tile.background = roundedBg(
                logoTileBg(ch.logoBackgroundColor, Color.parseColor("#1E293B")),
                tile.dp(8).toFloat(),
                COLOR_OUTLINE_VARIANT,
                tile.dp(1)
            )
            ImageLoader.load(ch.logoUrl, logoImage, logoFallback, HomeFeed.initialsOf(ch.name))
            nameText.text = ch.name
            startPulse()
            // TV Mode: bigger tile, scaled text, orange focus ring.
            TvMode.resizeSquare(tile, 56)
            TvMode.applyTextSizes(itemView, tvMode)
            TvMode.applyFocusRing(itemView, 16)
        }

        private fun startPulse() {
            stopPulse()
            pulse = ObjectAnimator.ofFloat(watchButton, "alpha", 1f, 0.35f, 1f).apply {
                duration = 1200
                repeatCount = ObjectAnimator.INFINITE
                start()
            }
        }

        fun stopPulse() {
            pulse?.cancel()
            pulse = null
            watchButton.alpha = 1f
        }
    }

    internal inner class TournamentViewHolder(
        view: View,
        private val adapter: HomeAdapter
    ) : RecyclerView.ViewHolder(view) {
        private val tile: FrameLayout = view.findViewById(R.id.tourneyTile)
        private val logoImage: ImageView = view.findViewById(R.id.tourneyLogo)
        private val iconImage: ImageView = view.findViewById(R.id.tourneyIcon)
        private val nameText: TextView = view.findViewById(R.id.tourneyName)
        private val sportText: TextView = view.findViewById(R.id.tourneySport)
        private val liveBadge: TextView = view.findViewById(R.id.tourneyLiveBadge)
        private var tournament: FeedTournamentPreview? = null

        init {
            view.background = roundedBg(
                COLOR_SURFACE_CONTAINER,
                view.dp(16).toFloat(),
                COLOR_OUTLINE_VARIANT,
                view.dp(1)
            )
            view.setOnClickListener {
                tournament?.let { if (it.webUrl.isNotBlank()) adapter.onOpenUrl(it.webUrl) }
            }
        }

        fun bind(t: FeedTournamentPreview) {
            tournament = t
            tile.background = roundedBg(
                logoTileBg(t.logoBackgroundColor, Color.parseColor("#1E293B")),
                tile.dp(8).toFloat(),
                COLOR_OUTLINE_VARIANT,
                tile.dp(1)
            )
            if (t.logoUrl.isNullOrBlank()) {
                logoImage.visibility = View.GONE
                iconImage.visibility = View.VISIBLE
                iconImage.setImageResource(sportIconRes(t.sport))
                iconImage.imageTintList = android.content.res.ColorStateList.valueOf(
                    ContextCompat.getColor(iconImage.context, sportIconTintRes(t.sport))
                )
            } else {
                iconImage.visibility = View.GONE
                logoImage.visibility = View.VISIBLE
                ImageLoader.load(t.logoUrl, logoImage, null, "", 128)
            }
            nameText.text = t.name
            val sportLabel = buildString {
                append(t.sport)
                if (!t.season.isNullOrBlank()) append(" • ${t.season}")
            }
            sportText.text = sportLabel
            sportText.visibility = if (sportLabel.isBlank()) View.GONE else View.VISIBLE
            liveBadge.visibility = if (t.hasLive) View.VISIBLE else View.GONE
            // TV Mode: bigger tile, scaled text, orange focus ring.
            TvMode.resizeSquare(tile, 48)
            TvMode.applyTextSizes(itemView, tvMode)
            TvMode.applyFocusRing(itemView, 16)
        }
    }

    internal class EmptyViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val text: TextView = view.findViewById(R.id.emptyText)
        fun bind(message: String) {
            text.text = message
            TvMode.scaleTextSizes(itemView)
        }
    }
}
