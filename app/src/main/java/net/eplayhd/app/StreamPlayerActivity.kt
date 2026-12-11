package net.eplayhd.app

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Rational
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Native stream player (v1.0.7 direct-only playback, v1.0.9
 * Sportzfy-style UI): plays a match / channel / event DIRECTLY
 * from the origin URL in ExoPlayer — no video bytes ever pass
 * through eplayhd.net. Header values (Referer / Origin /
 * User-Agent) come automatically from the feed's 'direct' field
 * for that server row; rows with cookies or DRM material have no
 * direct field and fall back to the website player (WebView).
 *
 * UI (v1.0.9): every control is OVERLAID on the video — server
 * chips with a checkmark on the selected server, a top-right icon
 * row (reload, lock, PiP, aspect ratio, quality settings,
 * fullscreen), centre rewind / play-pause / forward, a share
 * button, and bottom progress + time + mute. In fullscreen the
 * SAME overlay stays available over the fullscreen video, and the
 * aspect ratio cycles fit / fill / zoom.
 *
 * In portrait, match taps show the match info (header, servers,
 * football tabs / cricket scorecard, points table) BELOW the
 * video, like the website; in fullscreen / landscape only the
 * player shows. Playback itself is unchanged.
 * Server chips switch servers without leaving. On a player error
 * the next attempt is tried, then the next server, then a clean
 * error state with Retry (controls hidden). Resolution and
 * rebuffering are watchdog-bounded, so a dead source can never
 * spin the "Loading…" spinner forever. When no server yields a
 * playable native attempt, the first server's page loads in an
 * in-place WebView where the video sits (website-player parity);
 * chips switch pages, Back exits fullscreen video first. When no server can
 * play natively at all for a match, the website's empty state
 * (centered 📺 + one line, no buttons, no controls) shows in the
 * player area while the match info below still loads; a discreet
 * "Open in web view" link at the bottom of the detail content is
 * the fallback. Other kinds finish immediately with the WebView
 * fallback result so the tap degrades exactly to the old
 * behaviour. An old feed (no 'direct' field) therefore never
 * crashes and never plays a proxy URL — it falls back.
 *
 * Security (v1.0.9): feed and page fetches are refused while a
 * capture VPN / proxy / capture app is active (CaptureGuard), and
 * no stream URL is ever logged.
 */
@OptIn(UnstableApi::class)
class StreamPlayerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_KIND = "stream_kind"
        const val EXTRA_SLUG = "stream_slug"
        const val EXTRA_TITLE = "stream_title"
        const val EXTRA_WEB_URL = "web_url"
        const val EXTRA_FALLBACK = "fallback"

        /**
         * Optional preferred server id (below-player server
         * selector): when the server can play natively it is tried
         * first, then the feed order. Absent or blank means today's
         * behaviour unchanged.
         */
        const val EXTRA_SERVER_ID = "stream_server_id"

        fun newIntent(context: Context, kind: String, slug: String, title: String, webUrl: String): Intent =
            Intent(context, StreamPlayerActivity::class.java).apply {
                putExtra(EXTRA_KIND, kind)
                putExtra(EXTRA_SLUG, slug)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_WEB_URL, webUrl)
            }

        fun newIntentWithServer(
            context: Context,
            kind: String,
            slug: String,
            title: String,
            webUrl: String,
            serverId: String
        ): Intent =
            newIntent(context, kind, slug, title, webUrl).apply {
                putExtra(EXTRA_SERVER_ID, serverId)
            }
    }

    private lateinit var playerView: PlayerView
    private lateinit var playerContainer: FrameLayout
    private lateinit var controlsOverlay: View
    private lateinit var statusText: TextView
    private lateinit var loadingView: View
    private lateinit var loadingText: TextView
    private lateinit var errorView: View
    private lateinit var errorText: TextView
    private lateinit var emptyView: View
    private var streamWebView: WebView? = null
    private var webViewConfigured: Boolean = false

    /** In-place website-player fallback: the native cascade found
     * no playable attempt for any server, so the first server's
     * page URL loads in the WebView where the video sits. The
     * selector, info card and tabs below stay as-is. */
    private var webViewMode: Boolean = false
    private var webViewServerIndex: Int = -1
    private var webCustomView: View? = null
    private var webCustomViewCallback: WebChromeClient.CustomViewCallback? = null

    /** While the empty/error state shows in the player area, the
     * overlaid controls stay hidden: the state must never sit on
     * top of visible controls (the unprofessional overlap Sharif
     * reported). Cleared by hideError() when playback starts. */
    private var stateSuppressesControls = false
    private lateinit var chipsRow: LinearLayout
    private lateinit var playPauseButton: ImageButton
    private lateinit var unlockButton: ImageButton
    private lateinit var seekBar: SeekBar
    private lateinit var positionText: TextView
    private lateinit var durationText: TextView
    private lateinit var muteButton: ImageButton
    private lateinit var detailContainer: FrameLayout
    private var detailSection: MatchDetailSection? = null
    private var inPip: Boolean = false

    // Whole-app TV Mode: the detail section (MatchDetailSection) is
    // untouched by this build, so its text is scaled from here. The
    // section rebuilds its views on every data refresh, so a
    // coalesced global-layout hook re-applies the scale whenever
    // the detail tree changes. Playback code is not touched.
    private var detailTvScaleHookAdded: Boolean = false
    private var detailTvScalePending: Boolean = false
    private var detailTvLayoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null

    private var player: ExoPlayer? = null
    private var kind: String = "match"
    private var slug: String = ""
    private var webUrl: String = ""
    private var streamTitle: String = "Live Stream"
    private var preferredServerId: String = ""

    private var servers: List<FeedServerInfo> = emptyList()
    private var serversLoaded: Boolean = false
    private var activeServerId: String = ""
    private var currentServerIndex: Int = -1
    private var currentAttempts: List<PlaybackAttempt> = emptyList()
    private var currentAttemptIndex: Int = 0
    private var generation: Int = 0
    private var isFullscreen: Boolean = false
    private var locked: Boolean = false
    private var muted: Boolean = false
    private var pausedFromBackground: Boolean = false
    private var aspectIndex: Int = 0
    private val aspectModes = listOf(
        "Fit" to AspectRatioFrameLayout.RESIZE_MODE_FIT,
        "Fill" to AspectRatioFrameLayout.RESIZE_MODE_FILL,
        "Zoom" to AspectRatioFrameLayout.RESIZE_MODE_ZOOM
    )
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Interval for the mid-playback capture re-check. */
    private val captureRecheckMs = 10_000L

    private val hideControlsRunnable = Runnable {
        if (!locked && player?.isPlaying == true) hideControls()
    }

    private val progressRunnable = object : Runnable {
        override fun run() {
            updateProgress()
            mainHandler.postDelayed(this, 500)
        }
    }

    // First-load stall guard: an attempt that never reaches READY must
    // advance instead of spinning at "Buffering…" forever. The flag is
    // reset in playAttempt() and set when STATE_READY fires; the
    // generation snapshot ignores a watchdog left over from an
    // attempt that was already replaced.
    private var attemptReachedReady: Boolean = false
    private var watchdogGeneration: Int = -1

    // Mid-playback resilience (v1.2.5): a single transient error must
    // not kill a playing stream. Same-attempt retries are capped at
    // 2 and reset when playback reaches READY; behind-live-window
    // recoveries are capped at 3 per attempt. Both counters reset in
    // playAttempt(); the retry counter also resets on STATE_READY.
    private var consecutiveErrorRetries: Int = 0
    private var liveWindowRecoveries: Int = 0
    private var pendingErrorRetryGeneration: Int = -1

    // Resolution stall guard: resolving a page (JSON + HTML fetches)
    // has no watchdog of its own, so a hung resolution left the
    // "Loading <server>…" spinner up forever. Armed when the
    // resolution thread starts, disarmed by its callback; firing
    // invalidates the late callback (generation bump) and moves
    // the cascade on. The server-list fetch has the same guard.
    private var awaitingResolution: Boolean = false
    private var resolutionGeneration: Int = -1
    private var resolutionSequence: Int = -1
    private var resolutionWatchdogSequence: Int = -1
    private var awaitingServersFetch: Boolean = false
    private var serversFetchGeneration: Int = -1
    private var serversFetchWatchdogGen: Int = -1

    // Set when the cascade ran past the last server with nothing
    // playable: Retry then restarts from the first native-capable
    // server instead of retrying only the last one.
    private var cascadeExhausted: Boolean = false

    // Rebuffer stall guard: after READY, a dead source can sit in
    // BUFFERING forever with no error. Armed on every BUFFERING
    // transition after READY with the current position snapshotted;
    // firing advances only when the position has not moved at all
    // (a stream making progress re-arms instead of advancing).
    private var rebufferPosition: Long = -1L
    private var rebufferGeneration: Int = -1

    private val errorRetryRunnable = Runnable {
        if (pendingErrorRetryGeneration == generation && !isFinishing && !isDestroyed) {
            pendingErrorRetryGeneration = -1
            val attempt = currentAttempts.getOrNull(currentAttemptIndex)
            if (attempt != null) playAttempt(attempt)
        }
    }

    private val bufferingWatchdogRunnable = Runnable {
        if (watchdogGeneration == generation && !attemptReachedReady && player != null) {
            Log.w("EPlayHD", "buffering watchdog: attempt never reached READY")
            advanceAfterError()
        }
    }

    private val resolutionWatchdogRunnable = Runnable {
        // The sequence check keeps a stale queued firing from
        // ending a NEWER resolution early (a later arm replaced
        // the sequence this runnable was posted with).
        if (awaitingResolution && resolutionWatchdogSequence == resolutionSequence &&
            resolutionGeneration == generation && !isFinishing && !isDestroyed
        ) {
            awaitingResolution = false
            Log.w("EPlayHD", "resolution watchdog: page resolution stalled")
            // Invalidate the late callback, then move on exactly as
            // if resolution had returned nothing for this server.
            generation++
            advanceToNextServer()
        }
    }

    private val serversFetchWatchdogRunnable = Runnable {
        if (awaitingServersFetch && serversFetchWatchdogGen == serversFetchGeneration &&
            !isFinishing && !isDestroyed
        ) {
            awaitingServersFetch = false
            serversFetchGeneration++
            showLoadingGone()
            showError(
                "Could not load servers. Check your connection and try again.",
                showRetry = true
            )
            statusText.text = "Servers unavailable"
        }
    }

    private val rebufferWatchdogRunnable = object : Runnable {
        override fun run() {
            val p = player ?: return
            if (rebufferGeneration != generation || isFinishing || isDestroyed) return
            if (p.playbackState != Player.STATE_BUFFERING) return
            if (p.currentPosition != rebufferPosition) {
                // Progress since arming: still alive, just slow.
                // Re-arm with the new position instead of
                // abandoning it.
                rebufferPosition = p.currentPosition
                mainHandler.postDelayed(this, 30_000)
                return
            }
            Log.w("EPlayHD", "rebuffer watchdog: no progress while buffering")
            advanceAfterError()
        }
    }

    // Anti-capture: re-check while playing. A capture VPN enabled
    // mid-stream stops playback instead of handing segment URLs
    // to the interceptor. Started in playAttempt(), cancelled in
    // releasePlayer().
    private val captureRecheckRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            if (player == null) return
            if (CaptureGuard.isCaptureActiveFresh(this@StreamPlayerActivity)) {
                releasePlayer()
                showLoadingGone()
                showError(CaptureGuard.BLOCK_MESSAGE, showRetry = true)
                statusText.text = "Blocked: capture tools active"
            } else {
                mainHandler.postDelayed(this, captureRecheckMs)
            }
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            // Never log the error detail: it can embed a stream URL.
            Log.w("EPlayHD", "stream player error")
            mainHandler.removeCallbacks(bufferingWatchdogRunnable)
            mainHandler.removeCallbacks(rebufferWatchdogRunnable)
            // Behind-live-window: the live edge moved past the
            // buffered position (common on a long-lived HLS
            // stream). Recover in place at the live edge instead
            // of abandoning the server; capped per attempt.
            if (isBehindLiveWindow(error) && liveWindowRecoveries < 3) {
                liveWindowRecoveries++
                player?.seekToDefaultPosition()
                player?.prepare()
                player?.playWhenReady = true
                return
            }
            // Any other error: retry the SAME attempt twice, after
            // a short delay, before giving up on this server. A
            // single transient error must not kill playback.
            // playAttempt() re-arms the watchdog for the retry.
            if (consecutiveErrorRetries < 2) {
                consecutiveErrorRetries++
                pendingErrorRetryGeneration = generation
                mainHandler.postDelayed(errorRetryRunnable, 1_000)
                return
            }
            advanceAfterError()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            updatePlayPauseIcon()
            if (isPlaying) scheduleHideControls() else mainHandler.removeCallbacks(hideControlsRunnable)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_READY -> {
                    attemptReachedReady = true
                    consecutiveErrorRetries = 0
                    mainHandler.removeCallbacks(bufferingWatchdogRunnable)
                    mainHandler.removeCallbacks(rebufferWatchdogRunnable)
                    hideLoading()
                    hideError()
                    val name = currentServerName()
                    statusText.text = if (name.isNotBlank()) "Playing via $name • Direct" else "Playing • Direct"
                    updatePlayPauseIcon()
                }
                Player.STATE_BUFFERING -> {
                    hideError()
                    showLoading("Buffering…")
                    // A stream that reached READY and then stalls
                    // with no progress must advance, not spin: arm
                    // the rebuffer guard with the position now.
                    if (attemptReachedReady && player != null) {
                        rebufferPosition = player!!.currentPosition
                        rebufferGeneration = generation
                        mainHandler.removeCallbacks(rebufferWatchdogRunnable)
                        mainHandler.postDelayed(rebufferWatchdogRunnable, 30_000)
                    }
                }
                Player.STATE_ENDED -> advanceAfterError()
                else -> Unit
            }
        }
    }

    /** True when [error] (or any cause in its chain) reports the
     * player behind the live window. The cause is matched by class
     * name so no extra Media3 import is needed. */
    private fun isBehindLiveWindow(error: PlaybackException): Boolean {
        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) return true
        var cause: Throwable? = error.cause
        while (cause != null) {
            if (cause.javaClass.name.endsWith("BehindLiveWindowException")) return true
            cause = cause.cause
        }
        return false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_stream_player)

        kind = intent.getStringExtra(EXTRA_KIND).orEmpty().ifBlank { "match" }
        slug = intent.getStringExtra(EXTRA_SLUG).orEmpty()
        webUrl = intent.getStringExtra(EXTRA_WEB_URL).orEmpty()
        streamTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Live Stream" }
        preferredServerId = intent.getStringExtra(EXTRA_SERVER_ID).orEmpty()

        playerView = findViewById(R.id.streamPlayerView)
        streamWebView = findViewById(R.id.streamWebView)
        playerView.useController = false
        // Aspect Fit is the default: set explicitly (the layout
        // also declares resize_mode="fit" and aspectModes[0] is
        // Fit) so the default cannot drift.
        playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        aspectIndex = 0
        playerContainer = findViewById(R.id.streamPlayerContainer)
        controlsOverlay = findViewById(R.id.streamControlsOverlay)
        statusText = findViewById(R.id.streamStatusText)
        loadingView = findViewById(R.id.streamLoadingView)
        loadingText = findViewById(R.id.streamLoadingText)
        errorView = findViewById(R.id.streamErrorView)
        errorText = findViewById(R.id.streamErrorText)
        emptyView = findViewById(R.id.streamEmptyView)
        chipsRow = findViewById(R.id.streamServerChips)
        playPauseButton = findViewById(R.id.streamPlayPauseButton)
        unlockButton = findViewById(R.id.streamUnlockButton)
        seekBar = findViewById(R.id.streamSeekBar)
        positionText = findViewById(R.id.streamPositionText)
        durationText = findViewById(R.id.streamDurationText)
        muteButton = findViewById(R.id.streamMuteButton)
        detailContainer = findViewById(R.id.streamDetailContainer)

        findViewById<TextView>(R.id.streamTitleText).text = streamTitle
        styleIconButton(findViewById(R.id.streamBackButton))
        styleIconButton(findViewById(R.id.streamReloadButton))
        styleIconButton(findViewById(R.id.streamLockButton))
        styleIconButton(findViewById(R.id.streamPipButton))
        styleIconButton(findViewById(R.id.streamAspectButton))
        styleIconButton(findViewById(R.id.streamSettingsButton))
        styleIconButton(findViewById(R.id.streamFullscreenButton))
        styleIconButton(findViewById(R.id.streamShareButton))
        styleIconButton(findViewById(R.id.streamRewindButton))
        styleIconButton(playPauseButton)
        styleIconButton(findViewById(R.id.streamForwardButton))
        styleIconButton(muteButton)
        styleIconButton(unlockButton)

        findViewById<ImageButton>(R.id.streamBackButton).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.streamReloadButton).setOnClickListener { reloadCurrent() }
        findViewById<ImageButton>(R.id.streamLockButton).setOnClickListener { setLocked(true) }
        unlockButton.setOnClickListener { setLocked(false) }
        findViewById<ImageButton>(R.id.streamPipButton).setOnClickListener { enterPip() }
        findViewById<ImageButton>(R.id.streamAspectButton).setOnClickListener { cycleAspect() }
        findViewById<ImageButton>(R.id.streamSettingsButton).setOnClickListener { showQualityDialog() }
        findViewById<ImageButton>(R.id.streamFullscreenButton).setOnClickListener {
            setFullscreen(!isFullscreen)
        }
        findViewById<ImageButton>(R.id.streamShareButton).setOnClickListener { shareStream() }
        findViewById<ImageButton>(R.id.streamRewindButton).setOnClickListener { seekBy(-10_000L) }
        findViewById<ImageButton>(R.id.streamForwardButton).setOnClickListener { seekBy(10_000L) }
        playPauseButton.setOnClickListener { togglePlayPause() }
        muteButton.setOnClickListener { toggleMute() }

        // Tap the video to show controls; tap empty overlay space to hide them.
        playerView.setOnClickListener { if (!locked) showControls() }
        controlsOverlay.setOnClickListener { hideControls() }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) = Unit
            override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar) {
                val p = player ?: return
                if (p.duration > 0) p.seekTo(seekBar.progress.toLong())
            }
        })

        findViewById<Button>(R.id.streamRetryButton).setOnClickListener { reloadCurrent() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Fullscreen web video exits first, then player
                // fullscreen, then the screen itself.
                if (webCustomView != null) {
                    hideWebCustomView()
                } else if (isFullscreen) {
                    setFullscreen(false)
                } else {
                    finish()
                }
            }
        })

        resizePlayer()
        updateOverlayServerVisibility()
        mainHandler.post(progressRunnable)
        if (slug.isBlank()) {
            finishWithFallback()
            return
        }
        showLoading("Loading…")
        statusText.text = "Finding servers…"
        fetchServers()
        setupDetailSection()
    }

    // ---- match info below the video (match kind, portrait) ----

    /** Match info below the video (match kind only). The section
     * fetches match.php / poll.php itself through the same guarded
     * path as the home feed; the player and the info load
     * independently, so an upcoming match with no servers still
     * shows its header, countdown and tabs below the player area.
     * Rotation never refetches: the section instance (and its
     * data) survives configuration changes. */
    private fun setupDetailSection() {
        if (kind != "match") return
        val sectionView = layoutInflater.inflate(R.layout.view_player_detail, detailContainer, false)
        detailContainer.addView(sectionView)
        val section = MatchDetailSection(this, sectionView, object : MatchDetailSection.Callbacks {
            override fun onServerSelected(serverId: String) = switchServerById(serverId)
            override fun onOpenInWebView(url: String) = finishWithFallbackUrl(url)
            override fun onClose() = finish()
        })
        detailSection = section
        section.start(slug, webUrl)
        applyDetailTvScaling()
        updateDetailVisibility()
    }

    /**
     * TV Mode detail scaling (non-playback UI only). The detail
     * section rebuilds its views on data refreshes, so besides the
     * immediate pass, a coalesced layout hook re-scales the tree
     * whenever it changes. No-op while TV Mode is off: the listener
     * is never added and no size is touched.
     */
    private fun applyDetailTvScaling() {
        if (!TvMode.isEnabled(this)) return
        TvMode.scaleTextSizes(detailContainer)
        findViewById<TextView>(R.id.streamTitleText)?.let { TvMode.scaleTextSizes(it) }
        if (detailTvScaleHookAdded) return
        detailTvScaleHookAdded = true
        val listener = ViewTreeObserver.OnGlobalLayoutListener {
            if (detailTvScalePending) return@OnGlobalLayoutListener
            detailTvScalePending = true
            detailContainer.post {
                detailTvScalePending = false
                if (!isFinishing && !isDestroyed) TvMode.scaleTextSizes(detailContainer)
            }
        }
        detailTvLayoutListener = listener
        detailContainer.viewTreeObserver.addOnGlobalLayoutListener(listener)
    }

    /** The info section shows only for matches, in portrait, while
     * not fullscreen and not in picture-in-picture. */
    private fun updateDetailVisibility() {
        val show = kind == "match" && detailSection != null && !isFullscreen && !inPip &&
            resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE
        detailContainer.visibility = if (show) View.VISIBLE else View.GONE
    }

    /** The on-video server name (chip row + status text) shows only
     * in landscape or fullscreen. In portrait the below-player
     * SELECT FEED card carries the server choice, so the name must
     * not sit on the video. This sets only the two views' own
     * visibility; the overlay container's show/hide semantics and
     * the detail-section visibility are untouched. */
    private fun updateOverlayServerVisibility() {
        val visible = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE ||
            isFullscreen
        chipsRow.visibility = if (visible) View.VISIBLE else View.GONE
        statusText.visibility = if (visible) View.VISIBLE else View.GONE
    }

    /** Below-player server chip tap: switch playback to that server
     * when it can play natively, mirroring the overlay chips (the
     * preferred-first ordering in onServersLoaded is unchanged for
     * the initial launch). A server that needs the website player
     * is left alone with a toast. */
    private fun switchServerById(serverId: String) {
        val index = servers.indexOfFirst { it.id == serverId }
        if (index < 0) return
        // In website-player mode a below-player chip with a page URL
        // loads that page in the same WebView.
        if (webViewMode && pageUrlFor(servers[index]) != null) {
            enterWebViewMode(index)
            return
        }
        if (!StreamResolver.isNativeCapable(servers[index])) {
            Toast.makeText(this, "“${servers[index].name}” needs the website player.", Toast.LENGTH_SHORT).show()
            return
        }
        switchServer(index)
    }

    /** Finish with the WebView fallback result for [url] (points
     * table jump / default-iframe chip from the info section). */
    private fun finishWithFallbackUrl(url: String) {
        val result = Intent().apply {
            putExtra(EXTRA_FALLBACK, true)
            putExtra(EXTRA_WEB_URL, url)
        }
        setResult(RESULT_OK, result)
        finish()
    }

    // ---- overlaid controls ----

    /** Translucent dark circle behind every overlaid icon button. */
    private fun styleIconButton(button: ImageButton) {
        button.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#80000000"))
        }
        button.setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
    }

    private fun showControls() {
        if (locked || stateSuppressesControls) return
        controlsOverlay.visibility = View.VISIBLE
        updateOverlayServerVisibility()
        scheduleHideControls()
    }

    private fun hideControls() {
        controlsOverlay.visibility = View.GONE
        mainHandler.removeCallbacks(hideControlsRunnable)
    }

    private fun scheduleHideControls() {
        mainHandler.removeCallbacks(hideControlsRunnable)
        mainHandler.postDelayed(hideControlsRunnable, 3000)
    }

    private fun setLocked(value: Boolean) {
        locked = value
        if (value) {
            hideControls()
            unlockButton.visibility = View.VISIBLE
        } else {
            unlockButton.visibility = View.GONE
            showControls()
        }
    }

    private fun togglePlayPause() {
        val p = player ?: return
        if (p.isPlaying) p.pause() else p.play()
        updatePlayPauseIcon()
        scheduleHideControls()
    }

    private fun updatePlayPauseIcon() {
        playPauseButton.setImageResource(
            if (player?.isPlaying == true) android.R.drawable.ic_media_pause
            else android.R.drawable.ic_media_play
        )
    }

    private fun seekBy(deltaMs: Long) {
        val p = player ?: return
        val target = (p.currentPosition + deltaMs).coerceAtLeast(0L)
        if (p.duration > 0) p.seekTo(target.coerceAtMost(p.duration)) else p.seekTo(target)
        scheduleHideControls()
    }

    private fun toggleMute() {
        val p = player ?: return
        muted = !muted
        p.volume = if (muted) 0f else 1f
        muteButton.setImageResource(if (muted) R.drawable.ic_mute else R.drawable.ic_volume)
        scheduleHideControls()
    }

    private fun cycleAspect() {
        aspectIndex = (aspectIndex + 1) % aspectModes.size
        val (label, mode) = aspectModes[aspectIndex]
        playerView.resizeMode = mode
        Toast.makeText(this, "Aspect: $label", Toast.LENGTH_SHORT).show()
        scheduleHideControls()
    }

    private fun enterPip() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || player == null) return
        try {
            enterPictureInPictureMode(
                PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(16, 9))
                    .build()
            )
        } catch (_: Exception) {
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        updateDetailVisibility()
        if (isInPictureInPictureMode) {
            hideControls()
            unlockButton.visibility = View.GONE
        } else if (!locked) {
            showControls()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Fullscreen video the user walks away from shrinks into
        // picture-in-picture instead of stopping (Floating Player).
        if (isFullscreen && player?.isPlaying == true) enterPip()
    }

    private fun shareStream() {
        val text = if (webUrl.isNotBlank()) "$streamTitle — $webUrl" else streamTitle
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, "Share"))
        scheduleHideControls()
    }

    /** Quality picker: Auto + the heights the current stream offers. */
    private fun showQualityDialog() {
        val p = player ?: return
        val heights = sortedSetOf<Int>()
        for (group in p.currentTracks.groups) {
            if (group.type != C.TRACK_TYPE_VIDEO) continue
            val trackGroup = group.mediaTrackGroup
            for (i in 0 until trackGroup.length) {
                val h = trackGroup.getFormat(i).height
                if (h > 0) heights.add(h)
            }
        }
        val labels = ArrayList<String>()
        val values = ArrayList<Int>()
        labels.add("Auto")
        values.add(0)
        for (h in heights.sortedDescending()) {
            labels.add("${h}p")
            values.add(h)
        }
        AlertDialog.Builder(this)
            .setTitle("Quality")
            .setSingleChoiceItems(labels.toTypedArray(), 0) { dialog, which ->
                val h = values[which]
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setMaxVideoSize(Int.MAX_VALUE, if (h == 0) Int.MAX_VALUE else h)
                    .build()
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
        scheduleHideControls()
    }

    private fun updateProgress() {
        val p = player ?: run {
            positionText.text = formatTime(0)
            durationText.text = "LIVE"
            return
        }
        positionText.text = formatTime(p.currentPosition)
        val duration = p.duration
        if (duration > 0) {
            durationText.text = formatTime(duration)
            seekBar.isEnabled = true
            seekBar.max = duration.toInt()
            seekBar.progress = p.currentPosition.toInt().coerceIn(0, duration.toInt())
        } else {
            durationText.text = "LIVE"
            seekBar.isEnabled = false
            seekBar.max = 100
            seekBar.progress = p.bufferedPercentage
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSeconds = (ms / 1000).coerceAtLeast(0)
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%02d:%02d".format(minutes, seconds)
        }
    }

    private fun reloadCurrent() {
        // In website-player mode Retry reloads the page (re-gated);
        // after a fully exhausted cascade it restarts from the
        // first native-capable server instead of retrying only the
        // last one. With no current server (nothing playable yet)
        // Retry refetches the server list instead of doing nothing.
        if (webViewMode) {
            val index = webViewServerIndex
            if (servers.getOrNull(index)?.let { pageUrlFor(it) } != null) {
                enterWebViewMode(index)
            } else {
                fetchServers()
            }
        } else if (cascadeExhausted) {
            val first = servers.indexOfFirst { StreamResolver.isNativeCapable(it) }
            if (first >= 0) {
                cascadeExhausted = false
                switchServer(first)
            } else {
                fetchServers()
            }
        } else if (!serversLoaded || currentServerIndex < 0) {
            fetchServers()
        } else {
            switchServer(currentServerIndex)
        }
        scheduleHideControls()
    }

    // ---- feed fetch (same null-safe org.json style as HomeFeed) ----

    private fun fetchServers() {
        showLoading("Loading…")
        hideError()
        statusText.text = "Finding servers…"
        val fetchKind = kind
        val fetchSlug = slug
        // Bound the fetch: a hung thread must end in the error +
        // Retry state, never a permanent "Loading…".
        serversFetchGeneration++
        val fetchGen = serversFetchGeneration
        serversFetchWatchdogGen = fetchGen
        awaitingServersFetch = true
        mainHandler.postDelayed(serversFetchWatchdogRunnable, 25_000)
        Thread {
            val result = runCatching { fetchServersSync(fetchKind, fetchSlug) }
            mainHandler.post {
                if (fetchGen != serversFetchGeneration || isFinishing || isDestroyed) return@post
                awaitingServersFetch = false
                mainHandler.removeCallbacks(serversFetchWatchdogRunnable)
                result.onSuccess { (list, activeId) ->
                    servers = list
                    activeServerId = activeId
                    serversLoaded = true
                    onServersLoaded()
                }.onFailure { ex ->
                    showLoadingGone()
                    if (ex is CaptureBlockedException) {
                        showError(CaptureGuard.BLOCK_MESSAGE, showRetry = true)
                        statusText.text = "Blocked: capture tools active"
                    } else {
                        showError(
                            "Could not load servers. Check your connection and try again.",
                            showRetry = true
                        )
                        statusText.text = "Servers unavailable"
                    }
                }
            }
        }.start()
    }

    private fun fetchServersSync(fetchKind: String, fetchSlug: String): Pair<List<FeedServerInfo>, String> {
        // Capture tools must never see the feed request.
        CaptureGuard.check(this)
        val encoded = URLEncoder.encode(fetchSlug, "UTF-8")
        val url = URL(ServerConfig.resolveFeedUrl(this) + "match-servers.php?kind=" + fetchKind + "&slug=" + encoded)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12_000
            readTimeout = 12_000
        }
        try {
            if (conn.responseCode !in 200..299) throw IllegalStateException("Feed HTTP ${conn.responseCode}")
            // Pinned host: refuse the feed on a chain mismatch.
            if (!Pinning.verify(conn)) throw IllegalStateException("Feed unavailable")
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
        // Preferred server first (match detail chip choice) when it
        // can play natively; then the active server; otherwise the
        // first native-capable server in the returned order.
        var startIndex = -1
        if (preferredServerId.isNotBlank()) {
            startIndex = servers.indexOfFirst {
                it.id == preferredServerId && StreamResolver.isNativeCapable(it)
            }
        }
        if (startIndex < 0) {
            startIndex = servers.indexOfFirst {
                it.id == activeServerId && StreamResolver.isNativeCapable(it)
            }
        }
        if (startIndex < 0) startIndex = servers.indexOfFirst { StreamResolver.isNativeCapable(it) }
        if (startIndex < 0) {
            // Nothing can play natively (cookie/DRM rows, invalid
            // rows, or an old feed). For matches with a server page
            // URL, the in-place website player plays it; without
            // one, stay on the player page: the website's clean
            // empty state shows in the player area (centered 📺 +
            // one line, no buttons, no controls) and the match info
            // below still loads. The discreet "Open in web view"
            // link sits at the bottom of the detail content. Other
            // kinds degrade to the website player immediately, as
            // before.
            if (kind == "match" && detailSection != null) {
                val pageIndex = firstPageServerIndex()
                if (pageIndex >= 0) {
                    enterWebViewMode(pageIndex)
                } else {
                    showEmptyState()
                }
                return
            }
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
            val server = servers.getOrNull(i) ?: continue
            val selected = i == currentServerIndex
            chip.text = if (selected) "✓ ${server.name}" else server.name
            chip.setTextColor(
                Color.parseColor(if (selected) "#22D3EE" else "#F1F5F9")
            )
            chip.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f * resources.displayMetrics.density
                setColor(Color.parseColor(if (selected) "#CC1C2530" else "#991C2530"))
                if (selected) {
                    setStroke(dp(2), Color.parseColor("#22D3EE"))
                } else {
                    setStroke(1, Color.parseColor("#26303D"))
                }
            }
        }
        val currentId = servers.getOrNull(currentServerIndex)?.id.orEmpty()
        if (currentId.isNotBlank()) detailSection?.onPlayerServerChanged(currentId)
        updateOverlayServerVisibility()
    }

    private fun switchServer(index: Int) {
        if (index < 0 || index >= servers.size) return
        // In website-player mode a chip with a page URL loads that
        // page in the same WebView; a direct-only chip leaves the
        // WebView and plays natively.
        if (webViewMode) {
            if (pageUrlFor(servers[index]) != null) {
                enterWebViewMode(index)
                return
            }
            exitWebViewMode()
        }
        cascadeExhausted = false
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
        // Bound the resolution: a hung thread must advance the
        // cascade, never leave "Loading <server>…" up forever.
        resolutionSequence++
        resolutionWatchdogSequence = resolutionSequence
        resolutionGeneration = gen
        awaitingResolution = true
        mainHandler.postDelayed(resolutionWatchdogRunnable, 25_000)
        Thread {
            val attempts = runCatching { resolvePageAttempts(server, pageUrl) }.getOrDefault(emptyList())
            mainHandler.post {
                if (gen != generation || isFinishing || isDestroyed) return@post
                awaitingResolution = false
                mainHandler.removeCallbacks(resolutionWatchdogRunnable)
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
     * Fetches the iframe page DIRECTLY (never through any proxy) and
     * builds direct attempts. Runs off the main thread; callers post
     * results back themselves.
     *
     * Cricfoots-family pages resolve from the page's own JSON data
     * FIRST (the page's player loads the real stream from
     * /api.php?action=matches; the raw HTML carries no playable
     * URL). Foot/bokul pages resolve the same way from their own
     * flat /match.json. Any JSON failure falls through to the
     * existing HTML extraction unchanged; other hosts use HTML
     * extraction only.
     */
    private fun resolvePageAttempts(server: FeedServerInfo, pageUrl: String): List<PlaybackAttempt> {
        val jsonAttempts = resolveJsonAttempts(pageUrl)
        if (jsonAttempts.isNotEmpty()) return jsonAttempts
        val html = fetchPageText(pageUrl, server.direct!!)
        if (html.isBlank()) return emptyList()
        val urls = StreamResolver.extractStreamUrls(html)
        if (urls.isEmpty()) return emptyList()
        return StreamResolver.attemptsForExtracted(server, pageUrl, urls)
    }

    /**
     * JSON-data resolution for cricfoots.com stream pages: fetch the
     * page's own matches JSON, find the match + server by the
     * page's own slug rules, and build ONE direct attempt from the
     * matched server's streamUrl + whitelisted headers. Foot/bokul
     * pages take the flat-JSON path instead (see
     * resolveFlatJsonAttempts). Returns empty on every failure
     * (unsupported host, fetch/parse failure, no match/server,
     * cookie-carrying server, unplayable entry) so the caller
     * always falls back to HTML extraction. Never throws. Cookie
     * values are never read; ClearKey key values are read ONLY
     * into the in-memory DRM path (never logged, never stored).
     */
    private fun resolveJsonAttempts(pageUrl: String): List<PlaybackAttempt> {
        val flatApiUrl = StreamResolver.flatMatchJsonUrl(pageUrl)
        if (flatApiUrl != null) return resolveFlatJsonAttempts(pageUrl, flatApiUrl)
        val apiUrl = StreamResolver.cricfootsJsonUrl(pageUrl) ?: return emptyList()
        val (matchSlug, serverSlug) = StreamResolver.matchAndServerSlugs(pageUrl) ?: return emptyList()
        return try {
            val text = fetchJsonText(apiUrl)
            if (text.isBlank()) return emptyList()
            val matches = JSONObject(text).optJSONArray("matches") ?: return emptyList()
            var matched: JSONObject? = null
            for (i in 0 until matches.length()) {
                val m = matches.optJSONObject(i) ?: continue
                val derived = StreamResolver.matchSlugFor(
                    m.optString("homeTeam", ""),
                    m.optString("awayTeam", "")
                )
                if (derived == matchSlug) {
                    matched = m
                    break
                }
            }
            val matchObj = matched ?: return emptyList()
            val servers = matchObj.optJSONArray("servers") ?: return emptyList()
            // Slug map exactly like the page's getServerSlugs: order
            // preserved, first use keeps the base slug, later
            // duplicates get "-2", "-3", ...; keyed by id (fallback _id).
            val usedSlugs = LinkedHashSet<String>()
            val slugById = LinkedHashMap<String, String>()
            for (i in 0 until servers.length()) {
                val s = servers.optJSONObject(i) ?: continue
                val id = s.optString("id", "").ifEmpty { s.optString("_id", "") }
                slugById[id] = StreamResolver.uniqueServerSlug(
                    StreamResolver.serverBaseSlug(s.optString("name", ""), s.optString("title", "")),
                    usedSlugs
                )
            }
            var target: JSONObject? = null
            for (i in 0 until servers.length()) {
                val s = servers.optJSONObject(i) ?: continue
                val id = s.optString("id", "").ifEmpty { s.optString("_id", "") }
                if (slugById[id] == serverSlug) {
                    target = s
                    break
                }
            }
            val targetObj = target ?: return emptyList()
            // COOKIE GUARD: cookie material skips the server
            // entirely (falls through to HTML extraction) — cookie
            // values are never ingested. ClearKey key material does
            // NOT skip: it is extracted in buildJsonAttempt and
            // used only by the in-memory DRM path.
            if (hasCookieMaterial(targetObj)) {
                Log.w("EPlayHD", "json server skipped: cookie material")
                return emptyList()
            }
            if (targetObj.optString("type", "").equals("iframe", ignoreCase = true)) return emptyList()
            val streamUrl = targetObj.optString("streamUrl", "").trim()
            if (streamUrl.isBlank()) return emptyList()
            val lower = streamUrl.lowercase()
            if (!lower.contains(".m3u8") && !lower.contains(".mpd")) return emptyList()
            val direct = DirectInfo(
                streamUrl,
                jsonHeaders(targetObj.optJSONObject("headers"))
            )
            buildJsonAttempt(pageUrl, targetObj, direct, streamUrl)
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * JSON-data resolution for foot.eplayhd.net / bok.eplayhd.net
     * player pages: fetch the host's flat /match.json, find the
     * entry by EXACT playerUrl equality first, then by the
     * (match, server) / (m, s) query-param pair, and build ONE
     * direct attempt from the entry's streamUrl + whitelisted
     * headers. Same guard as the cricfoots path: cookie material
     * skips the entry, and only .m3u8/.mpd streamUrls play
     * (page-typed streamUrls are skipped). Returns empty on every
     * failure so the caller falls back to HTML extraction. Never
     * throws. Cookie values are never read; ClearKey key values
     * are read ONLY into the in-memory DRM path (never logged,
     * never stored).
     */
    private fun resolveFlatJsonAttempts(pageUrl: String, apiUrl: String): List<PlaybackAttempt> {
        return try {
            val text = fetchJsonText(apiUrl)
            if (text.isBlank()) return emptyList()
            val matches = JSONObject(text).optJSONArray("matches") ?: return emptyList()
            // 1) Exact playerUrl equality with the feed page URL.
            var target: JSONObject? = null
            for (i in 0 until matches.length()) {
                val e = matches.optJSONObject(i) ?: continue
                if (e.optString("playerUrl", "").trim() == pageUrl.trim()) {
                    target = e
                    break
                }
            }
            // 2) Fallback: the entry playerUrl's query-param pair
            // must equal the page URL's pair (foot ?match= &
            // ?server=, bokul ?m= & ?s=).
            if (target == null) {
                val (matchKey, serverKey) = StreamResolver.flatMatchKeys(pageUrl) ?: return emptyList()
                val pageParams = StreamResolver.queryParamsOf(pageUrl)
                val wantMatch = pageParams[matchKey]?.takeIf { it.isNotEmpty() } ?: return emptyList()
                val wantServer = pageParams[serverKey]?.takeIf { it.isNotEmpty() } ?: return emptyList()
                for (i in 0 until matches.length()) {
                    val e = matches.optJSONObject(i) ?: continue
                    val entryParams = StreamResolver.queryParamsOf(e.optString("playerUrl", ""))
                    if (entryParams[matchKey] == wantMatch && entryParams[serverKey] == wantServer) {
                        target = e
                        break
                    }
                }
            }
            val targetObj = target ?: return emptyList()
            // COOKIE GUARD: same rule as the cricfoots path —
            // cookie material skips the entry entirely (falls
            // through to HTML extraction). Cookie values are never
            // read; ClearKey key material is extracted in
            // buildJsonAttempt for the in-memory DRM path.
            if (hasCookieMaterial(targetObj)) {
                Log.w("EPlayHD", "json server skipped: cookie material")
                return emptyList()
            }
            if (targetObj.optString("type", "").equals("iframe", ignoreCase = true)) return emptyList()
            val streamUrl = targetObj.optString("streamUrl", "").trim()
            if (streamUrl.isBlank()) return emptyList()
            val lower = streamUrl.lowercase()
            if (!lower.contains(".m3u8") && !lower.contains(".mpd")) return emptyList()
            val direct = DirectInfo(
                streamUrl,
                jsonHeaders(targetObj.optJSONObject("headers"))
            )
            buildJsonAttempt(pageUrl, targetObj, direct, streamUrl)
        } catch (_: Exception) {
            emptyList()
        }
    }


    /**
     * License URL for a metadata-only ClearKey entry, or null.
     * Callers must run hasCookieMaterial() first: this helper
     * only reads the drm TYPE marker, never key material. Null
     * means "not a ClearKey entry" — the attempt plays without
     * DRM, exactly as before.
     */
    private fun clearKeyLicense(pageUrl: String, serverObj: JSONObject): String? {
        val drm = serverObj.optJSONObject("drm") ?: return null
        val scheme = drm.optString("type", "").ifEmpty { drm.optString("scheme", "") }
        if (!scheme.equals("clearkey", ignoreCase = true)) return null
        return StreamResolver.drmLicenseUrlFor(pageUrl)
    }

    /**
     * ONE attempt from a guard-passed JSON entry. JSON-carried
     * ClearKey pairs win: when the entry holds usable key
     * material, the attempt carries it (memory-only) and no
     * network license call is needed. Without usable JSON keys,
     * the protected ClearKey license URL (+ memory-only token)
     * is attached for metadata-only entries, exactly as before.
     * Runs on the resolver background thread; the token fetch is
     * a short blocking call that fails closed to null.
     */
    private fun buildJsonAttempt(
        pageUrl: String,
        targetObj: JSONObject,
        direct: DirectInfo,
        streamUrl: String
    ): List<PlaybackAttempt> {
        val jsonKeys = extractJsonClearKeys(targetObj)
        val licenseUrl = if (jsonKeys.isEmpty()) clearKeyLicense(pageUrl, targetObj) else null
        val token = licenseUrl?.let { LicenseTokenProvider.token(this) }
        return listOf(
            PlaybackAttempt(
                url = streamUrl,
                headers = StreamResolver.headersFor(direct, pageUrl, streamUrl),
                mimeType = StreamResolver.mimeTypeFor(streamUrl),
                label = "JSON",
                drmLicenseUrl = licenseUrl,
                drmToken = token,
                jsonClearKeys = jsonKeys
            )
        )
    }

    /**
     * Whitelisted headers from a JSON server's headers object: ONLY
     * referer / origin / user_agent (case-insensitive, hyphen or
     * underscore). Every other key is ignored. Values must be
     * strings; anything else is dropped.
     */
    private fun jsonHeaders(headersObj: JSONObject?): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        if (headersObj == null) return out
        val keys = headersObj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = headersObj.opt(key)
            if (value is String && value.isNotBlank()) {
                when (key.lowercase().replace('-', '_')) {
                    "referer" -> out["referer"] = value
                    "origin" -> out["origin"] = value
                    "user_agent" -> out["user_agent"] = value
                }
            }
        }
        return out
    }

    /**
     * SECRET GUARD. True when a JSON server object carries protected
     * material: a non-empty drmKey, any cookie value (server field
     * or Cookie header), or a drm sub-object holding key /
     * license-secret values beyond bare metadata markers
     * (scheme / licenseUrl / type / key id). A metadata-only drm
     * object (e.g. {"type":"clearkey","keyId":"..."}) is NOT
     * protected: it names the scheme without carrying key
     * material, and the protected license route serves the keys.
     * Inspects key PRESENCE + non-emptiness only — values are
     * never read into a variable, stored, or logged.
     */
    /**
     * COOKIE GUARD. True only when the entry carries cookie
     * material — a cookie/cookies field, a Cookie header, or a
     * drm object holding an unrecognised non-blank field. Cookie
     * values are never ingested: a guarded entry skips the
     * server entirely. ClearKey key material (drmKey,
     * drm.clearKeys) does NOT guard: it is extracted separately
     * by extractJsonClearKeys for the in-memory DRM path. Any
     * other unrecognised drm field still guards (fail closed),
     * so unknown key shapes never reach playback.
     */
    private fun hasCookieMaterial(serverObj: JSONObject): Boolean {
        if (nonBlankJsonField(serverObj, "cookie") || nonBlankJsonField(serverObj, "cookies")) return true
        val headersObj = serverObj.optJSONObject("headers")
        if (headersObj != null) {
            val keys = headersObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key.lowercase() == "cookie" && nonBlankJsonField(headersObj, key)) return true
            }
        }
        if (serverObj.isNull("drm")) return false
        return when (val drm = serverObj.opt("drm")) {
            null -> false
            is JSONObject -> {
                var guarded = false
                val keys = drm.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val norm = key.lowercase().replace("_", "").replace("-", "")
                    // Metadata markers only: scheme/type name the DRM
                    // system, licenseUrl/keyId name where / which key
                    // — none of them carries key material. clearKeys
                    // is the JSON-carried ClearKey key map: it does
                    // not guard (see extractJsonClearKeys).
                    if (norm == "scheme" || norm == "licenseurl" || norm == "type" ||
                        norm == "keyid" || norm == "kid" || norm == "clearkeys"
                    ) continue
                    if (nonBlankJsonField(drm, key)) {
                        guarded = true
                        break
                    }
                }
                guarded
            }
            is Boolean -> drm
            is String -> drm.isNotBlank() &&
                drm.lowercase() !in setOf("widevine", "playready", "fairplay", "clearkey")
            else -> true // Unexpected shape: fail closed.
        }
    }

    /**
     * ClearKey pairs carried by one JSON entry, validated
     * strictly: drm.clearKeys {kidHex: keyHex} and/or drmKey
     * '{"keyId":hex,"key":hex}'. A pair is usable only when
     * BOTH hex strings decode to exactly 16 bytes; malformed
     * pairs are skipped. Returns empty when the entry carries
     * no usable pair. Values are read ONLY into this in-memory
     * list for the DRM session — never logged, never persisted.
     */
    private fun extractJsonClearKeys(serverObj: JSONObject): List<JsonClearKey> {
        val pairs = LinkedHashMap<String, JsonClearKey>()
        val drm = serverObj.optJSONObject("drm")
        val clearKeys = drm?.optJSONObject("clearKeys")
        if (clearKeys != null) {
            val kids = clearKeys.keys()
            while (kids.hasNext()) {
                val kidHex = kids.next()
                val keyHex = clearKeys.opt(kidHex)
                if (keyHex is String) {
                    val kid = hexTo16Bytes(kidHex)
                    val key = hexTo16Bytes(keyHex)
                    if (kid != null && key != null) {
                        pairs[kidHex.lowercase()] = JsonClearKey(kid, key)
                    }
                }
            }
        }
        val drmKeyRaw = serverObj.opt("drmKey")
        if (drmKeyRaw is String && drmKeyRaw.isNotBlank()) {
            try {
                val parsed = JSONObject(drmKeyRaw)
                val kid = hexTo16Bytes(parsed.optString("keyId", ""))
                val key = hexTo16Bytes(parsed.optString("key", ""))
                if (kid != null && key != null) {
                    pairs[parsed.optString("keyId", "").lowercase()] = JsonClearKey(kid, key)
                }
            } catch (_: Exception) {
                // Malformed drmKey: no usable pair; the attempt
                // falls through to the license-URL path as before.
            }
        }
        return ArrayList(pairs.values)
    }

    /** Exactly 16 bytes from an even-length hex string, or null. */
    private fun hexTo16Bytes(hex: String): ByteArray? {
        val clean = hex.trim()
        if (clean.length != 32) return null
        if (!clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return try {
            val out = ByteArray(16)
            for (i in 0 until 16) {
                out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            out
        } catch (_: Exception) {
            null
        }
    }

    /** True when [key] exists with a non-blank value (string form). Presence-only check. */
    private fun nonBlankJsonField(obj: JSONObject, key: String): Boolean {
        if (obj.isNull(key)) return false
        return obj.opt(key)?.toString()?.isNotBlank() == true
    }

    private fun fetchPageText(pageUrl: String, direct: DirectInfo): String {
        // Refuse the page fetch while capture tools are active.
        if (CaptureGuard.isCaptureActive(this)) return ""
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
            if (!Pinning.verify(conn)) return ""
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

    /**
     * GETs a JSON endpoint directly (never through any proxy).
     * Mirrors fetchPageText (timeouts, desktop UA, size cap) with
     * Accept: application/json and no Referer. "" on every failure.
     */
    private fun fetchJsonText(apiUrl: String): String {
        // Refuse while capture tools are active, same as fetchPageText.
        if (CaptureGuard.isCaptureActive(this)) return ""
        val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12_000
            readTimeout = 12_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", StreamResolver.DESKTOP_USER_AGENT)
            setRequestProperty("Accept", "application/json")
        }
        try {
            if (conn.responseCode !in 200..299) return ""
            if (!Pinning.verify(conn)) return ""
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
        // Playback gate: a capture VPN / proxy / capture app must
        // never see a stream URL — including direct attempts that
        // skip page resolution entirely. Fail closed with the
        // existing clean error state; nothing is constructed.
        if (CaptureGuard.isCaptureActiveFresh(this)) {
            releasePlayer()
            showLoadingGone()
            showError(CaptureGuard.BLOCK_MESSAGE, showRetry = true)
            statusText.text = "Blocked: capture tools active"
            return
        }
        releasePlayer()
        showLoading("Trying server…")
        hideError()
        // First-load stall guard: re-arm the 30s buffering watchdog for
        // this attempt (any previous one was cancelled by releasePlayer()
        // above). A stall advances to the next attempt/server instead of
        // spinning at "Buffering…" forever.
        attemptReachedReady = false
        consecutiveErrorRetries = 0
        liveWindowRecoveries = 0
        watchdogGeneration = generation
        mainHandler.postDelayed(bufferingWatchdogRunnable, 30_000)
        val headers = attempt.headers.toMutableMap()
        val effectiveUa = headers["User-Agent"]?.takeIf { it.isNotBlank() }
            ?: StreamResolver.PLAYBACK_USER_AGENT
        val httpFactory: HttpDataSource.Factory =
            DefaultHttpDataSource.Factory().setUserAgent(effectiveUa)
                .setDefaultRequestProperties(headers)
        val mediaSourceFactory = DefaultMediaSourceFactory(this).setDataSourceFactory(httpFactory)
        val exoPlayer = when {
            attempt.jsonClearKeys.isNotEmpty() -> {
                // JSON-carried ClearKey: the pairs come from the
                // JSON entry itself (memory-only) and are answered
                // locally — no network license call, no token. Key
                // values go only into MediaDrm via the callback
                // and die with the player on releasePlayer().
                val drmManager = DefaultDrmSessionManager.Builder()
                    .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID) {
                        FrameworkMediaDrm.newInstance(C.CLEARKEY_UUID)
                    }
                    .build(JsonClearKeyCallback(attempt.jsonClearKeys))
                ExoPlayer.Builder(this).setMediaSourceFactory(
                    DefaultMediaSourceFactory(this)
                        .setDataSourceFactory(httpFactory)
                        .setDrmSessionManagerProvider { drmManager }
                ).build()
            }
            attempt.drmLicenseUrl != null -> {
                // Protected ClearKey: the license response goes
                // straight into MediaDrm; key values never enter app
                // code. The short-lived token travels only as a
                // key-request header, and only when one was issued.
                val drmCallback = HttpMediaDrmCallback(attempt.drmLicenseUrl, httpFactory)
                attempt.drmToken?.takeIf { it.isNotBlank() }?.let {
                    drmCallback.setKeyRequestProperty("X-License-Token", it)
                }
                val drmManager = DefaultDrmSessionManager.Builder()
                    .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID) {
                        FrameworkMediaDrm.newInstance(C.CLEARKEY_UUID)
                    }
                    .build(drmCallback)
                ExoPlayer.Builder(this).setMediaSourceFactory(
                    DefaultMediaSourceFactory(this)
                        .setDataSourceFactory(httpFactory)
                        .setDrmSessionManagerProvider { drmManager }
                ).build()
            }
            else -> {
                ExoPlayer.Builder(this).setMediaSourceFactory(mediaSourceFactory).build()
            }
        }
        // No explicit MIME type: let ExoPlayer infer from the URL, exactly
        // like PlayerActivity (Network Stream) does. The explicit
        // "application/x-mpegURL" path stalled at Buffering on a stream
        // that plays in NS Player and in PlayerActivity.
        if (attempt.jsonClearKeys.isNotEmpty()) {
            // No license URI: the local callback answers key
            // requests from the in-memory pairs; nothing is
            // fetched for the license.
            val drmConfig = MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID).build()
            exoPlayer.setMediaItem(
                MediaItem.Builder().setUri(attempt.url).setDrmConfiguration(drmConfig).build()
            )
        } else if (attempt.drmLicenseUrl != null) {
            val drmConfig = MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID)
                .setLicenseUri(attempt.drmLicenseUrl).build()
            exoPlayer.setMediaItem(
                MediaItem.Builder().setUri(attempt.url).setDrmConfiguration(drmConfig).build()
            )
        } else {
            exoPlayer.setMediaItem(MediaItem.fromUri(attempt.url))
        }
        exoPlayer.addListener(playerListener)
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
        playerView.player = exoPlayer
        player = exoPlayer
        updatePlayPauseIcon()
        // Mid-stream capture re-check: enabling a capture VPN
        // while playing must stop playback within seconds.
        mainHandler.postDelayed(captureRecheckRunnable, captureRecheckMs)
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
            // Nothing playable natively for any remaining server:
            // the website player (in-place WebView) is the parity
            // fallback when a server page URL exists; otherwise
            // the clean error + Retry state, never a spinner.
            val pageIndex = firstPageServerIndex()
            if (pageIndex >= 0) {
                enterWebViewMode(pageIndex)
            } else {
                cascadeExhausted = true
                showLoadingGone()
                showError(
                    "No server could play this stream. Try again.",
                    showRetry = true
                )
                statusText.text = "No playable server"
            }
        }
    }

    private fun currentServerName(): String =
        servers.getOrNull(currentServerIndex)?.name.orEmpty()

    private fun releasePlayer() {
        mainHandler.removeCallbacks(bufferingWatchdogRunnable)
        mainHandler.removeCallbacks(rebufferWatchdogRunnable)
        mainHandler.removeCallbacks(resolutionWatchdogRunnable)
        mainHandler.removeCallbacks(captureRecheckRunnable)
        mainHandler.removeCallbacks(errorRetryRunnable)
        pendingErrorRetryGeneration = -1
        player?.removeListener(playerListener)
        player?.release()
        player = null
        playerView.player = null
    }

    // ---- in-place website player (WebView fallback) ----

    /** Page URL for a server's website player, or null when the
     * server has no page to load (direct media URLs are never
     * loaded in the WebView). Only iframe-type servers carry a
     * page URL in the feed's 'direct' field. */
    private fun pageUrlFor(server: FeedServerInfo): String? {
        if (server.serverType == "m3u8") return null
        return server.direct?.url?.takeIf { it.isNotBlank() }
    }

    /** First server in feed order with a loadable page URL, or -1. */
    private fun firstPageServerIndex(): Int =
        servers.indexOfFirst { pageUrlFor(it) != null }

    private fun ensureStreamWebView() {
        val webView = streamWebView ?: return
        if (webViewConfigured) return
        webViewConfigured = true
        // Settings mirror MainActivity's website WebView exactly:
        // JavaScript + DOM storage for the JS/Shaka player pages,
        // autoplay without a tap, mixed content allowed as on the
        // site, and the app's UA suffix. No URL is ever logged.
        webView.setBackgroundColor(Color.BLACK)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = "$userAgentString ePlayHD-App/${packageName}"
            setSupportZoom(false)
        }
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                if (webViewMode && !isFinishing && !isDestroyed) {
                    hideLoading()
                    hideError()
                }
            }

            override fun onReceivedError(
                view: WebView, request: WebResourceRequest, error: WebResourceError
            ) {
                // Main-frame failure only: a dead page ends in the
                // existing clean error + Retry state, never a
                // blank WebView. Retry reloads the page.
                if (webViewMode && request.isForMainFrame &&
                    !isFinishing && !isDestroyed
                ) {
                    showLoadingGone()
                    showError(
                        "This stream could not be played. Try again.",
                        showRetry = true
                    )
                    statusText.text = "Website player unavailable"
                }
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (webCustomView != null) {
                    callback.onCustomViewHidden()
                    return
                }
                webCustomView = view
                webCustomViewCallback = callback
                (window.decorView as ViewGroup).addView(
                    view, ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }

            override fun onHideCustomView() {
                hideWebCustomView()
            }
        }
    }

    private fun hideWebCustomView() {
        webCustomView?.let { (window.decorView as ViewGroup).removeView(it) }
        webCustomView = null
        webCustomViewCallback?.onCustomViewHidden()
        webCustomViewCallback = null
    }

    /** Load [index]'s page URL in the WebView where the video
     * sits. Capture-gated exactly like every other fetch: while
     * capture tools are active the page never loads. The overlaid
     * controls hide (the page needs the touches); system Back
     * still leaves, and the selector + info below stay usable. */
    private fun enterWebViewMode(index: Int) {
        val server = servers.getOrNull(index) ?: return
        val pageUrl = pageUrlFor(server) ?: return
        if (CaptureGuard.isCaptureActiveFresh(this)) {
            showLoadingGone()
            showError(CaptureGuard.BLOCK_MESSAGE, showRetry = true)
            statusText.text = "Blocked: capture tools active"
            return
        }
        generation++
        awaitingResolution = false
        mainHandler.removeCallbacks(resolutionWatchdogRunnable)
        releasePlayer()
        hideWebCustomView()
        // hideError() clears the suppression flag, so it runs
        // first; the flag is set after it, before setFullscreen
        // (whose trailing showControls must stay suppressed).
        hideError()
        hideControls()
        stateSuppressesControls = true
        if (isFullscreen) setFullscreen(false)
        webViewMode = true
        webViewServerIndex = index
        cascadeExhausted = false
        currentServerIndex = index
        currentAttempts = emptyList()
        currentAttemptIndex = 0
        refreshChips()
        statusText.text = "Playing via ${server.name} • Website player"
        ensureStreamWebView()
        playerView.visibility = View.GONE
        val webView = streamWebView ?: return
        webView.visibility = View.VISIBLE
        showLoading("Loading ${server.name}…")
        webView.loadUrl(pageUrl)
    }

    /** Leave website-player mode and restore the native surface.
     * The WebView instance is kept (stopped) for reuse; it is
     * destroyed in onDestroy. */
    private fun exitWebViewMode() {
        hideWebCustomView()
        streamWebView?.stopLoading()
        streamWebView?.visibility = View.GONE
        webViewMode = false
        webViewServerIndex = -1
        stateSuppressesControls = false
        playerView.visibility = View.VISIBLE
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

    /**
     * No-server empty state: exactly the website's player-wrap block
     * (centered 📺 + one line). No buttons, no controls: the overlay
     * is hidden and stays hidden while this shows. The single
     * discreet "Open in web view" affordance lives at the bottom of
     * the detail content below, never on the player.
     */
    private fun showEmptyState() {
        hideError()
        showLoadingGone()
        hideControls()
        stateSuppressesControls = true
        emptyView.visibility = View.VISIBLE
    }

    /**
     * Genuine playback failure (feed/network/decode): message + Retry
     * only, rendered cleanly inside the player area with the control
     * overlay hidden — never overlaid on visible controls.
     */
    private fun showError(message: String, showRetry: Boolean) {
        hideError()
        hideControls()
        stateSuppressesControls = true
        errorText.text = message
        findViewById<Button>(R.id.streamRetryButton).visibility =
            if (showRetry) View.VISIBLE else View.GONE
        errorView.visibility = View.VISIBLE
    }

    /** Clears both player-area states and re-enables the controls. */
    private fun hideError() {
        errorView.visibility = View.GONE
        emptyView.visibility = View.GONE
        stateSuppressesControls = false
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
        // The overlaid controls (chips included) stay exactly where
        // they are: the container grows to fullscreen around them.
        // The info section below hides in fullscreen and returns
        // (with its data, no refetch) in portrait.
        resizePlayer()
        updateDetailVisibility()
        updateOverlayServerVisibility()
        if (!locked) showControls()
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
        updateDetailVisibility()
        updateOverlayServerVisibility()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onPause() {
        super.onPause()
        detailSection?.onPause()
        streamWebView?.onPause()
        // Entering picture-in-picture fires onPause too: keep playing.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPictureInPictureMode) return
        pausedFromBackground = player?.isPlaying == true
        player?.pause()
    }

    override fun onResume() {
        super.onResume()
        detailSection?.onResume()
        streamWebView?.onResume()
        // TV Mode: re-apply detail scaling if the mode was toggled
        // while this activity sat in the back stack (no-op when off).
        applyDetailTvScaling()
        // Capture tools enabled while away must stop the website
        // player too: its page requests must never run through
        // them. Retry re-gates before reloading.
        if (webViewMode && CaptureGuard.isCaptureActiveFresh(this)) {
            streamWebView?.stopLoading()
            streamWebView?.visibility = View.GONE
            showLoadingGone()
            showError(CaptureGuard.BLOCK_MESSAGE, showRetry = true)
            statusText.text = "Blocked: capture tools active"
            return
        }
        // Capture tools enabled while away must stop a live player
        // instead of resuming segment fetches through them.
        if (player != null && CaptureGuard.isCaptureActiveFresh(this)) {
            releasePlayer()
            showLoadingGone()
            showError(CaptureGuard.BLOCK_MESSAGE, showRetry = true)
            statusText.text = "Blocked: capture tools active"
            pausedFromBackground = false
            return
        }
        if (pausedFromBackground) {
            player?.play()
            pausedFromBackground = false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        detailTvLayoutListener?.let {
            detailContainer.viewTreeObserver.removeOnGlobalLayoutListener(it)
        }
        detailTvLayoutListener = null
        detailSection?.onDestroy()
        detailSection = null
        generation++
        mainHandler.removeCallbacks(hideControlsRunnable)
        mainHandler.removeCallbacks(progressRunnable)
        mainHandler.removeCallbacks(bufferingWatchdogRunnable)
        mainHandler.removeCallbacks(rebufferWatchdogRunnable)
        mainHandler.removeCallbacks(resolutionWatchdogRunnable)
        mainHandler.removeCallbacks(serversFetchWatchdogRunnable)
        mainHandler.removeCallbacks(captureRecheckRunnable)
        mainHandler.removeCallbacks(errorRetryRunnable)
        releasePlayer()
        hideWebCustomView()
        streamWebView?.let { webView ->
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        streamWebView = null
    }
}
