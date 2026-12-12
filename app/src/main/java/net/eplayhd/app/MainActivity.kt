package net.eplayhd.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.util.Rational
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import net.eplayhd.app.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity(), AppUpdate.ForceUpdateHost {

    companion object {
        const val EXTRA_URL = "extra_url"
        const val HOME_URL = "https://eplayhd.net/"
        const val CHANNELS_URL = "https://eplayhd.net/channels"
        const val TOURNAMENTS_URL = "https://eplayhd.net/tournaments"
        const val PREFS = "eplayhd"
        const val PREF_FLOATING = "floating_player"
    }

    private lateinit var binding: ActivityMainBinding
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var splashHidden = false

    // ---- Forced update block (panel force_update): while active the
    // full-screen block covers the activity, Back is ignored, the
    // drawer is locked, and onResume re-checks so returning from the
    // installer without installing re-blocks. ----
    private var forceUpdateActive = false
    private var forceUpdateApkUrl: String? = null
    private var forceUpdateLatest: String? = null
    private var forceUpdateApkSize: Long = -1L
    private var forceUpdateLatestCode: Int = 0
    private var forceUpdateCurrentCode: Int = 0
    private var forceUpdateDownloading = false

    // ---- Native home (Phase 1) ----
    private var homeAdapter: HomeAdapter? = null
    private var homeVisible = false
    private var homeHasData = false
    private var homeQuery = ""
    private var homeFetchSeq = 0
    private var suppressBottomNavCallback = false

    // ---- App info (Notice / Join Us / Copyright / Email): values
    // the admin sets in App Manager, fetched from the feed and
    // cached. Starts empty: the matching drawer items stay hidden
    // until values arrive from the cache or the feed. ----
    private var appInfo: AppInfo = AppInfo.EMPTY

    // ---- Native Channels / Tournaments / TV Mode lists (Stitch) ----
    private var listsAdapter: ListsAdapter? = null
    private var listVisible = false
    private var currentScreen = "home"
    private var currentListKind = ListsAdapter.KIND_CHANNELS
    private var listsChannelsLoaded = false
    private var listsTournamentsLoaded = false
    private var listChannelsSeq = 0
    private var listTournamentsSeq = 0

    // ---- Whole-app TV Mode switch (drawer) ----
    private var tvModeSwitch: SwitchCompat? = null
    private val homeTickHandler = Handler(Looper.getMainLooper())
    private val searchHandler = Handler(Looper.getMainLooper())
    private var searchRunnable: Runnable? = null
    private val homeTickRunnable = object : Runnable {
        override fun run() {
            if (homeVisible) {
                homeAdapter?.tick(System.currentTimeMillis() / 1000)
            }
            homeTickHandler.postDelayed(this, 1000)
        }
    }

    private fun isHomeUrl(url: String): Boolean {
        val stripped = url.trimEnd('/')
        return stripped == HOME_URL.trimEnd('/') || stripped == "https://eplayhd.net"
    }

    /** Maintenance block shared by the launch check and the drawer check. */
    private fun showMaintenanceBlock(message: String) {
        binding.maintenanceText.text = message
        binding.maintenanceView.visibility = View.VISIBLE
        binding.swipeRefresh.visibility = View.GONE
        binding.homeContainer.visibility = View.GONE
        binding.listContainer.visibility = View.GONE
        homeVisible = false
        listVisible = false
        homeAdapter?.setHomeVisible(false)
    }

    /** Full-screen forced-update block: covers the whole activity. */
    override fun showForceUpdate(
        apkUrl: String,
        latestVersion: String,
        changelog: String,
        latestVersionCode: Int,
        apkSizeBytes: Long,
        currentVersion: String,
        currentVersionCode: Int
    ) {
        forceUpdateActive = true
        forceUpdateApkUrl = apkUrl
        forceUpdateLatest = latestVersion
        forceUpdateApkSize = apkSizeBytes
        forceUpdateLatestCode = latestVersionCode
        forceUpdateCurrentCode = currentVersionCode
        forceUpdateDownloading = false
        binding.updateBlockMessage.text =
            if (changelog.isNotBlank()) changelog
            else "A new version of ePlayHD is available. Update to continue."
        binding.updateBlockVersion.text =
            if (currentVersion.isNotBlank()) "v$currentVersion → v$latestVersion"
            else "New version v$latestVersion"
        binding.updateBlockStatus.visibility = View.GONE
        binding.updateBlockStatus.setTextColor(getColor(R.color.text_secondary))
        binding.updateBlockProgress.visibility = View.GONE
        binding.updateBlockProgress.isIndeterminate = false
        binding.updateBlockProgress.progress = 0
        binding.updateBlockProgressText.visibility = View.GONE
        binding.updateBlockButton.text = "Update"
        binding.updateBlockButton.isEnabled = true
        binding.updateBlockButton.alpha = 1f
        binding.updateBlockView.visibility = View.VISIBLE
        binding.drawerLayout.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED)
    }

    override fun hideForceUpdate() {
        if (!forceUpdateActive && binding.updateBlockView.visibility != View.VISIBLE) return
        forceUpdateActive = false
        forceUpdateApkUrl = null
        forceUpdateLatest = null
        forceUpdateApkSize = -1L
        forceUpdateLatestCode = 0
        forceUpdateCurrentCode = 0
        forceUpdateDownloading = false
        binding.updateBlockProgress.visibility = View.GONE
        binding.updateBlockProgressText.visibility = View.GONE
        binding.updateBlockView.visibility = View.GONE
        binding.drawerLayout.closeDrawer(GravityCompat.START)
        binding.drawerLayout.setDrawerLockMode(DrawerLayout.LOCK_MODE_UNLOCKED)
    }

    /** Block-screen Update/Retry: in-app download with progress, then the installer. */
    private fun onForceUpdateButton() {
        if (forceUpdateDownloading) return
        val apkUrl = forceUpdateApkUrl ?: return
        val latest = forceUpdateLatest ?: ""
        forceUpdateDownloading = true
        binding.updateBlockButton.isEnabled = false
        binding.updateBlockButton.alpha = 0.5f
        binding.updateBlockButton.text = "Downloading…"
        binding.updateBlockStatus.visibility = View.GONE
        binding.updateBlockStatus.setTextColor(getColor(R.color.text_secondary))
        binding.updateBlockProgress.isIndeterminate = false
        binding.updateBlockProgress.progress = 0
        binding.updateBlockProgress.visibility = View.VISIBLE
        binding.updateBlockProgressText.text = "Preparing download…"
        binding.updateBlockProgressText.visibility = View.VISIBLE
        AppUpdate.downloadWithProgress(
            this,
            apkUrl,
            latest,
            forceUpdateApkSize,
            object : AppUpdate.UpdateDownloadListener {
                override fun onProgress(bytesDownloaded: Long, totalBytes: Long) {
                    if (totalBytes > 0) {
                        binding.updateBlockProgress.isIndeterminate = false
                        binding.updateBlockProgress.progress =
                            ((bytesDownloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                        binding.updateBlockProgressText.text =
                            "${binding.updateBlockProgress.progress}% • " +
                                "${formatMb(bytesDownloaded)} / ${formatMb(totalBytes)}"
                    } else {
                        binding.updateBlockProgress.isIndeterminate = true
                        binding.updateBlockProgressText.text =
                            "${formatMb(bytesDownloaded)} downloaded…"
                    }
                }

                override fun onVerifying() {
                    binding.updateBlockProgress.isIndeterminate = true
                    binding.updateBlockProgressText.text = "Verifying update…"
                    binding.updateBlockButton.text = "Verifying…"
                }

                override fun onInstalling() {
                    forceUpdateDownloading = false
                    binding.updateBlockProgressText.text = "Opening installer…"
                    binding.updateBlockButton.text = "Installing…"
                }

                override fun onFailed(message: String) {
                    forceUpdateDownloading = false
                    binding.updateBlockProgress.visibility = View.GONE
                    binding.updateBlockProgressText.visibility = View.GONE
                    binding.updateBlockStatus.text = message
                    binding.updateBlockStatus.setTextColor(getColor(R.color.live))
                    binding.updateBlockStatus.visibility = View.VISIBLE
                    binding.updateBlockButton.text = "Retry"
                    binding.updateBlockButton.isEnabled = true
                    binding.updateBlockButton.alpha = 1f
                }
            }
        )
    }

    private fun formatMb(bytes: Long): String {
        val mb = bytes / 1_048_576.0
        return if (mb >= 10) "${mb.toInt()} MB" else String.format("%.1f MB", mb)
    }

    /** Show the native home; fetch the feed if it has never loaded. */
    private fun showNativeHome() {
        if (binding.maintenanceView.visibility == View.VISIBLE) return
        homeVisible = true
        listVisible = false
        currentScreen = "home"
        binding.homeContainer.visibility = View.VISIBLE
        binding.listContainer.visibility = View.GONE
        binding.swipeRefresh.visibility = View.GONE
        binding.errorView.visibility = View.GONE
        binding.progressBar.visibility = View.GONE
        binding.webLoadingView.visibility = View.GONE
        homeAdapter?.setHomeVisible(true)
        if (binding.bottomNav.selectedItemId != R.id.nav_home) {
            suppressBottomNavCallback = true
            binding.bottomNav.selectedItemId = R.id.nav_home
            suppressBottomNavCallback = false
        }
        if (!homeHasData) loadHomeFeed(homeQuery)
    }

    /** Show the WebView (a match/channel/tournament page). */
    private fun showWebView() {
        homeVisible = false
        listVisible = false
        currentScreen = "web"
        binding.homeContainer.visibility = View.GONE
        binding.listContainer.visibility = View.GONE
        binding.swipeRefresh.visibility = View.VISIBLE
        homeAdapter?.setHomeVisible(false)
    }

    /** Show a native list screen: Channels, Tournaments, or the TV
        Channels grid (a large-tile grid over the same channels feed).
        The bottom nav stays on Home/Channels/Tournaments exactly as
        in the Stitch demo — the TV grid is reached from the drawer
        only, so it does not change the bottom-nav selection. (The
        whole-app TV Mode switch is separate: see TvMode.) */
    private fun showNativeList(kind: String) {
        if (binding.maintenanceView.visibility == View.VISIBLE) return
        homeVisible = false
        listVisible = true
        currentScreen = kind
        currentListKind = kind
        binding.homeContainer.visibility = View.GONE
        binding.swipeRefresh.visibility = View.GONE
        binding.errorView.visibility = View.GONE
        binding.progressBar.visibility = View.GONE
        binding.webLoadingView.visibility = View.GONE
        binding.listContainer.visibility = View.VISIBLE
        homeAdapter?.setHomeVisible(false)
        val isTv = kind == ListsAdapter.KIND_TV
        binding.listTitle.text = when (kind) {
            ListsAdapter.KIND_TOURNAMENTS -> "Live Tournaments"
            ListsAdapter.KIND_TV -> "TV Channels"
            else -> "Sports Channels"
        }
        if (kind == ListsAdapter.KIND_TOURNAMENTS) {
            binding.listSubtitle.visibility = View.GONE
        } else {
            binding.listSubtitle.visibility = View.VISIBLE
            binding.listSubtitle.text = "Live 1080p HD sports networks"
        }
        if (!isTv) {
            val itemId = if (kind == ListsAdapter.KIND_TOURNAMENTS) {
                R.id.nav_tournaments
            } else {
                R.id.nav_channels
            }
            if (binding.bottomNav.selectedItemId != itemId) {
                suppressBottomNavCallback = true
                binding.bottomNav.selectedItemId = itemId
                suppressBottomNavCallback = false
            }
        }
        applyListLayoutManager(isTv)
        listsAdapter?.setKind(kind, isTv)
        listsAdapter?.setQuery(binding.homeSearchInput.text.toString().trim())
        when (kind) {
            ListsAdapter.KIND_TOURNAMENTS -> {
                if (!listsTournamentsLoaded) loadListTournaments()
            }
            else -> {
                if (!listsChannelsLoaded) loadListChannels()
            }
        }
        hideSplash()
    }

    private fun applyListLayoutManager(grid: Boolean) {
        val density = resources.displayMetrics.density
        // TV Mode scale is 1.0 on the phone path, so these paddings
        // are unchanged when the mode is off.
        val scale = TvMode.scale(this)
        val wide = resources.configuration.screenWidthDp >= 900
        val landscape = resources.configuration.orientation ==
            Configuration.ORIENTATION_LANDSCAPE
        if (grid) {
            // TV grid: more columns on a wide TV screen (3 portrait /
            // 5 landscape) so the tiles use the width; phone spans
            // (2 / 4) are unchanged.
            val span = when {
                TvMode.isEnabled(this) && wide && landscape -> 5
                TvMode.isEnabled(this) && wide -> 3
                landscape -> 4
                else -> 2
            }
            binding.listRecyclerView.layoutManager = GridLayoutManager(this, span)
            val side = (10 * density * scale).toInt()
            binding.listRecyclerView.setPaddingRelative(
                side, 0, side, (16 * density * scale).toInt()
            )
        } else {
            binding.listRecyclerView.layoutManager = LinearLayoutManager(this)
            binding.listRecyclerView.setPaddingRelative(
                0, 0, 0, (16 * density * scale).toInt()
            )
        }
    }

    /**
     * Whole-app TV Mode switch (drawer row). The checked state is set
     * from the persisted flag BEFORE the listener is attached, so
     * launch never fires a toggle. Toggling persists the flag and
     * recreates the activity: every screen then rebinds under the
     * new flag, and turning the mode off restores the phone layout
     * exactly (fresh inflation, phone dimensions, no stale scale).
     */
    private fun setupTvModeSwitch() {
        val item = binding.navView.menu.findItem(R.id.drawer_tv_mode_switch)
        val switchView = item.actionView as? SwitchCompat ?: return
        tvModeSwitch = switchView
        switchView.isChecked = TvMode.isEnabled(this)
        switchView.setOnCheckedChangeListener { _, checked ->
            if (TvMode.isEnabled(this) == checked) return@setOnCheckedChangeListener
            TvMode.setEnabled(this, checked)
            Toast.makeText(
                this,
                if (checked) "TV Mode on" else "TV Mode off",
                Toast.LENGTH_SHORT
            ).show()
            recreate()
        }
    }

    /**
     * TV Mode chrome: header, search bar, bottom nav, drawer and
     * splash scale up; adapters get the flag so every list rebinds
     * scaled. No-op (except the adapter flags, which match their
     * defaults) while the mode is off, so the phone layout is
     * untouched. All sizes below are the XML phone values times
     * [TvMode.SCALE].
     */
    private fun applyTvMode() {
        val tv = TvMode.isEnabled(this)
        val wide = resources.configuration.screenWidthDp >= 900 ||
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        homeAdapter?.setTvMode(tv, tv && wide)
        listsAdapter?.setTvMode(tv)
        if (!tv) return
        val density = resources.displayMetrics.density
        fun tvDp(v: Int) = (v * density * TvMode.SCALE).toInt()

        // Header: taller row, bigger menu/bell targets, bigger logo.
        binding.headerRow.layoutParams.height = tvDp(56)
        binding.menuButton.layoutParams.width = tvDp(40)
        binding.menuButton.layoutParams.height = tvDp(40)
        binding.menuButton.setPadding(tvDp(8), tvDp(8), tvDp(8), tvDp(8))
        binding.bellButton.layoutParams.width = tvDp(40)
        binding.bellButton.layoutParams.height = tvDp(40)
        binding.bellButton.setPadding(tvDp(8), tvDp(8), tvDp(8), tvDp(8))
        binding.bellWrap.layoutParams.width = tvDp(40)
        binding.bellWrap.layoutParams.height = tvDp(40)
        binding.headerLogoWrap.layoutParams.height = tvDp(36)
        binding.headerLogoImage.layoutParams.width = tvDp(104)
        binding.headerLogoImage.layoutParams.height = tvDp(28)
        // Search bar: taller pill, larger text.
        binding.searchBarRow.layoutParams.height = tvDp(48)
        binding.homeSearchInput.textSize = 13f * TvMode.SCALE
        // List titles.
        binding.listTitle.textSize = 22f * TvMode.SCALE
        binding.listSubtitle.textSize = 11f * TvMode.SCALE
        // Bottom nav: taller bar, bigger icons and labels.
        binding.bottomNav.layoutParams.height = tvDp(58)
        binding.bottomNav.itemIconSize = tvDp(24)
        binding.bottomNav.setItemTextAppearanceActive(R.style.TvBottomNavLabel)
        binding.bottomNav.setItemTextAppearanceInactive(R.style.TvBottomNavLabel)
        // Drawer: wider panel, larger item text/icons, and the
        // orange focus ring on D-pad focus.
        binding.navView.layoutParams.width = tvDp(280)
        binding.navView.setItemTextAppearance(R.style.TvDrawerItemText)
        binding.navView.setItemIconSize(tvDp(24))
        binding.navView.itemBackground =
            ContextCompat.getDrawable(this, R.drawable.bg_nav_item_tv)
        // Drawer header: roomier padding, bigger logo and labels.
        val header = binding.navView.getHeaderView(0)
        header.setPadding(tvDp(24), tvDp(24), tvDp(24), tvDp(24))
        header.findViewById<FrameLayout>(R.id.drawerLogoWrap)
            .layoutParams.height = tvDp(36)
        val drawerLogo = header.findViewById<ImageView>(R.id.drawerLogoImage)
        drawerLogo.layoutParams.width = tvDp(104)
        drawerLogo.layoutParams.height = tvDp(28)
        header.findViewById<TextView>(R.id.drawerTagline).textSize = 10f * TvMode.SCALE
        header.findViewById<TextView>(R.id.headerVersion).textSize = 11f * TvMode.SCALE
        // Splash logo, shown briefly at launch.
        binding.splashLogo.layoutParams.width = tvDp(240)
        binding.splashLogo.layoutParams.height = tvDp(80)
        // List breathing room at the bottom.
        binding.homeRecyclerView.setPadding(0, 0, 0, tvDp(16))
    }

    private fun loadListChannels() {
        val seq = ++listChannelsSeq
        if (!listsChannelsLoaded) {
            binding.listProgressBar.visibility = View.VISIBLE
            binding.listErrorView.visibility = View.GONE
        }
        ListFeed.fetchChannels(this) { result ->
            if (seq != listChannelsSeq) return@fetchChannels
            binding.listSwipeRefresh.isRefreshing = false
            binding.listProgressBar.visibility = View.GONE
            result.onSuccess { channels ->
                listsChannelsLoaded = true
                binding.listErrorView.visibility = View.GONE
                listsAdapter?.setChannels(channels)
                hideSplash()
            }.onFailure {
                hideSplash()
                if (!listsChannelsLoaded) {
                    binding.listErrorView.visibility = View.VISIBLE
                } else {
                    Toast.makeText(
                        this, "Couldn't refresh — showing the last loaded channels.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun loadListTournaments() {
        val seq = ++listTournamentsSeq
        if (!listsTournamentsLoaded) {
            binding.listProgressBar.visibility = View.VISIBLE
            binding.listErrorView.visibility = View.GONE
        }
        ListFeed.fetchTournaments(this) { result ->
            if (seq != listTournamentsSeq) return@fetchTournaments
            binding.listSwipeRefresh.isRefreshing = false
            binding.listProgressBar.visibility = View.GONE
            result.onSuccess { tournaments ->
                listsTournamentsLoaded = true
                binding.listErrorView.visibility = View.GONE
                listsAdapter?.setTournaments(tournaments)
                hideSplash()
            }.onFailure {
                hideSplash()
                if (!listsTournamentsLoaded) {
                    binding.listErrorView.visibility = View.VISIBLE
                } else {
                    Toast.makeText(
                        this, "Couldn't refresh — showing the last loaded tournaments.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun reloadCurrentList() {
        if (currentListKind == ListsAdapter.KIND_TOURNAMENTS) {
            loadListTournaments()
        } else {
            loadListChannels()
        }
    }

    /** Open an eplayhd.net URL from a home card inside the WebView. */
    private fun openHomeUrl(url: String) {
        showWebView()
        binding.webView.loadUrl(url)
    }

    private fun openExternalUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
        }
    }

    private fun showFeedMaintenance(settings: FeedSettings) {
        val title = settings.maintenanceTitle?.takeIf { it.isNotBlank() }
            ?: "ePlayHD is under maintenance."
        val description = settings.maintenanceDescription?.takeIf { it.isNotBlank() }
        binding.maintenanceText.text = if (description != null) "$title\n\n$description" else title
        binding.maintenanceView.visibility = View.VISIBLE
        binding.homeContainer.visibility = View.GONE
        binding.listContainer.visibility = View.GONE
        binding.webLoadingView.visibility = View.GONE
        binding.swipeRefresh.visibility = View.GONE
        homeVisible = false
        listVisible = false
        homeAdapter?.setHomeVisible(false)
        hideSplash()
    }

    private fun loadHomeFeed(query: String) {
        homeQuery = query
        val seq = ++homeFetchSeq
        if (!homeHasData) {
            binding.homeProgressBar.visibility = View.VISIBLE
            binding.homeErrorView.visibility = View.GONE
        }
        HomeFeed.fetch(this, query) { result ->
            // A slower earlier request (e.g. an older search) must not
            // overwrite a newer one that already returned.
            if (seq != homeFetchSeq) return@fetch
            binding.homeSwipeRefresh.isRefreshing = false
            binding.homeProgressBar.visibility = View.GONE
            result.onSuccess { feed ->
                if (feed.settings.maintenanceMode) {
                    showFeedMaintenance(feed.settings)
                    return@onSuccess
                }
                homeHasData = true
                binding.homeErrorView.visibility = View.GONE
                homeAdapter?.setData(feed)
                hideSplash()
            }.onFailure {
                hideSplash()
                if (!homeHasData) {
                    binding.homeErrorView.visibility = View.VISIBLE
                } else {
                    Toast.makeText(
                        this, "Couldn't refresh — showing the last loaded matches.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    /**
     * Native player result: when StreamPlayerActivity cannot play
     * natively (no direct server, old feed, total failure) it
     * finishes with fallback=true and the WebView opens the same
     * page exactly as a tap did before v1.0.7.
     */
    private val streamPlayerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                val data = result.data
                if (data?.getBooleanExtra(StreamPlayerActivity.EXTRA_FALLBACK, false) == true) {
                    data.getStringExtra(StreamPlayerActivity.EXTRA_WEB_URL)
                        ?.takeIf { it.isNotBlank() }
                        ?.let { openHomeUrl(it) }
                }
            }
        }

    private fun setupNativeHome() {
        val adapter = HomeAdapter(
            onOpenUrl = { url -> openHomeUrl(url) },
            onOpenExternal = { url -> openExternalUrl(url) },
            // Match taps play directly in the native player
            // (v1.0.7); the match info shows below the video, and
            // the player falls back to the WebView exactly as
            // before when no server can play natively.
            onPlay = { kind, slug, title, webUrl ->
                streamPlayerLauncher.launch(
                    StreamPlayerActivity.newIntent(this, kind, slug, title, webUrl)
                )
            },
            onShowList = { kind -> showNativeList(kind) }
        )
        homeAdapter = adapter
        val grid = GridLayoutManager(this, HomeAdapter.SPAN_COUNT)
        grid.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int = adapter.spanSize(position)
        }
        binding.homeRecyclerView.layoutManager = grid
        binding.homeRecyclerView.adapter = adapter

        // Bottom nav: selected item orange icon + orange label,
        // unselected items muted — one flat orange tint made every
        // tab look active.
        val navStates = arrayOf(
            intArrayOf(android.R.attr.state_checked),
            intArrayOf(-android.R.attr.state_checked)
        )
        val navIconColors = intArrayOf(
            ContextCompat.getColor(this, R.color.primary),
            ContextCompat.getColor(this, R.color.text_muted)
        )
        val navTextColors = intArrayOf(
            ContextCompat.getColor(this, R.color.primary),
            ContextCompat.getColor(this, R.color.text_muted)
        )
        binding.bottomNav.itemIconTintList = ColorStateList(navStates, navIconColors)
        binding.bottomNav.itemTextColor = ColorStateList(navStates, navTextColors)
        binding.homeSearchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                // Lists filter locally and immediately; the home feed
                // refetches with ?q=, debounced. Over a WebView page
                // typing alone does nothing until Search is pressed.
                if (listVisible) {
                    listsAdapter?.setQuery(s.toString().trim())
                    return
                }
                if (!homeVisible) return
                searchRunnable?.let { searchHandler.removeCallbacks(it) }
                val runnable = Runnable {
                    val q = binding.homeSearchInput.text.toString().trim()
                    if (q != homeQuery) loadHomeFeed(q)
                }
                searchRunnable = runnable
                searchHandler.postDelayed(runnable, 600)
            }
        })
        binding.homeSearchInput.setOnEditorActionListener { view, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                searchRunnable?.let { searchHandler.removeCallbacks(it) }
                val q = view.text.toString().trim()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.hideSoftInputFromWindow(view.windowToken, 0)
                when {
                    listVisible -> listsAdapter?.setQuery(q)
                    homeVisible -> loadHomeFeed(q)
                    else -> {
                        showNativeHome()
                        loadHomeFeed(q)
                    }
                }
                true
            } else {
                false
            }
        }

        binding.homeSwipeRefresh.setColorSchemeColors(
            ContextCompat.getColor(this, R.color.primary)
        )
        binding.homeSwipeRefresh.setOnRefreshListener {
            loadHomeFeed(homeQuery)
            refreshAppInfo()
        }
        binding.homeRetryButton.setOnClickListener { loadHomeFeed(homeQuery) }
    }

    private fun setupLists() {
        val adapter = ListsAdapter(
            onPlayChannel = { ch ->
                val slug = ch.slug?.ifBlank { ch.id } ?: ch.id
                streamPlayerLauncher.launch(
                    StreamPlayerActivity.newIntent(this, "channel", slug, ch.name, ch.webUrl)
                )
            },
            onOpenTournament = { url -> openHomeUrl(url) }
        )
        listsAdapter = adapter
        binding.listRecyclerView.adapter = adapter
        binding.listSwipeRefresh.setColorSchemeColors(
            ContextCompat.getColor(this, R.color.primary)
        )
        binding.listSwipeRefresh.setOnRefreshListener {
            reloadCurrentList()
            refreshAppInfo()
        }
        binding.listRetryButton.setOnClickListener { reloadCurrentList() }
    }

    private fun floatingEnabled(): Boolean =
        getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(PREF_FLOATING, true)

    /** Hide the website's own sticky header and fixed bottom nav inside
        the app: the native top bar and bottom nav already provide them,
        and showing both looks like two apps stacked together. */
    private fun hideSiteChrome(view: WebView) {
        view.evaluateJavascript(
            "(function(){if(document.getElementById('eplayhd-app-chrome'))return;" +
                "var s=document.createElement('style');s.id='eplayhd-app-chrome';" +
                "s.textContent='header.sticky{display:none!important}'+" +
                "'nav[aria-label=\"Bottom navigation\"]{display:none!important}'+" +
                "'.bottom-nav-spacer{display:none!important}';" +
                "document.head.appendChild(s);})();",
            null
        )
    }

    private fun updateBellBadge() {
        val unread = getSharedPreferences(PREFS, MODE_PRIVATE).getInt("push_unread", 0)
        binding.bellDot.visibility = if (unread > 0) View.VISIBLE else View.GONE
    }

    /**
     * App info drawer items: each shows only when the admin has set
     * its value. Cached values apply immediately at launch; the feed
     * fetch refreshes them without blocking the home feed.
     */
    private fun applyAppInfoVisibility() {
        val menu = binding.navView.menu
        menu.findItem(R.id.drawer_notice).isVisible = appInfo.showNotice
        menu.findItem(R.id.drawer_join_us).isVisible = !appInfo.joinLinks.isEmpty
        menu.findItem(R.id.drawer_copyright).isVisible = appInfo.copyrightText.isNotBlank()
        menu.findItem(R.id.drawer_email).isVisible = appInfo.contactEmail.isNotBlank()
    }

    private fun refreshAppInfo() {
        AppInfoStore.fetch(this) { info ->
            if (isFinishing || isDestroyed) return@fetch
            appInfo = info
            applyAppInfoVisibility()
        }
    }

    /**
     * Notice / Copyright dialogs: plain themed dialogs, so they stay
     * on the dark Stitch palette — no hardcoded light backgrounds.
     * The drawer is already closed by the item-selected listener
     * before any dialog is shown.
     */
    private fun showAppInfoDialog(title: String, message: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun showNoticeDialog() {
        if (!appInfo.showNotice) return
        showAppInfoDialog(
            appInfo.noticeTitle.ifBlank { "Notice" },
            appInfo.noticeText
        )
    }

    private fun showCopyrightDialog() {
        if (appInfo.copyrightText.isBlank()) return
        showAppInfoDialog("Copyright", appInfo.copyrightText)
    }

    private fun showJoinUsDialog() {
        val entries = appInfo.joinLinks.entries()
        if (entries.isEmpty()) return
        val labels = entries.map { it.first }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Join Us")
            .setItems(labels) { dialog, which ->
                val url = entries[which].second
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } catch (_: Exception) {
                }
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openContactEmail() {
        val email = appInfo.contactEmail
        if (email.isBlank()) return
        try {
            val intent = Intent(Intent.ACTION_SENDTO).apply {
                data = Uri.parse("mailto:$email")
            }
            if (intent.resolveActivity(packageManager) != null) {
                startActivity(Intent.createChooser(intent, "Email"))
            } else {
                // No mail app: show the address instead of failing.
                Toast.makeText(this, email, Toast.LENGTH_LONG).show()
            }
        } catch (_: Exception) {
            Toast.makeText(this, email, Toast.LENGTH_LONG).show()
        }
    }

    private fun hideSplash() {
        if (splashHidden) return
        splashHidden = true
        binding.splashOverlay.animate().alpha(0f).setDuration(250).withEndAction {
            binding.splashOverlay.visibility = View.GONE
        }.start()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        try {
            val info = packageManager.getPackageInfo(packageName, 0)
            binding.splashVersion.text = "Version ${info.versionName}"
            val header = binding.navView.getHeaderView(0)
            val headerVersion = header.findViewById<android.widget.TextView>(R.id.headerVersion)
            headerVersion.text = "Version ${info.versionName}  •  Live sports, instant access"
        } catch (_: Exception) {
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        val webView = binding.webView
        webView.setBackgroundColor(Color.parseColor("#0B0F14"))
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            // The site loads its design script (Tailwind Play CDN) and
            // some images over plain http in places; blocking mixed
            // content leaves the page unstyled inside the WebView
            // while Chrome (which is more lenient here) looks fine.
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = "$userAgentString ePlayHD-App/${packageName}"
            setSupportZoom(false)
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                // Keep eplayhd inside the app; everything else opens outside.
                return if (request.url.host?.endsWith("eplayhd.net") == true) {
                    false
                } else {
                    try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) { }
                    true
                }
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                binding.progressBar.visibility = View.VISIBLE
                binding.errorView.visibility = View.GONE
                // Loading state only over the WebView surface: while the
                // native home is visible the warm-up load runs silently
                // behind it (see onCreate).
                if (binding.homeContainer.visibility != View.VISIBLE) {
                    binding.webLoadingView.visibility = View.VISIBLE
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                binding.progressBar.visibility = View.GONE
                binding.webLoadingView.visibility = View.GONE
                binding.swipeRefresh.isRefreshing = false
                hideSiteChrome(view)
                // The design script generates styles asynchronously;
                // re-apply the app chrome hiding once it has run.
                view.postDelayed({ hideSiteChrome(view) }, 1000)
                hideSplash()
                syncBottomNav(url)
                // Back / in-page navigation to the home URL returns to
                // the native home instead of the WebView home page.
                if (isHomeUrl(url)) showNativeHome()
            }

            override fun onReceivedError(
                view: WebView, request: WebResourceRequest, error: WebResourceError
            ) {
                if (request.isForMainFrame) {
                    binding.progressBar.visibility = View.GONE
                    binding.webLoadingView.visibility = View.GONE
                    binding.swipeRefresh.isRefreshing = false
                    hideSplash()
                    binding.errorView.visibility = View.VISIBLE
                }
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (customView != null) {
                    callback.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                (window.decorView as ViewGroup).addView(
                    view, ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }

            override fun onHideCustomView() {
                customView?.let { (window.decorView as ViewGroup).removeView(it) }
                customView = null
                customViewCallback?.onCustomViewHidden()
                customViewCallback = null
            }

            override fun onProgressChanged(view: WebView, newProgress: Int) {
                binding.progressBar.progress = newProgress
            }
        }

        binding.swipeRefresh.setOnRefreshListener { webView.reload() }
        binding.retryButton.setOnClickListener { webView.reload() }

        // Native top bar: menu opens the drawer (top-left), bell opens
        // the push-notification inbox (top-right).
        binding.menuButton.setOnClickListener {
            binding.drawerLayout.openDrawer(GravityCompat.START)
        }
        binding.bellButton.setOnClickListener {
            startActivity(Intent(this, NotificationsActivity::class.java))
        }
        updateBellBadge()

        // Native bottom navigation: Home (native feed) / Channels /
        // Tournaments (native lists, as in the Stitch demo).
        binding.bottomNav.setOnItemSelectedListener { item ->
            if (suppressBottomNavCallback) {
                true
            } else when (item.itemId) {
                R.id.nav_home -> { showNativeHome(); true }
                R.id.nav_channels -> { showNativeList(ListsAdapter.KIND_CHANNELS); true }
                R.id.nav_tournaments -> { showNativeList(ListsAdapter.KIND_TOURNAMENTS); true }
                else -> false
            }
        }
        setupNativeHome()
        setupLists()
        applyTvMode()

        // Native drawer menu, Sportzfy-style.
        binding.navView.menu.findItem(R.id.drawer_floating).isChecked = floatingEnabled()
        setupTvModeSwitch()
        // App info items start from the cache (hidden when nothing is
        // cached yet) and refresh from the feed without blocking the
        // home feed load below.
        appInfo = AppInfoStore.load(this)
        applyAppInfoVisibility()
        refreshAppInfo()
        binding.navView.setNavigationItemSelectedListener { item ->
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            when (item.itemId) {
                R.id.drawer_network_stream -> {
                    startActivity(Intent(this, NetworkStreamActivity::class.java))
                    true
                }
                R.id.drawer_tv_mode_switch -> {
                    // Row tap toggles the switch; its listener
                    // persists the flag and recreates the activity.
                    tvModeSwitch?.toggle()
                    true
                }
                R.id.drawer_tv_mode -> {
                    showNativeList(ListsAdapter.KIND_TV)
                    true
                }
                R.id.drawer_notice -> {
                    showNoticeDialog()
                    true
                }
                R.id.drawer_join_us -> {
                    showJoinUsDialog()
                    true
                }
                R.id.drawer_copyright -> {
                    showCopyrightDialog()
                    true
                }
                R.id.drawer_email -> {
                    openContactEmail()
                    true
                }
                R.id.drawer_share -> {
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, "Watch live sports on ePlayHD: $HOME_URL")
                    }
                    startActivity(Intent.createChooser(share, "Share ePlayHD"))
                    true
                }
                R.id.drawer_update -> {
                    Toast.makeText(this, "Checking for updates…", Toast.LENGTH_SHORT).show()
                    AppUpdate.check(this, ::showMaintenanceBlock, this)
                    true
                }
                R.id.drawer_floating -> {
                    val enabled = !floatingEnabled()
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putBoolean(PREF_FLOATING, enabled).apply()
                    item.isChecked = enabled
                    Toast.makeText(
                        this,
                        if (enabled) "Floating Player on" else "Floating Player off",
                        Toast.LENGTH_SHORT
                    ).show()
                    true
                }
                R.id.drawer_refresh -> { webView.reload(); true }
                R.id.drawer_browser -> {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(webView.url ?: HOME_URL)))
                    true
                }
                R.id.drawer_exit -> { finishAffinity(); true }
                else -> false
            }
        }

        // A failed first load can leave a bad cached copy of the
        // design script in the WebView (Chrome keeps a separate cache,
        // which is why the same site looks fine there). Clear the
        // WebView cache once per app version so a fresh copy loads.
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val currentCode = try {
            packageManager.getPackageInfo(packageName, 0).longVersionCode.toInt()
        } catch (_: Exception) {
            0
        }
        if (prefs.getInt("cache_cleared_for", 0) != currentCode) {
            webView.clearCache(true)
            prefs.edit().putInt("cache_cleared_for", currentCode).apply()
        }

        val startUrl = intent?.getStringExtra(EXTRA_URL)?.takeIf { it.startsWith("https://eplayhd.net") }
            ?: HOME_URL
        savedInstanceState?.getString("home_query")?.let { homeQuery = it }
        if (savedInstanceState == null) {
            if (isHomeUrl(startUrl)) {
                // Native home is the launch screen. Warm the WebView in
                // the background exactly as v1.0.4 did (it loaded the
                // home URL at launch): the site, its design script and
                // cache are ready before the first tap, so opening a
                // match no longer shows a black void on a slow
                // connection. The WebView stays hidden behind the native
                // home until a card/nav tap asks for it, and
                // onPageFinished's isHomeUrl -> showNativeHome() keeps
                // working unchanged.
                showNativeHome()
                webView.loadUrl(HOME_URL)
            } else {
                showWebView()
                webView.loadUrl(startUrl)
            }
        } else {
            when (savedInstanceState.getString("screen", "web")) {
                "home" -> showNativeHome()
                ListsAdapter.KIND_CHANNELS,
                ListsAdapter.KIND_TOURNAMENTS,
                ListsAdapter.KIND_TV -> showNativeList(
                    savedInstanceState.getString("screen", ListsAdapter.KIND_CHANNELS)!!
                )
                else -> showWebView()
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    // Forced update: Back is ignored while blocked. The
                    // only way out is installing the update.
                    binding.updateBlockView.visibility == View.VISIBLE -> Unit
                    binding.drawerLayout.isDrawerOpen(GravityCompat.START) ->
                        binding.drawerLayout.closeDrawer(GravityCompat.START)
                    customView != null -> webView.webChromeClient?.onHideCustomView()
                    binding.maintenanceView.visibility == View.VISIBLE -> finish()
                    listVisible -> showNativeHome()
                    homeVisible -> finish()
                    webView.canGoBack() -> webView.goBack()
                    // A page opened from the native home with no WebView
                    // history returns to the native home, not out of the app.
                    homeHasData -> showNativeHome()
                    else -> finish()
                }
            }
        })

        // Forced-update block button: Update downloads + installs, Retry
        // on failure. The block stays up until the update is installed.
        binding.updateBlockButton.setOnClickListener { onForceUpdateButton() }

        // Device registration + update check run once per launch, never block the page.
        DeviceRegistration.register(this, null)
        AppUpdate.check(this, ::showMaintenanceBlock, this)
        homeTickHandler.postDelayed(homeTickRunnable, 1000)
    }

    private fun syncBottomNav(url: String) {
        val itemId = when {
            url.contains("/channels") -> R.id.nav_channels
            url.contains("/tournaments") -> R.id.nav_tournaments
            else -> R.id.nav_home
        }
        if (binding.bottomNav.selectedItemId != itemId) {
            suppressBottomNavCallback = true
            binding.bottomNav.selectedItemId = itemId
            suppressBottomNavCallback = false
        }
    }

    /** Floating Player: when a video is fullscreen and the user leaves,
        shrink it into picture-in-picture instead of stopping it. */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (customView != null && floatingEnabled() && Build.VERSION.SDK_INT >= 26) {
            try {
                enterPictureInPictureMode(
                    PictureInPictureParams.Builder()
                        .setAspectRatio(Rational(16, 9))
                        .build()
                )
            } catch (_: Exception) {
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (forceUpdateActive) {
            // Returned from the installer without installing (or the panel
            // state changed): re-verify and re-block if still forced.
            // A failed/offline check is silent and the block stays up.
            AppUpdate.check(this, ::showMaintenanceBlock, this)
        }
        updateBellBadge()
        homeAdapter?.setHomeVisible(homeVisible)
        homeTickHandler.removeCallbacks(homeTickRunnable)
        homeTickHandler.postDelayed(homeTickRunnable, 1000)
    }

    override fun onPause() {
        super.onPause()
        homeTickHandler.removeCallbacks(homeTickRunnable)
        homeAdapter?.setHomeVisible(false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_URL)?.takeIf { it.startsWith("https://eplayhd.net") }?.let {
            if (isHomeUrl(it)) {
                showNativeHome()
            } else {
                showWebView()
                binding.webView.loadUrl(it)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("screen", currentScreen)
        outState.putString("home_query", homeQuery)
        binding.webView.saveState(outState)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        binding.webView.restoreState(savedInstanceState)
    }
}
