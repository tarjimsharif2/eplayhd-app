package net.eplayhd.app

import android.animation.ObjectAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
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
 * Native home list (Phase 1). Sections in site order:
 * banner carousel, sport chips + status pills, the match/event list
 * (ALL event cards first, then ALL match cards, as on the site),
 * Sports Channels preview, Live Tournaments preview.
 *
 * Filters mirror the site's JS (assets/js/app.js applyMatchFilters):
 * they hide match cards only — event cards stay visible — status
 * "upcoming" also matches postponed, "completed" also matches
 * abandoned. Counts on the pills are the feed totals, as on the site.
 *
 * No new drawable resources: card/chip backgrounds are GradientDrawables
 * built in code from the existing palette in colors.xml plus the
 * site's own format/badge colours (the same hex values index.php uses).
 */

// ---- shared drawing helpers (code-built drawables, no new resources) ----

internal fun roundedBg(color: Int, radiusPx: Float, strokeColor: Int? = null): GradientDrawable {
    return GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx
        setColor(color)
        if (strokeColor != null) setStroke(2, strokeColor)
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

internal fun tzAbbr(): String {
    return try {
        TimeZone.getDefault().getDisplayName(false, TimeZone.SHORT, Locale.US)
    } catch (_: Exception) {
        ""
    }
}

internal fun formatEventDate(startTs: Long?): String {
    if (startTs == null) return ""
    val fmt = SimpleDateFormat("d MMM yyyy, h:mm a", Locale.US)
    fmt.timeZone = TimeZone.getDefault()
    return fmt.format(Date(startTs * 1000))
}

internal fun statusBadgeColors(status: String, isStumps: Boolean): Pair<Int, String> {
    if (isStumps) return Pair(Color.parseColor("#92400E"), "STUMPS")
    return when (status) {
        "live" -> Pair(Color.parseColor("#DC2626"), "LIVE")
        "completed" -> Pair(Color.parseColor("#4B5563"), "COMPLETED")
        "abandoned" -> Pair(Color.parseColor("#6B7280"), "ABANDONED")
        "postponed" -> Pair(Color.parseColor("#92400E"), "POSTPONED")
        else -> Pair(Color.parseColor("#2563EB"), "UPCOMING")
    }
}

internal fun applyStatusBadge(view: TextView, status: String, isStumps: Boolean) {
    val (bg, label) = statusBadgeColors(status, isStumps)
    view.text = if (status == "live" && !isStumps) "● $label" else label
    view.background = roundedBg(bg, 999f)
    view.setTextColor(Color.WHITE)
}

// internal (not private): the internal ViewHolders' bind() functions take
// HomeItem subtypes, and a private-in-file type must not leak through
// an internal function — kotlinc rejects it (this broke the v1.0.5 build).
internal sealed interface HomeItem {
    data class Banner(val banners: List<FeedBanner>, val durationSeconds: Int) : HomeItem
    data class Filters(val sports: List<String>, val counts: FeedCounts) : HomeItem
    data class EventItem(val event: FeedEvent) : HomeItem
    data class MatchItem(val match: FeedMatch) : HomeItem
    data class Header(val title: String, val showViewAll: Boolean, val targetUrl: String) : HomeItem
    data class ChannelItem(val channel: FeedChannel) : HomeItem
    data class TournamentItem(val tournament: FeedTournamentPreview) : HomeItem
    data class Empty(val text: String) : HomeItem
}

class HomeAdapter(
    private val onOpenUrl: (String) -> Unit,
    private val onOpenExternal: (String) -> Unit,
    private val onPlay: (kind: String, slug: String, title: String, webUrl: String) -> Unit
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
                    MainActivity.CHANNELS_URL
                )
            )
            for (channel in d.channels) list.add(HomeItem.ChannelItem(channel))
        }
        if (d.tournaments.isNotEmpty()) {
            list.add(
                HomeItem.Header(
                    "Live Tournaments",
                    d.tournamentsTotal > d.tournamentsLimit,
                    MainActivity.TOURNAMENTS_URL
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

    // Phase 1.1: single-column list, exactly like the site's mobile
    // home — one match/event/channel/tournament card per row. The
    // old half/third-width spans squeezed team names until words
    // broke mid-word ("Totte/nham"). Every item takes the full span.
    fun spanSize(position: Int): Int = SPAN_COUNT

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
                inflater.inflate(R.layout.item_preview_channel, parent, false), this
            )
            TYPE_TOURNAMENT -> TournamentViewHolder(
                inflater.inflate(R.layout.item_preview_tournament, parent, false), this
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
        // Native player (v1.0.7): playable matches open in
        // StreamPlayerActivity; it falls back to the WebView itself
        // when no server can play natively.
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
        private val pager: RecyclerView = view.findViewById(R.id.bannerPager)
        private val scrim: View = view.findViewById(R.id.bannerScrim)
        private val liveBadge: TextView = view.findViewById(R.id.bannerLiveBadge)
        private val teamLogosRow: LinearLayout = view.findViewById(R.id.bannerTeamLogos)
        private val teamLogoA: ImageView = view.findViewById(R.id.bannerTeamLogoA)
        private val teamLogoB: ImageView = view.findViewById(R.id.bannerTeamLogoB)
        private val badgeText: TextView = view.findViewById(R.id.bannerBadge)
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

        init {
            pager.layoutManager = layoutManager
            PagerSnapHelper().attachToRecyclerView(pager)
            val gradient = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.TRANSPARENT, Color.parseColor("#CC000000"))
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
        }

        private fun buildDots() {
            dotsRow.removeAllViews()
            val ctx = dotsRow.context
            for (i in banners.indices) {
                val dot = View(ctx)
                val size = dot.dp(8)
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
                    Color.parseColor("#475569")
                }
                val width = if (active) dot.dp(24) else dot.dp(8)
                dot.layoutParams = LinearLayout.LayoutParams(width, dot.dp(8)).apply {
                    marginStart = dot.dp(3)
                    marginEnd = dot.dp(3)
                }
                dot.background = roundedBg(color, 999f)
            }
        }

        private fun showOverlay() {
            val banner = banners.getOrNull(currentIndex) ?: return
            liveBadge.visibility = if (banner.isLive) View.VISIBLE else View.GONE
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
            val label = banner.badgeLabel.orEmpty()
            if (label.isBlank()) {
                badgeText.visibility = View.GONE
            } else {
                badgeText.visibility = View.VISIBLE
                badgeText.text = label
                val bg = when (banner.badgeType) {
                    "live" -> Color.parseColor("#DC2626")
                    "watch_now" -> ContextCompat.getColor(badgeText.context, R.color.primary)
                    else -> Color.parseColor("#1C2530")
                }
                badgeText.background = roundedBg(bg, badgeText.dp(6).toFloat())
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
            val darkBg = Color.parseColor("#1C2530")
            val primary = ContextCompat.getColor(ctx, R.color.primary)
            val primaryText = ContextCompat.getColor(ctx, R.color.text_primary)
            val secondaryText = ContextCompat.getColor(ctx, R.color.text_secondary)

            sportRow.visibility = if (item.sports.size > 1) View.VISIBLE else View.GONE
            sportChips.removeAllViews()
            if (item.sports.size > 1) {
                val names = listOf("All Sports") + item.sports
                for (name in names) {
                    val key = if (name == "All Sports") "all" else name
                    val active = adapter.selectedSport() == key
                    val chip = TextView(ctx).apply {
                        text = name
                        textSize = 13f
                        setPadding(dp(14), dp(7), dp(14), dp(7))
                        background = roundedBg(if (active) primary else darkBg, 999f)
                        setTextColor(if (active) Color.WHITE else secondaryText)
                    }
                    chip.layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = chip.dp(8) }
                    chip.setOnClickListener { adapter.selectSport(key) }
                    sportChips.addView(chip)
                }
            }

            statusPills.removeAllViews()
            val pills = listOf(
                "all" to "All ${item.counts.all}",
                "live" to "Live ${item.counts.live}",
                "upcoming" to "Upcoming ${item.counts.upcoming}",
                "completed" to "Completed ${item.counts.completed}"
            )
            for ((key, label) in pills) {
                val active = adapter.selectedStatus() == key
                val pill = TextView(ctx).apply {
                    text = label
                    textSize = 13f
                    setPadding(dp(14), dp(7), dp(14), dp(7))
                    background = roundedBg(if (active) primary else darkBg, 999f)
                    setTextColor(if (active) Color.WHITE else primaryText)
                }
                pill.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = pill.dp(8) }
                pill.setOnClickListener { adapter.selectStatus(key) }
                statusPills.addView(pill)
            }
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
                Color.parseColor("#141A22"),
                view.dp(16).toFloat(),
                Color.parseColor("#26303D")
            )
            logoWrap.background = ovalBg(Color.parseColor("#1C2530"))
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

    // ---- match card ----

    internal inner class MatchViewHolder(
        view: View,
        private val adapter: HomeAdapter
    ) : RecyclerView.ViewHolder(view) {
        private val priorityStrip: View = view.findViewById(R.id.priorityStrip)
        private val tournamentLogoWrap: FrameLayout = view.findViewById(R.id.tournamentLogoWrap)
        private val tournamentLogo: ImageView = view.findViewById(R.id.tournamentLogo)
        private val tournamentLogoInitials: TextView = view.findViewById(R.id.tournamentLogoInitials)
        private val formatRow: LinearLayout = view.findViewById(R.id.formatRow)
        private val formatBadge: TextView = view.findViewById(R.id.formatBadge)
        private val testDayBadge: TextView = view.findViewById(R.id.testDayBadge)
        private val matchLabelBadge: TextView = view.findViewById(R.id.matchLabelBadge)
        private val tournamentName: TextView = view.findViewById(R.id.tournamentName)
        private val tournamentSeason: TextView = view.findViewById(R.id.tournamentSeason)
        private val tournamentHeader: View = view.findViewById(R.id.tournamentHeader)
        private val sportIcon: ImageView = view.findViewById(R.id.sportIcon)
        private val sportNameText: TextView = view.findViewById(R.id.sportNameText)
        private val lineupBadge: TextView = view.findViewById(R.id.lineupBadge)
        private val priorityStar: TextView = view.findViewById(R.id.priorityStar)
        private val matchNumberText: TextView = view.findViewById(R.id.matchNumberText)

        private val footballLayout: LinearLayout = view.findViewById(R.id.footballLayout)
        private val fbLogoWrapA: FrameLayout = view.findViewById(R.id.fbLogoWrapA)
        private val fbLogoA: ImageView = view.findViewById(R.id.fbLogoA)
        private val fbInitialsA: TextView = view.findViewById(R.id.fbInitialsA)
        private val fbNameA: TextView = view.findViewById(R.id.fbNameA)
        private val fbScoreA: TextView = view.findViewById(R.id.fbScoreA)
        private val fbLogoWrapB: FrameLayout = view.findViewById(R.id.fbLogoWrapB)
        private val fbLogoB: ImageView = view.findViewById(R.id.fbLogoB)
        private val fbInitialsB: TextView = view.findViewById(R.id.fbInitialsB)
        private val fbNameB: TextView = view.findViewById(R.id.fbNameB)
        private val fbScoreB: TextView = view.findViewById(R.id.fbScoreB)
        private val fbClock: TextView = view.findViewById(R.id.fbClock)
        private val fbBadge: TextView = view.findViewById(R.id.fbBadge)
        private val scorersRow: LinearLayout = view.findViewById(R.id.scorersRow)
        private val scorersA: LinearLayout = view.findViewById(R.id.scorersA)
        private val scorersB: LinearLayout = view.findViewById(R.id.scorersB)

        private val normalLayout: LinearLayout = view.findViewById(R.id.normalLayout)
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
        private val startsInLabel: TextView = view.findViewById(R.id.startsInLabel)
        private val countdownRow: LinearLayout = view.findViewById(R.id.countdownRow)
        private val countdownH: TextView = view.findViewById(R.id.countdownH)
        private val countdownM: TextView = view.findViewById(R.id.countdownM)
        private val countdownS: TextView = view.findViewById(R.id.countdownS)
        private val vsBadge: TextView = view.findViewById(R.id.vsBadge)

        private val inningsContainer: LinearLayout = view.findViewById(R.id.inningsContainer)
        private val tossText: TextView = view.findViewById(R.id.tossText)
        private val resultText: TextView = view.findViewById(R.id.resultText)
        private val venueText: TextView = view.findViewById(R.id.venueText)
        private val dateTimeText: TextView = view.findViewById(R.id.dateTimeText)
        private val statusBadge: TextView = view.findViewById(R.id.statusBadge)

        private var match: FeedMatch? = null

        init {
            view.background = roundedBg(
                Color.parseColor("#141A22"),
                view.dp(16).toFloat(),
                Color.parseColor("#26303D")
            )
            view.setOnClickListener { match?.let { adapter.openMatch(it) } }
        }

        fun bind(m: FeedMatch) {
            match = m
            val ctx = itemView.context
            val primary = ContextCompat.getColor(ctx, R.color.primary)

            priorityStrip.visibility = if (m.isPriority) View.VISIBLE else View.GONE

            // Format badge (site colours), TEST + Day N when not upcoming.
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
                formatRow.visibility = View.VISIBLE
                formatBadge.visibility = View.VISIBLE
                formatBadge.text = formatLabel
                formatBadge.background = roundedBg(Color.parseColor(formatColor), formatBadge.dp(6).toFloat())
                formatBadge.setTextColor(Color.WHITE)
                if (fmtKey == "test" && m.effectiveStatus != "upcoming") {
                    testDayBadge.visibility = View.VISIBLE
                    testDayBadge.text = "Day ${m.testDay ?: 1}"
                    val gradient = GradientDrawable(
                        GradientDrawable.Orientation.LEFT_RIGHT,
                        intArrayOf(Color.parseColor("#F59E0B"), Color.parseColor("#EA580C"))
                    )
                    gradient.cornerRadius = testDayBadge.dp(6).toFloat()
                    testDayBadge.background = gradient
                    testDayBadge.setTextColor(Color.WHITE)
                } else {
                    testDayBadge.visibility = View.GONE
                }
            } else {
                formatRow.visibility = View.GONE
            }

            // Match label: yellow -> orange gradient badge (site).
            if (m.matchLabel.isBlank()) {
                matchLabelBadge.visibility = View.GONE
            } else {
                matchLabelBadge.visibility = View.VISIBLE
                matchLabelBadge.text = m.matchLabel.uppercase(Locale.US)
                val gradient = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(Color.parseColor("#EAB308"), Color.parseColor("#F97316"))
                )
                gradient.cornerRadius = matchLabelBadge.dp(6).toFloat()
                matchLabelBadge.background = gradient
                matchLabelBadge.setTextColor(Color.WHITE)
            }

            // Tournament header + logo (top-right, as on the site).
            val tourn = m.tournament
            if (tourn == null || tourn.name.isBlank()) {
                tournamentHeader.visibility = View.GONE
                tournamentLogoWrap.visibility = View.GONE
            } else {
                tournamentHeader.visibility = View.VISIBLE
                tournamentName.text = tourn.name
                if (tourn.season.isNullOrBlank()) {
                    tournamentSeason.visibility = View.GONE
                } else {
                    tournamentSeason.visibility = View.VISIBLE
                    tournamentSeason.text = tourn.season
                }
                if (tourn.logoUrl.isNullOrBlank()) {
                    tournamentLogoWrap.visibility = View.GONE
                } else {
                    tournamentLogoWrap.visibility = View.VISIBLE
                    tournamentLogoWrap.background = roundedBg(
                        parseColorSafe(tourn.logoBackgroundColor, Color.parseColor("#0B0F14")),
                        tournamentLogoWrap.dp(12).toFloat(),
                        Color.parseColor("#26303D")
                    )
                    ImageLoader.load(tourn.logoUrl, tournamentLogo, tournamentLogoInitials, tourn.initials)
                }
            }

            // Sport pill + badges row.
            sportNameText.text = m.sportNameResolved
            if (m.sportIconUrl.isNullOrBlank()) {
                sportIcon.visibility = View.GONE
            } else {
                sportIcon.visibility = View.VISIBLE
                ImageLoader.load(m.sportIconUrl, sportIcon, null, "", 64)
            }
            lineupBadge.visibility = if (m.lineupAnnouncedBadge) View.VISIBLE else View.GONE
            priorityStar.visibility = if (m.isPriority) View.VISIBLE else View.GONE
            if (m.matchNumberLabel.isBlank()) {
                matchNumberText.visibility = View.GONE
            } else {
                matchNumberText.visibility = View.VISIBLE
                matchNumberText.text = m.matchNumberLabel
            }

            val isFootballLive = m.isFootball &&
                (m.effectiveStatus == "live" || m.effectiveStatus == "completed")
            if (isFootballLive) {
                footballLayout.visibility = View.VISIBLE
                normalLayout.visibility = View.GONE
                bindFootball(m)
            } else {
                footballLayout.visibility = View.GONE
                normalLayout.visibility = View.VISIBLE
                scorersRow.visibility = View.GONE
                bindNormal(m, primary)
            }

            // Cricket innings rows.
            inningsContainer.removeAllViews()
            if (m.isCricket && m.innings.isNotEmpty()) {
                inningsContainer.visibility = View.VISIBLE
                for (inn in m.innings) inningsContainer.addView(inningsRow(ctx, inn, primary))
            } else {
                inningsContainer.visibility = View.GONE
            }

            // Toss line (cricket only, site rule).
            if (m.isCricket && m.tossWinnerName.isNotBlank() && m.tossDecision.isNotBlank()) {
                tossText.visibility = View.VISIBLE
                val decision = if (m.tossDecision.equals("bat", ignoreCase = true)) "Bat" else "Bowl"
                tossText.text = "${m.tossWinnerName} elected to $decision"
            } else {
                tossText.visibility = View.GONE
            }

            // Result line (completed only; feed result_text is pre-computed).
            if (m.effectiveStatus == "completed" && !m.resultText.isNullOrBlank()) {
                resultText.visibility = View.VISIBLE
                resultText.text = if (!m.resultMargin.isNullOrBlank()) {
                    "${m.resultText} by ${m.resultMargin}"
                } else {
                    m.resultText
                }
            } else {
                resultText.visibility = View.GONE
            }

            // Footer: venue, date + time, status badge.
            venueText.visibility = if (m.venue.isBlank()) View.GONE else View.VISIBLE
            venueText.text = m.venue
            val timePart = formatClockTime(m.startTs).ifBlank { m.matchTime }
            val abbr = tzAbbr()
            val dateTime = buildString {
                if (m.dateLabel.isNotBlank()) append(m.dateLabel)
                if (timePart.isNotBlank()) {
                    if (isNotEmpty()) append(" • ")
                    append(timePart)
                    if (abbr.isNotBlank() && m.startTs != null) append(" ($abbr)")
                }
            }
            dateTimeText.text = dateTime
            dateTimeText.visibility = if (dateTime.isBlank()) View.GONE else View.VISIBLE
            applyStatusBadge(statusBadge, m.effectiveStatus, m.isStumps)

            updateTick(System.currentTimeMillis() / 1000, 0)
        }

        private fun teamLogoBg(team: FeedTeam): Int =
            parseColorSafe(team.logoBackgroundColor, Color.parseColor("#1C2530"))

        private fun bindFootball(m: FeedMatch) {
            fbLogoWrapA.background = roundedBg(teamLogoBg(m.teamA), fbLogoWrapA.dp(12).toFloat())
            fbLogoWrapB.background = roundedBg(teamLogoBg(m.teamB), fbLogoWrapB.dp(12).toFloat())
            ImageLoader.load(m.teamA.logoUrl, fbLogoA, fbInitialsA, m.teamA.initials)
            ImageLoader.load(m.teamB.logoUrl, fbLogoB, fbInitialsB, m.teamB.initials)
            fbNameA.text = m.teamA.name
            fbNameB.text = m.teamB.name
            fbScoreA.text = m.scoreA ?: "0"
            fbScoreB.text = m.scoreB ?: "0"
            if (m.effectiveStatus == "completed") {
                fbClock.visibility = View.GONE
                fbBadge.visibility = View.VISIBLE
                fbBadge.text = "FT"
                fbBadge.background = roundedBg(Color.parseColor("#4B5563"), fbBadge.dp(4).toFloat())
                fbBadge.setTextColor(Color.WHITE)
            } else if (m.isHalfTime) {
                // Frozen HT badge: no ticking seconds (site rule).
                fbClock.visibility = View.GONE
                fbBadge.visibility = View.VISIBLE
                fbBadge.text = "HT"
                fbBadge.background = roundedBg(Color.parseColor("#DC2626"), fbBadge.dp(4).toFloat())
                fbBadge.setTextColor(Color.WHITE)
            } else {
                fbClock.visibility = if (m.matchMinute != null) View.VISIBLE else View.GONE
                fbBadge.visibility = View.GONE
            }
            scorersA.removeAllViews()
            scorersB.removeAllViews()
            if (m.goalsA.isEmpty() && m.goalsB.isEmpty()) {
                scorersRow.visibility = View.GONE
            } else {
                scorersRow.visibility = View.VISIBLE
                val ctx = itemView.context
                val primaryText = ContextCompat.getColor(ctx, R.color.text_primary)
                for (goal in m.goalsA) {
                    scorersA.addView(goalText(ctx, goal, primaryText, leftAligned = true))
                }
                for (goal in m.goalsB) {
                    scorersB.addView(goalText(ctx, goal, primaryText, leftAligned = false))
                }
                scorersA.visibility = if (m.goalsA.isEmpty()) View.INVISIBLE else View.VISIBLE
                scorersB.visibility = if (m.goalsB.isEmpty()) View.INVISIBLE else View.VISIBLE
            }
        }

        private fun goalText(
            ctx: Context,
            goal: FeedGoal,
            primaryText: Int,
            leftAligned: Boolean
        ): TextView {
            val minute = if (goal.minute.isBlank()) "" else " ${goal.minute}′"
            return TextView(ctx).apply {
                text = if (leftAligned) "⚽ ${goal.player}$minute" else "${goal.player}$minute ⚽"
                textSize = 12f
                setTextColor(primaryText)
                gravity = if (leftAligned) Gravity.START else Gravity.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
        }

        private fun bindNormal(m: FeedMatch, primary: Int) {
            logoWrapA.background = roundedBg(teamLogoBg(m.teamA), logoWrapA.dp(12).toFloat())
            logoWrapB.background = roundedBg(teamLogoBg(m.teamB), logoWrapB.dp(12).toFloat())
            ImageLoader.load(m.teamA.logoUrl, logoA, initialsA, m.teamA.initials)
            ImageLoader.load(m.teamB.logoUrl, logoB, initialsB, m.teamB.initials)
            nameA.text = m.teamA.name
            nameB.text = m.teamB.name
            val showA = m.showScores && m.scoreAParts != null
            val showB = m.showScores && m.scoreBParts != null
            scoreTextA.visibility = if (showA) View.VISIBLE else View.GONE
            oversTextA.visibility = if (showA && m.scoreAParts?.oversFormatted != null) View.VISIBLE else View.GONE
            scoreTextB.visibility = if (showB) View.VISIBLE else View.GONE
            oversTextB.visibility = if (showB && m.scoreBParts?.oversFormatted != null) View.VISIBLE else View.GONE
            if (showA) {
                scoreTextA.text = m.scoreAParts!!.score
                scoreTextA.setTextColor(primary)
                oversTextA.text = "(${m.scoreAParts.oversFormatted} ov)"
            }
            if (showB) {
                scoreTextB.text = m.scoreBParts!!.score
                scoreTextB.setTextColor(primary)
                oversTextB.text = "(${m.scoreBParts.oversFormatted} ov)"
            }
            // Countdown vs VS badge (site rule: upcoming + within 48h).
            val diff = m.startTs?.let { it - System.currentTimeMillis() / 1000 }
            val showCountdown = m.effectiveStatus == "upcoming" && diff != null &&
                diff > 0 && diff <= COUNTDOWN_WINDOW_SECONDS
            startsInLabel.visibility = if (showCountdown) View.VISIBLE else View.GONE
            countdownRow.visibility = if (showCountdown) View.VISIBLE else View.GONE
            vsBadge.visibility = if (showCountdown) View.GONE else View.VISIBLE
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
                textSize = 13f
                setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
                setPadding(dp(6), 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val scoreTxt = "${inn.runs}${if (inn.wickets == 10) "" else "/${inn.wickets}"}${if (inn.declared) "d" else ""}"
            val extrasTxt = if (inn.extras > 0) ", Extras ${inn.extras}" else ""
            val oversTxt = inn.oversFormatted ?: "0.0"
            val right = TextView(ctx).apply {
                text = "$scoreTxt ($oversTxt ov$extrasTxt)"
                textSize = 13f
                setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
            }
            if (inn.isCurrent) left.setTextColor(primary)
            row.addView(logo)
            row.addView(left)
            row.addView(right)
            return row
        }

        fun updateTick(nowSec: Long, secondsCounter: Int) {
            val m = match ?: return
            // Normal-layout countdown.
            if (normalLayout.visibility == View.VISIBLE &&
                countdownRow.visibility == View.VISIBLE && m.startTs != null
            ) {
                val diff = (m.startTs - nowSec).coerceAtLeast(0)
                countdownH.text = "%02d".format(Locale.US, diff / 3600)
                countdownM.text = "%02d".format(Locale.US, (diff % 3600) / 60)
                countdownS.text = "%02d".format(Locale.US, diff % 60)
            }
            // Football live clock: minute + ticking :SS, frozen at HT.
            if (footballLayout.visibility == View.VISIBLE &&
                m.effectiveStatus == "live" && !m.isHalfTime && m.matchMinute != null
            ) {
                fbClock.visibility = View.VISIBLE
                fbClock.text = "${m.matchMinute}′:${"%02d".format(Locale.US, secondsCounter)}"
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
        private var targetUrl: String = ""

        init {
            viewAllText.setOnClickListener {
                if (targetUrl.isNotBlank()) adapter.onOpenUrl(targetUrl)
            }
        }

        fun bind(item: HomeItem.Header) {
            titleText.text = item.title
            targetUrl = item.targetUrl
            viewAllText.visibility = if (item.showViewAll) View.VISIBLE else View.GONE
        }
    }

    internal inner class ChannelViewHolder(
        view: View,
        private val adapter: HomeAdapter
    ) : RecyclerView.ViewHolder(view) {
        private val logoWrap: FrameLayout = view.findViewById(R.id.channelLogoWrap)
        private val logoImage: ImageView = view.findViewById(R.id.channelLogo)
        private val logoFallback: TextView = view.findViewById(R.id.channelLogoFallback)
        private val nameText: TextView = view.findViewById(R.id.channelName)
        private val watchText: TextView = view.findViewById(R.id.channelWatch)
        private var pulse: ObjectAnimator? = null
        private var channel: FeedChannel? = null

        init {
            view.background = roundedBg(
                Color.parseColor("#141A22"),
                view.dp(12).toFloat(),
                Color.parseColor("#26303D")
            )
            view.setOnClickListener {
                channel?.let { adapter.onPlay("channel", it.slug?.ifBlank { it.id } ?: it.id, it.name, it.webUrl) }
            }
        }

        fun bind(ch: FeedChannel) {
            channel = ch
            logoWrap.background = ovalBg(
                parseColorSafe(ch.logoBackgroundColor, Color.parseColor("#1A1A2E"))
            )
            ImageLoader.load(ch.logoUrl, logoImage, logoFallback, "TV")
            nameText.text = ch.name
            startPulse()
        }

        private fun startPulse() {
            stopPulse()
            pulse = ObjectAnimator.ofFloat(watchText, "alpha", 1f, 0.35f, 1f).apply {
                duration = 1200
                repeatCount = ObjectAnimator.INFINITE
                start()
            }
        }

        fun stopPulse() {
            pulse?.cancel()
            pulse = null
            watchText.alpha = 1f
        }
    }

    internal inner class TournamentViewHolder(
        view: View,
        private val adapter: HomeAdapter
    ) : RecyclerView.ViewHolder(view) {
        private val logoWrap: FrameLayout = view.findViewById(R.id.tourneyLogoWrap)
        private val logoImage: ImageView = view.findViewById(R.id.tourneyLogo)
        private val logoFallback: TextView = view.findViewById(R.id.tourneyLogoFallback)
        private val nameText: TextView = view.findViewById(R.id.tourneyName)
        private val sportText: TextView = view.findViewById(R.id.tourneySport)
        private val liveBadge: TextView = view.findViewById(R.id.tourneyLiveBadge)
        private var tournament: FeedTournamentPreview? = null

        init {
            view.background = roundedBg(
                Color.parseColor("#141A22"),
                view.dp(16).toFloat(),
                Color.parseColor("#26303D")
            )
            view.setOnClickListener {
                tournament?.let { if (it.webUrl.isNotBlank()) adapter.onOpenUrl(it.webUrl) }
            }
        }

        fun bind(t: FeedTournamentPreview) {
            tournament = t
            logoWrap.background = roundedBg(
                parseColorSafe(t.logoBackgroundColor, Color.parseColor("#1C2530")),
                logoWrap.dp(12).toFloat(),
                Color.parseColor("#26303D")
            )
            if (t.logoUrl.isNullOrBlank()) {
                logoImage.visibility = View.GONE
                logoFallback.visibility = View.VISIBLE
            } else {
                ImageLoader.load(t.logoUrl, logoImage, logoFallback, "🏆")
            }
            nameText.text = t.name
            val sportLabel = buildString {
                append(t.sport)
                if (!t.season.isNullOrBlank()) append(" • ${t.season}")
            }
            sportText.text = sportLabel
            sportText.visibility = if (sportLabel.isBlank()) View.GONE else View.VISIBLE
            liveBadge.visibility = if (t.hasLive) View.VISIBLE else View.GONE
        }
    }

    internal class EmptyViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val text: TextView = view.findViewById(R.id.emptyText)
        fun bind(message: String) {
            text.text = message
        }
    }
}
