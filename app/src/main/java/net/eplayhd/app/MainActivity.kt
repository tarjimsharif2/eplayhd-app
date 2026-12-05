package net.eplayhd.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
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
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.GravityCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import net.eplayhd.app.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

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

    // ---- Native home (Phase 1) ----
    private var homeAdapter: HomeAdapter? = null
    private var homeVisible = false
    private var homeHasData = false
    private var homeQuery = ""
    private var homeFetchSeq = 0
    private var suppressBottomNavCallback = false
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

    /** Show the native home; fetch the feed if it has never loaded. */
    private fun showNativeHome() {
        if (binding.maintenanceView.visibility == View.VISIBLE) return
        homeVisible = true
        binding.homeContainer.visibility = View.VISIBLE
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
        binding.homeContainer.visibility = View.GONE
        binding.swipeRefresh.visibility = View.VISIBLE
        homeAdapter?.setHomeVisible(false)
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
        binding.webLoadingView.visibility = View.GONE
        binding.swipeRefresh.visibility = View.GONE
        homeVisible = false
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
            onPlay = { kind, slug, title, webUrl ->
                streamPlayerLauncher.launch(
                    StreamPlayerActivity.newIntent(this, kind, slug, title, webUrl)
                )
            }
        )
        homeAdapter = adapter
        val grid = GridLayoutManager(this, HomeAdapter.SPAN_COUNT)
        grid.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int = adapter.spanSize(position)
        }
        binding.homeRecyclerView.layoutManager = grid
        binding.homeRecyclerView.adapter = adapter

        // Search box: rounded background (built in code — no new drawable
        // resources), debounced refetch with ?q=, immediate on Search key.
        val searchBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 12f * resources.displayMetrics.density
            setColor(Color.parseColor("#1C2530"))
        }
        binding.homeSearchInput.background = searchBg
        binding.homeSearchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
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
                loadHomeFeed(view.text.toString().trim())
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.hideSoftInputFromWindow(view.windowToken, 0)
                true
            } else {
                false
            }
        }

        binding.homeSwipeRefresh.setColorSchemeColors(
            ContextCompat.getColor(this, R.color.primary)
        )
        binding.homeSwipeRefresh.setOnRefreshListener { loadHomeFeed(homeQuery) }
        binding.homeRetryButton.setOnClickListener { loadHomeFeed(homeQuery) }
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
        binding.bellBadge.visibility = if (unread > 0) View.VISIBLE else View.GONE
        binding.bellBadge.text = if (unread > 99) "99+" else unread.toString()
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
        // Tournaments (WebView, as before).
        binding.bottomNav.setOnItemSelectedListener { item ->
            if (suppressBottomNavCallback) {
                true
            } else when (item.itemId) {
                R.id.nav_home -> { showNativeHome(); true }
                R.id.nav_channels -> { showWebView(); webView.loadUrl(CHANNELS_URL); true }
                R.id.nav_tournaments -> { showWebView(); webView.loadUrl(TOURNAMENTS_URL); true }
                else -> false
            }
        }
        setupNativeHome()

        // Native drawer menu, Sportzfy-style.
        binding.navView.menu.findItem(R.id.drawer_floating).isChecked = floatingEnabled()
        binding.navView.setNavigationItemSelectedListener { item ->
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            when (item.itemId) {
                R.id.drawer_network_stream -> {
                    startActivity(Intent(this, NetworkStreamActivity::class.java))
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
                    AppUpdate.check(this) { message ->
                        binding.maintenanceText.text = message
                        binding.maintenanceView.visibility = View.VISIBLE
                        binding.swipeRefresh.visibility = View.GONE
                        binding.homeContainer.visibility = View.GONE
                        homeVisible = false
                        homeAdapter?.setHomeVisible(false)
                    }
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
        } else if (savedInstanceState.getBoolean("home_visible", false)) {
            showNativeHome()
        } else {
            showWebView()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    binding.drawerLayout.isDrawerOpen(GravityCompat.START) ->
                        binding.drawerLayout.closeDrawer(GravityCompat.START)
                    customView != null -> webView.webChromeClient?.onHideCustomView()
                    binding.maintenanceView.visibility == View.VISIBLE -> finish()
                    homeVisible -> finish()
                    webView.canGoBack() -> webView.goBack()
                    // A page opened from the native home with no WebView
                    // history returns to the native home, not out of the app.
                    homeHasData -> showNativeHome()
                    else -> finish()
                }
            }
        })

        // Device registration + update check run once per launch, never block the page.
        DeviceRegistration.register(this, null)
        AppUpdate.check(this) { message ->
            binding.maintenanceText.text = message
            binding.maintenanceView.visibility = View.VISIBLE
            binding.swipeRefresh.visibility = View.GONE
            binding.homeContainer.visibility = View.GONE
            homeVisible = false
            homeAdapter?.setHomeVisible(false)
        }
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
        outState.putBoolean("home_visible", homeVisible)
        outState.putString("home_query", homeQuery)
        binding.webView.saveState(outState)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        binding.webView.restoreState(savedInstanceState)
    }
}
