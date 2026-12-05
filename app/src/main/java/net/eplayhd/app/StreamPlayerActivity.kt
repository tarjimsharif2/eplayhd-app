package net.eplayhd.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Native stream player (v1.0.7, Phase 2): plays a match / channel /
 * event DIRECTLY from the origin URL in ExoPlayer — no video bytes
 * ever pass through eplayhd.net. Header values (Referer / Origin /
 * User-Agent) come automatically from the feed's 'direct' field for
 * that server row; rows with cookies or DRM material have no direct
 * field and fall back to the website player (WebView) instead.
 *
 * Server chips switch servers without leaving. On a player error the
 * next attempt is tried, then the next server, then an error state
 * with Retry + "Open in web view". When no server can play natively
 * at all, the activity finishes immediately with the WebView
 * fallback result so the tap degrades exactly to the old behaviour.
 * An old feed (no 'direct' field) therefore never crashes and never
 * plays a proxy URL — it falls back to the WebView.
 */
@OptIn(UnstableApi::class)
class StreamPlayerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_KIND = "stream_kind"
        const val EXTRA_SLUG = "stream_slug"
        const val EXTRA_TITLE = "stream_title"
        const val EXTRA_WEB_URL = "web_url"
        const val EXTRA_FALLBACK = "fallback"

        fun newIntent(context: Context, kind: String, slug: String, title: String, webUrl: String): Intent =
            Intent(context, StreamPlayerActivity::class.java).apply {
                putExtra(EXTRA_KIND, kind)
                putExtra(EXTRA_SLUG, slug)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_WEB_URL, webUrl)
            }
    }

    private lateinit var playerView: PlayerView
    private lateinit var playerContainer: FrameLayout
    private lateinit var headerView: View
    private lateinit var statusText: TextView
    private lateinit var loadingView: View
    private lateinit var loadingText: TextView
    private lateinit var errorView: View
    private lateinit var errorText: TextView
    private lateinit var chipsRow: LinearLayout

    private var player: ExoPlayer? = null
    private var kind: String = "match"
    private var slug: String = ""
    private var webUrl: String = ""

    private var servers: List<FeedServerInfo> = emptyList()
    private var serversLoaded: Boolean = false
    private var activeServerId: String = ""
    private var currentServerIndex: Int = -1
    private var currentAttempts: List<PlaybackAttempt> = emptyList()
    private var currentAttemptIndex: Int = 0
    private var generation: Int = 0
    private var isFullscreen: Boolean = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private val playerListener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            Log.w("EPlayHD", "stream player error: ${error.message}")
            advanceAfterError()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_READY -> {
                    hideLoading()
                    hideError()
                    val name = currentServerName()
                    statusText.text = if (name.isNotBlank()) "Playing via $name • Direct" else "Playing • Direct"
                }
                Player.STATE_BUFFERING -> {
                    hideError()
                    showLoading("Buffering…")
                }
                Player.STATE_ENDED -> advanceAfterError()
                else -> Unit
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_stream_player)

        kind = intent.getStringExtra(EXTRA_KIND).orEmpty().ifBlank { "match" }
        slug = intent.getStringExtra(EXTRA_SLUG).orEmpty()
        webUrl = intent.getStringExtra(EXTRA_WEB_URL).orEmpty()
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Live Stream" }

        playerView = findViewById(R.id.streamPlayerView)
        playerContainer = findViewById(R.id.streamPlayerContainer)
        headerView = findViewById(R.id.streamHeader)
        statusText = findViewById(R.id.streamStatusText)
        loadingView = findViewById(R.id.streamLoadingView)
        loadingText = findViewById(R.id.streamLoadingText)
        errorView = findViewById(R.id.streamErrorView)
        errorText = findViewById(R.id.streamErrorText)
        chipsRow = findViewById(R.id.streamServerChips)

        findViewById<TextView>(R.id.streamTitleText).text = title
        findViewById<Button>(R.id.streamBackButton).setOnClickListener { finish() }
        findViewById<Button>(R.id.streamFullscreenButton).setOnClickListener {
            setFullscreen(!isFullscreen)
        }
        findViewById<Button>(R.id.streamRetryButton).setOnClickListener {
            if (!serversLoaded) {
                fetchServers()
            } else if (currentServerIndex >= 0) {
                switchServer(currentServerIndex)
            }
        }
        findViewById<Button>(R.id.streamWebViewButton).setOnClickListener { finishWithFallback() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isFullscreen) {
                    setFullscreen(false)
                } else {
                    finish()
                }
            }
        })

        resizePlayer()
        if (slug.isBlank()) {
            finishWithFallback()
            return
        }
        showLoading("Loading…")
        statusText.text = "Finding servers…"
        fetchServers()
    }

    // ---- feed fetch (same null-safe org.json style as HomeFeed) ----

    private fun fetchServers() {
        showLoading("Loading…")
        hideError()
        statusText.text = "Finding servers…"
        val fetchKind = kind
        val fetchSlug = slug
        Thread {
            val result = runCatching { fetchServersSync(fetchKind, fetchSlug) }
            mainHandler.post {
                result.onSuccess { (list, activeId) ->
                    servers = list
                    activeServerId = activeId
                    serversLoaded = true
                    onServersLoaded()
                }.onFailure { ex ->
                    Log.w("EPlayHD", "match-servers failed: ${ex.message}")
                    showLoadingGone()
                    showError(
                        "Could not load servers. Check your connection and try again.",
                        showRetry = true
                    )
                    statusText.text = "Servers unavailable"
                }
            }
        }.start()
    }

    private fun fetchServersSync(fetchKind: String, fetchSlug: String): Pair<List<FeedServerInfo>, String> {
        val encoded = URLEncoder.encode(fetchSlug, "UTF-8")
        val url = URL(Api.FEED_URL + "match-servers.php?kind=" + fetchKind + "&slug=" + encoded)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12_000
            readTimeout = 12_000
        }
        try {
            if (conn.responseCode !in 200..299) throw IllegalStateException("Feed HTTP ${conn.responseCode}")
            val json = JSONObject(conn.inputStream.bufferedReader().readText())
            if (!json.optBoolean("success", false)) {
                throw IllegalStateException(json.optString("error", "Feed unavailable"))
            }
            val list = ArrayList<FeedServerInfo>()
            val arr = json.optJSONArray("servers") ?: return Pair(list, "")
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                list.add(parseServer(obj))
            }
            return Pair(list, json.optString("active_server_id", ""))
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Parses one feed server. Only the non-secret header keys are
     * read from 'direct' (referer / origin / user_agent). A cookie
     * field is NEVER read, even if a future feed ever sent one, and
     * a missing 'direct' object (old feed) means not native-capable.
     */
    private fun parseServer(obj: JSONObject): FeedServerInfo {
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
            id = obj.optString("id", ""),
            name = obj.optString("server_name", "Server"),
            serverType = obj.optString("server_type", "iframe"),
            direct = direct,
            drmPresent = drmObj?.optBoolean("present", false) ?: false
        )
    }

    // ---- server selection / resolution ----

    private fun onServersLoaded() {
        buildChips()
        // Active server first when it can play natively; otherwise
        // the first native-capable server in the returned order.
        var startIndex = servers.indexOfFirst { it.id == activeServerId && StreamResolver.isNativeCapable(it) }
        if (startIndex < 0) startIndex = servers.indexOfFirst { StreamResolver.isNativeCapable(it) }
        if (startIndex < 0) {
            // Nothing can play natively (cookie/DRM rows, invalid
            // rows, or an old feed): degrade to the website player.
            finishWithFallback()
            return
        }
        switchServer(startIndex)
    }

    private fun buildChips() {
        chipsRow.removeAllViews()
        servers.forEachIndexed { index, server ->
            val chip = Button(this).apply {
                text = server.name
                textSize = 13f
                isAllCaps = false
                setTextColor(Color.parseColor("#F1F5F9"))
                val params = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                val margin = dp(4)
                params.setMargins(margin, margin, margin, margin)
                layoutParams = params
                setPadding(dp(14), dp(6), dp(14), dp(6))
                setOnClickListener { switchServer(index) }
            }
            chipsRow.addView(chip)
        }
        refreshChips()
    }

    private fun refreshChips() {
        for (i in 0 until chipsRow.childCount) {
            val chip = chipsRow.getChildAt(i) as? Button ?: continue
            val selected = i == currentServerIndex
            chip.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f * resources.displayMetrics.density
                setColor(Color.parseColor(if (selected) "#F97316" else "#1C2530"))
                setStroke(1, Color.parseColor("#26303D"))
            }
        }
    }

    private fun switchServer(index: Int) {
        if (index < 0 || index >= servers.size) return
        generation++
        releasePlayer()
        currentServerIndex = index
        currentAttempts = emptyList()
        currentAttemptIndex = 0
        refreshChips()
        hideError()
        resolveAndPlay(servers[index], generation)
    }

    private fun resolveAndPlay(server: FeedServerInfo, gen: Int) {
        if (!StreamResolver.isNativeCapable(server)) {
            showLoadingGone()
            showError(
                "“${server.name}” needs the website player, so it cannot play here.",
                showRetry = false
            )
            statusText.text = "“${server.name}” needs the website player"
            return
        }
        showLoading("Loading ${server.name}…")
        statusText.text = "Trying ${server.name}…"
        if (!StreamResolver.needsPageFetch(server)) {
            currentAttempts = StreamResolver.directAttempts(server)
            currentAttemptIndex = 0
            playCurrentAttempt()
            return
        }
        val pageUrl = server.direct!!.url
        Thread {
            val attempts = runCatching { resolvePageAttempts(server, pageUrl) }.getOrDefault(emptyList())
            mainHandler.post {
                if (gen != generation || isFinishing || isDestroyed) return@post
                if (attempts.isEmpty()) {
                    advanceToNextServer()
                } else {
                    currentAttempts = attempts
                    currentAttemptIndex = 0
                    playCurrentAttempt()
                }
            }
        }.start()
    }

    /**
     * Fetches the iframe page DIRECTLY (never through any proxy),
     * extracts stream URLs, and builds direct attempts. Runs off the
     * main thread; callers post results back themselves.
     */
    private fun resolvePageAttempts(server: FeedServerInfo, pageUrl: String): List<PlaybackAttempt> {
        val html = fetchPageText(pageUrl, server.direct!!)
        if (html.isBlank()) return emptyList()
        val urls = StreamResolver.extractStreamUrls(html)
        if (urls.isEmpty()) return emptyList()
        return StreamResolver.attemptsForExtracted(server, pageUrl, urls)
    }

    private fun fetchPageText(pageUrl: String, direct: DirectInfo): String {
        val conn = (URL(pageUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12_000
            readTimeout = 12_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", StreamResolver.DESKTOP_USER_AGENT)
            setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*")
            direct.headers["referer"]?.takeIf { it.isNotBlank() }?.let {
                setRequestProperty("Referer", it)
            }
        }
        try {
            if (conn.responseCode !in 200..299) return ""
            val reader = conn.inputStream.bufferedReader()
            val out = StringBuilder()
            val buf = CharArray(8192)
            while (out.length < 2_000_000) {
                val read = reader.read(buf)
                if (read < 0) break
                out.append(buf, 0, read)
            }
            return out.toString()
        } catch (_: Exception) {
            return ""
        } finally {
            conn.disconnect()
        }
    }

    // ---- playback / cascade ----

    private fun playCurrentAttempt() {
        val attempt = currentAttempts.getOrNull(currentAttemptIndex) ?: run {
            advanceToNextServer()
            return
        }
        playAttempt(attempt)
    }

    private fun playAttempt(attempt: PlaybackAttempt) {
        releasePlayer()
        showLoading("Trying server…")
        hideError()
        val headers = attempt.headers.toMutableMap()
        val httpFactory: HttpDataSource.Factory =
            DefaultHttpDataSource.Factory().setDefaultRequestProperties(headers)
        val mediaSourceFactory = DefaultMediaSourceFactory(this).setDataSourceFactory(httpFactory)
        val exoPlayer = ExoPlayer.Builder(this).setMediaSourceFactory(mediaSourceFactory).build()
        val itemBuilder = MediaItem.Builder().setUri(attempt.url)
        attempt.mimeType?.let { itemBuilder.setMimeType(it) }
        exoPlayer.setMediaItem(itemBuilder.build())
        exoPlayer.addListener(playerListener)
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
        playerView.player = exoPlayer
        player = exoPlayer
    }

    private fun advanceAfterError() {
        currentAttemptIndex++
        if (currentAttemptIndex < currentAttempts.size) {
            playCurrentAttempt()
        } else {
            advanceToNextServer()
        }
    }

    private fun advanceToNextServer() {
        releasePlayer()
        var next = currentServerIndex + 1
        while (next < servers.size && !StreamResolver.isNativeCapable(servers[next])) next++
        if (next < servers.size) {
            switchServer(next)
        } else {
            showLoadingGone()
            showError(
                "No server could play this stream. Try again, or open it in the web view.",
                showRetry = true
            )
            statusText.text = "No playable server"
        }
    }

    private fun currentServerName(): String =
        servers.getOrNull(currentServerIndex)?.name.orEmpty()

    private fun releasePlayer() {
        player?.removeListener(playerListener)
        player?.release()
        player = null
        playerView.player = null
    }

    // ---- fallback / states ----

    private fun finishWithFallback() {
        val result = Intent().apply {
            putExtra(EXTRA_FALLBACK, true)
            putExtra(EXTRA_WEB_URL, webUrl)
        }
        setResult(RESULT_OK, result)
        finish()
    }

    private fun showLoading(text: String) {
        loadingText.text = text
        loadingView.visibility = View.VISIBLE
    }

    private fun showLoadingGone() {
        loadingView.visibility = View.GONE
    }

    private fun hideLoading() {
        loadingView.visibility = View.GONE
    }

    private fun showError(message: String, showRetry: Boolean) {
        errorText.text = message
        findViewById<Button>(R.id.streamRetryButton).visibility =
            if (showRetry) View.VISIBLE else View.GONE
        errorView.visibility = View.VISIBLE
    }

    private fun hideError() {
        errorView.visibility = View.GONE
    }

    // ---- fullscreen / sizing ----

    @SuppressLint("SourceLockedOrientationActivity")
    private fun setFullscreen(on: Boolean) {
        isFullscreen = on
        requestedOrientation = if (on) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (on) {
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        } else {
            View.SYSTEM_UI_FLAG_VISIBLE
        }
        headerView.visibility = if (on) View.GONE else View.VISIBLE
        statusText.visibility = if (on) View.GONE else View.VISIBLE
        chipsRow.parent?.let { (it as? View)?.visibility = if (on) View.GONE else View.VISIBLE }
        findViewById<Button>(R.id.streamFullscreenButton).text =
            if (on) "Exit fullscreen" else "Fullscreen"
        resizePlayer()
    }

    private fun resizePlayer() {
        playerContainer.post {
            val width = playerContainer.width
            if (width <= 0) return@post
            val params = playerContainer.layoutParams
            if (isFullscreen) {
                params.height = ViewGroup.LayoutParams.MATCH_PARENT
            } else {
                val sixteenNine = width * 9 / 16
                val maxHeight = (resources.displayMetrics.heightPixels * 0.62).toInt()
                params.height = minOf(sixteenNine, maxHeight)
            }
            playerContainer.layoutParams = params
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        resizePlayer()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onPause() {
        super.onPause()
        player?.pause()
    }

    override fun onResume() {
        super.onResume()
        player?.play()
    }

    override fun onDestroy() {
        super.onDestroy()
        generation++
        releasePlayer()
    }
}
