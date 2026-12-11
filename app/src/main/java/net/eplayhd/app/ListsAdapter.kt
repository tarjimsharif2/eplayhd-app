package net.eplayhd.app

import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView

/**
 * Native Channels / Tournaments lists + TV Mode grid (Stitch
 * rebuild). One adapter, three presentations over the same feed
 * models from ListFeed:
 * - kind "channels": Stitch channel rows (56dp tile, name, subtitle,
 *   red Watch pill). Tap = the Channels-list playback path.
 * - kind "tournaments": Stitch tournament rows (48dp icon tile,
 *   name, "Sport • Season", chevron). Tap = open the tournament
 *   page in the WebView, exactly as before.
 * - TV Mode: the same channels as large grid tiles (logo/initials
 *   + name + LIVE marker), 2 columns portrait / 4 landscape, tap
 *   behavior identical to the channel rows.
 *
 * [setQuery] filters the already-loaded list locally — no refetch.
 * No new endpoint, no new data: the channels endpoint exposes no
 * per-channel live/HD state, so rows carry no HD chip and no live
 * pill; the TV tile's LIVE marker is a static label (see the layout
 * note), not live data.
 */
class ListsAdapter(
    private val onPlayChannel: (ListChannel) -> Unit,
    private val onOpenTournament: (String) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        const val KIND_CHANNELS = "channels"
        const val KIND_TOURNAMENTS = "tournaments"
        const val KIND_TV = "tv"

        private const val TYPE_CHANNEL_ROW = 0
        private const val TYPE_TOURNAMENT_ROW = 1
        private const val TYPE_TV_TILE = 2
        private const val TYPE_EMPTY = 3
    }

    private var kind: String = KIND_CHANNELS
    private var gridMode: Boolean = false
    private var query: String = ""
    private var allChannels: List<ListChannel> = emptyList()
    private var allTournaments: List<ListTournament> = emptyList()
    private var visibleChannels: List<ListChannel> = emptyList()
    private var visibleTournaments: List<ListTournament> = emptyList()

    // Whole-app TV Mode: scaled text/tiles + focus rings. Set by
    // MainActivity before the adapter is attached.
    private var tvMode: Boolean = false

    fun setTvMode(enabled: Boolean) {
        if (tvMode == enabled) return
        tvMode = enabled
        notifyDataSetChanged()
    }

    fun setKind(newKind: String, grid: Boolean) {
        kind = newKind
        gridMode = grid
        applyFilter()
    }

    fun setChannels(channels: List<ListChannel>) {
        allChannels = channels
        applyFilter()
    }

    fun setTournaments(tournaments: List<ListTournament>) {
        allTournaments = tournaments
        applyFilter()
    }

    fun setQuery(q: String) {
        val trimmed = q.trim()
        if (trimmed == query) return
        query = trimmed
        applyFilter()
    }

    fun currentQuery(): String = query

    private fun applyFilter() {
        val q = query.lowercase()
        visibleChannels = if (q.isBlank()) {
            allChannels
        } else {
            allChannels.filter {
                it.name.lowercase().contains(q) || it.description.lowercase().contains(q)
            }
        }
        visibleTournaments = if (q.isBlank()) {
            allTournaments
        } else {
            allTournaments.filter {
                it.name.lowercase().contains(q) ||
                    it.sport.lowercase().contains(q) ||
                    (it.season ?: "").lowercase().contains(q)
            }
        }
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int {
        val count = if (kind == KIND_TOURNAMENTS) visibleTournaments.size else visibleChannels.size
        return if (count == 0) 1 else count
    }

    override fun getItemViewType(position: Int): Int {
        val count = if (kind == KIND_TOURNAMENTS) visibleTournaments.size else visibleChannels.size
        if (count == 0) return TYPE_EMPTY
        return when (kind) {
            KIND_TV -> TYPE_TV_TILE
            KIND_TOURNAMENTS -> TYPE_TOURNAMENT_ROW
            else -> TYPE_CHANNEL_ROW
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_CHANNEL_ROW -> ChannelRowHolder(
                inflater.inflate(R.layout.item_list_channel, parent, false)
            )
            TYPE_TOURNAMENT_ROW -> TournamentRowHolder(
                inflater.inflate(R.layout.item_list_tournament, parent, false)
            )
            TYPE_TV_TILE -> TvTileHolder(
                inflater.inflate(R.layout.item_tv_tile, parent, false)
            )
            else -> EmptyHolder(
                inflater.inflate(R.layout.item_home_empty, parent, false)
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (holder) {
            is ChannelRowHolder -> holder.bind(visibleChannels[position])
            is TournamentRowHolder -> holder.bind(visibleTournaments[position])
            is TvTileHolder -> holder.bind(visibleChannels[position])
            is EmptyHolder -> holder.bind(emptyText())
        }
    }

    private fun emptyText(): String {
        return if (query.isBlank()) {
            if (kind == KIND_TOURNAMENTS) "No tournaments yet." else "No channels yet."
        } else {
            "No results found."
        }
    }

    private inner class ChannelRowHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val tile: FrameLayout = view.findViewById(R.id.channelTile)
        private val logo: ImageView = view.findViewById(R.id.channelLogo)
        private val fallback: TextView = view.findViewById(R.id.channelLogoFallback)
        private val nameText: TextView = view.findViewById(R.id.channelName)
        private val subtitleText: TextView = view.findViewById(R.id.channelSubtitle)
        private val watchButton: TextView = view.findViewById(R.id.channelWatch)
        private var channel: ListChannel? = null

        init {
            view.background = roundedBg(
                COLOR_SURFACE_CONTAINER,
                view.dp(16).toFloat(),
                COLOR_OUTLINE_VARIANT,
                view.dp(1)
            )
            watchButton.background = roundedBg(Color.parseColor("#DC2626"), 999f)
            watchButton.setCompoundDrawablesRelativeWithIntrinsicBounds(
                R.drawable.ic_play, 0, 0, 0
            )
            watchButton.compoundDrawableTintList =
                android.content.res.ColorStateList.valueOf(Color.WHITE)
            val play = { channel?.let { onPlayChannel(it) } }
            view.setOnClickListener { play() }
            watchButton.setOnClickListener { play() }
        }

        fun bind(ch: ListChannel) {
            channel = ch
            tile.background = roundedBg(
                logoTileBg(ch.logoBackgroundColor, Color.parseColor("#1E293B")),
                tile.dp(8).toFloat(),
                COLOR_OUTLINE_VARIANT,
                tile.dp(1)
            )
            ImageLoader.load(ch.logoUrl, logo, fallback, ch.initials)
            nameText.text = ch.name
            if (ch.description.isBlank()) {
                subtitleText.visibility = View.GONE
            } else {
                subtitleText.visibility = View.VISIBLE
                subtitleText.text = ch.description
            }
            // TV Mode: bigger tile, scaled text, orange focus ring.
            TvMode.resizeSquare(tile, 56)
            TvMode.applyTextSizes(itemView, tvMode)
            TvMode.applyFocusRing(itemView, 16)
        }
    }

    private inner class TournamentRowHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val tile: FrameLayout = view.findViewById(R.id.tourneyTile)
        private val logo: ImageView = view.findViewById(R.id.tourneyLogo)
        private val icon: ImageView = view.findViewById(R.id.tourneyIcon)
        private val nameText: TextView = view.findViewById(R.id.tourneyName)
        private val sportText: TextView = view.findViewById(R.id.tourneySport)
        private val liveBadge: TextView = view.findViewById(R.id.tourneyLiveBadge)
        private var tournament: ListTournament? = null

        init {
            view.background = roundedBg(
                COLOR_SURFACE_CONTAINER,
                view.dp(16).toFloat(),
                COLOR_OUTLINE_VARIANT,
                view.dp(1)
            )
            view.setOnClickListener {
                tournament?.webUrl?.takeIf { it.isNotBlank() }?.let { onOpenTournament(it) }
            }
        }

        fun bind(t: ListTournament) {
            tournament = t
            tile.background = roundedBg(
                logoTileBg(t.logoBackgroundColor, Color.parseColor("#1E293B")),
                tile.dp(8).toFloat(),
                COLOR_OUTLINE_VARIANT,
                tile.dp(1)
            )
            if (t.logoUrl.isNullOrBlank()) {
                logo.visibility = View.GONE
                icon.visibility = View.VISIBLE
                icon.setImageResource(sportIconRes(t.sport))
                icon.imageTintList = android.content.res.ColorStateList.valueOf(
                    ContextCompat.getColor(icon.context, sportIconTintRes(t.sport))
                )
            } else {
                icon.visibility = View.GONE
                logo.visibility = View.VISIBLE
                ImageLoader.load(t.logoUrl, logo, null, "", 128)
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

    private inner class TvTileHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val tile: FrameLayout = view.findViewById(R.id.tvTile)
        private val logo: ImageView = view.findViewById(R.id.tvLogo)
        private val fallback: TextView = view.findViewById(R.id.tvLogoFallback)
        private val nameText: TextView = view.findViewById(R.id.tvName)
        private val liveBadge: TextView = view.findViewById(R.id.tvLiveBadge)
        private var channel: ListChannel? = null

        init {
            view.background = roundedBg(
                COLOR_SURFACE_CONTAINER,
                view.dp(16).toFloat(),
                COLOR_OUTLINE_VARIANT,
                view.dp(1)
            )
            tile.background = roundedBg(
                Color.parseColor("#1E293B"),
                tile.dp(12).toFloat(),
                COLOR_OUTLINE_VARIANT,
                tile.dp(1)
            )
            liveBadge.background = roundedBg(Color.parseColor("#DC2626"), 999f)
            view.setOnClickListener { channel?.let { onPlayChannel(it) } }
        }

        fun bind(ch: ListChannel) {
            channel = ch
            ImageLoader.load(ch.logoUrl, logo, fallback, ch.initials)
            nameText.text = ch.name
            // TV Mode: taller tile, scaled text, orange focus ring.
            TvMode.resizeHeight(tile, 96)
            TvMode.applyTextSizes(itemView, tvMode)
            TvMode.applyFocusRing(itemView, 16)
        }
    }

    private class EmptyHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val text: TextView = view.findViewById(R.id.emptyText)
        fun bind(message: String) {
            text.text = message
            TvMode.scaleTextSizes(itemView)
        }
    }
}
