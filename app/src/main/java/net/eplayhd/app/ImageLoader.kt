package net.eplayhd.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import java.net.HttpURLConnection
import java.net.URL

/**
 * Tiny image loader: HttpURLConnection + BitmapFactory + LruCache.
 * No Coil/Glide. A failed or missing logo leaves the initials
 * placeholder visible (the site shows team initials the same way).
 * Downloads run off the main thread; the ImageView's tag guards
 * against recycled holders receiving a stale bitmap.
 */
object ImageLoader {

    private val mainHandler = Handler(Looper.getMainLooper())

    private val cache: LruCache<String, Bitmap> = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 8 / 1024).toInt().coerceAtLeast(1024)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    /**
     * Loads [url] into [imageView]. While loading (or when there is no
     * usable logo) [initialsView] shows [initials] and the image is
     * hidden. [maxPx] caps the decoded bitmap's longest side.
     */
    fun load(
        url: String?,
        imageView: ImageView,
        initialsView: TextView?,
        initials: String,
        maxPx: Int = 256
    ) {
        val clean = url?.trim().orEmpty()
        imageView.tag = clean
        if (initialsView != null) {
            initialsView.text = initials
            initialsView.visibility = View.VISIBLE
        }
        if (clean.isEmpty()) {
            imageView.setImageBitmap(null)
            imageView.visibility = View.GONE
            return
        }
        val cached = cache.get(clean)
        if (cached != null && !cached.isRecycled) {
            imageView.setImageBitmap(cached)
            imageView.visibility = View.VISIBLE
            initialsView?.visibility = View.GONE
            return
        }
        imageView.setImageBitmap(null)
        imageView.visibility = View.GONE
        Thread {
            val bitmap = download(clean, maxPx)
            if (bitmap != null) cache.put(clean, bitmap)
            mainHandler.post {
                if (imageView.tag != clean) return@post
                if (bitmap != null && !bitmap.isRecycled) {
                    imageView.setImageBitmap(bitmap)
                    imageView.visibility = View.VISIBLE
                    initialsView?.visibility = View.GONE
                } else {
                    imageView.setImageBitmap(null)
                    imageView.visibility = View.GONE
                    initialsView?.visibility = View.VISIBLE
                }
            }
        }.start()
    }

    /** Banner artwork: no initials fallback — a failed load leaves the
        scrim + title readable instead of a broken image. [onReady]
        runs on the main thread once a bitmap is actually showing, so
        callers can fade the artwork in; it never runs for a failed
        or empty load. */
    fun loadBanner(url: String?, imageView: ImageView, onReady: (() -> Unit)? = null) {
        val clean = url?.trim().orEmpty()
        imageView.tag = clean
        if (clean.isEmpty()) {
            imageView.setImageBitmap(null)
            imageView.visibility = View.GONE
            return
        }
        val cached = cache.get(clean)
        if (cached != null && !cached.isRecycled) {
            imageView.setImageBitmap(cached)
            imageView.visibility = View.VISIBLE
            onReady?.invoke()
            return
        }
        imageView.setImageBitmap(null)
        imageView.visibility = View.GONE
        Thread {
            val bitmap = download(clean, 1024)
            if (bitmap != null) cache.put(clean, bitmap)
            mainHandler.post {
                if (imageView.tag != clean) return@post
                if (bitmap != null && !bitmap.isRecycled) {
                    imageView.setImageBitmap(bitmap)
                    imageView.visibility = View.VISIBLE
                    onReady?.invoke()
                } else {
                    imageView.setImageBitmap(null)
                    imageView.visibility = View.GONE
                }
            }
        }.start()
    }

    private fun download(url: String, maxPx: Int): Bitmap? {
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("User-Agent", "ePlayHD-App")
            }
            try {
                if (conn.responseCode !in 200..299) return null
                val bytes = conn.inputStream.use { it.readBytes() }
                if (bytes.isEmpty()) return null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                val longest = maxOf(bounds.outWidth, bounds.outHeight)
                while (longest / sample > maxPx && sample < 16) sample *= 2
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }
}
