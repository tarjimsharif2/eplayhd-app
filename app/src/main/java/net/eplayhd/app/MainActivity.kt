package net.eplayhd.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.GravityCompat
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
            }

            override fun onPageFinished(view: WebView, url: String) {
                binding.progressBar.visibility = View.GONE
                binding.swipeRefresh.isRefreshing = false
                hideSiteChrome(view)
                // The design script generates styles asynchronously;
                // re-apply the app chrome hiding once it has run.
                view.postDelayed({ hideSiteChrome(view) }, 1000)
                hideSplash()
                syncBottomNav(url)
            }

            override fun onReceivedError(
                view: WebView, request: WebResourceRequest, error: WebResourceError
            ) {
                if (request.isForMainFrame) {
                    binding.progressBar.visibility = View.GONE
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

        // Native bottom navigation: Home / Channels / Tournaments.
        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_home -> { webView.loadUrl(HOME_URL); true }
                R.id.nav_channels -> { webView.loadUrl(CHANNELS_URL); true }
                R.id.nav_tournaments -> { webView.loadUrl(TOURNAMENTS_URL); true }
                else -> false
            }
        }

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
        if (savedInstanceState == null) webView.loadUrl(startUrl)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    binding.drawerLayout.isDrawerOpen(GravityCompat.START) ->
                        binding.drawerLayout.closeDrawer(GravityCompat.START)
                    customView != null -> webView.webChromeClient?.onHideCustomView()
                    webView.canGoBack() -> webView.goBack()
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
        }
    }

    private fun syncBottomNav(url: String) {
        val itemId = when {
            url.contains("/channels") -> R.id.nav_channels
            url.contains("/tournaments") -> R.id.nav_tournaments
            else -> R.id.nav_home
        }
        if (binding.bottomNav.selectedItemId != itemId) {
            binding.bottomNav.selectedItemId = itemId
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
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_URL)?.takeIf { it.startsWith("https://eplayhd.net") }?.let {
            binding.webView.loadUrl(it)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        binding.webView.saveState(outState)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        binding.webView.restoreState(savedInstanceState)
    }
}
