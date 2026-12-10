package net.eplayhd.app

import android.os.Bundle
import android.util.Base64
import android.view.View
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import org.json.JSONArray
import org.json.JSONObject

/**
 * Native stream player (Network Stream): plays an HLS/DASH URL with
 * custom Cookie / Referer / Origin headers and optional ClearKey DRM,
 * like the Network Stream screen in Sportzfy. This is a real player,
 * not the website: the site player keeps its own quality selector.
 */
@UnstableApi
class PlayerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URL = "stream_url"
        const val EXTRA_COOKIE = "cookie"
        const val EXTRA_REFERER = "referer"
        const val EXTRA_ORIGIN = "origin"
        const val EXTRA_DRM_SCHEME = "drm_scheme" // "none" or "clearkey"
        const val EXTRA_DRM_LICENSE = "drm_license"
    }

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        playerView = PlayerView(this).apply {
            layoutParams = android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(android.graphics.Color.BLACK)
        }
        setContentView(playerView)
        startPlayback()
    }

    private fun startPlayback() {
        val url = intent.getStringExtra(EXTRA_URL).orEmpty()
        if (url.isBlank()) { finish(); return }

        val headers = mutableMapOf<String, String>()
        intent.getStringExtra(EXTRA_COOKIE)?.takeIf { it.isNotBlank() }?.let { headers["Cookie"] = it }
        intent.getStringExtra(EXTRA_REFERER)?.takeIf { it.isNotBlank() }?.let { headers["Referer"] = it }
        intent.getStringExtra(EXTRA_ORIGIN)?.takeIf { it.isNotBlank() }?.let { headers["Origin"] = it }
        // Browser-like UA: gated origins 403 non-browser UAs (proven
        // 10 Dec 2026 — Referer + this UA returned HTTP 200).
        headers["User-Agent"] = StreamResolver.PLAYBACK_USER_AGENT

        val httpFactory: HttpDataSource.Factory =
            DefaultHttpDataSource.Factory().setUserAgent(StreamResolver.PLAYBACK_USER_AGENT)
                .setDefaultRequestProperties(headers)
        val mediaSourceFactory = DefaultMediaSourceFactory(this).setDataSourceFactory(httpFactory)

        val drmScheme = intent.getStringExtra(EXTRA_DRM_SCHEME).orEmpty()
        val drmLicense = intent.getStringExtra(EXTRA_DRM_LICENSE).orEmpty()
        var exoPlayer = ExoPlayer.Builder(this).setMediaSourceFactory(mediaSourceFactory).build()

        if (drmScheme == "clearkey" && drmLicense.isNotBlank()) {
            val keyJson = clearKeyJson(drmLicense) ?: run { finish(); return }
            val drmCallback = LocalMediaDrmCallback(keyJson.toByteArray(Charsets.UTF_8))
            val drmManager = DefaultDrmSessionManager.Builder()
                .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID) {
                    FrameworkMediaDrm.newInstance(C.CLEARKEY_UUID)
                }
                .build(drmCallback)
            exoPlayer = ExoPlayer.Builder(this)
                .setMediaSourceFactory(
                    DefaultMediaSourceFactory(this)
                        .setDataSourceFactory(httpFactory)
                        .setDrmSessionManagerProvider { drmManager }
                )
                .build()
            val drmConfig = MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID).build()
            val item = MediaItem.Builder().setUri(url).setDrmConfiguration(drmConfig).build()
            exoPlayer.setMediaItem(item)
        } else {
            exoPlayer.setMediaItem(MediaItem.fromUri(url))
        }
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
        playerView.player = exoPlayer
        player = exoPlayer
    }

    /**
     * Accepts a full ClearKey key-set JSON, or "kid:key" (hex or
     * base64url) and converts it to the key-set JSON ExoPlayer needs.
     */
    private fun clearKeyJson(input: String): String? {
        val trimmed = input.trim()
        return try {
            if (trimmed.contains("\"keys\"")) {
                JSONObject(trimmed) // validate
                trimmed
            } else {
                val parts = trimmed.split(":", ",").map { it.trim() }
                if (parts.size < 2) return null
                val kid = toBase64Url(parts[0])
                val key = toBase64Url(parts[1])
                JSONObject().apply {
                    put("keys", JSONArray().apply {
                        put(JSONObject().apply {
                            put("kty", "oct")
                            put("k", key)
                            put("kid", kid)
                        })
                    })
                }.toString()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun toBase64Url(value: String): String {
        val bytes = if (value.matches(Regex("[0-9a-fA-F]+")) && value.length % 2 == 0) {
            value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        } else {
            value.toByteArray(Charsets.UTF_8)
        }
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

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
        player?.release()
        player = null
    }
}
