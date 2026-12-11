package net.eplayhd.app

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import java.net.ProxySelector
import java.net.URI

/**
 * Capture-tool guard (v1.0.9 security hardening).
 *
 * HttpCanary / packet-capture apps work by putting the phone's
 * traffic through a local VPN (and a user-installed CA certificate).
 * When such interception is active, the app refuses feed and
 * playback traffic instead of handing stream links to the
 * interceptor. This is checked before every feed fetch and before
 * every direct page fetch in the native player.
 *
 * Honest limit: nothing can stop capture on a device whose owner
 * is determined and fully controls it (root + system CA). What
 * this blocks is the common HttpCanary-style flow: local VPN,
 * system HTTP proxy, or a known capture app installed. The app's
 * network security config additionally trusts system CAs only, so
 * a user-installed CA can never validate the app's own HTTPS,
 * and the link-carrying hosts are certificate-pinned (Pinning).
 *
 * A plain consumer VPN is indistinguishable from a capture VPN,
 * so it is blocked too — the error message says so plainly.
 *
 * Playback gating: feed/JSON fetches use the cached verdict
 * ([isCaptureActive], 30s), but playback itself re-checks fresh
 * ([isCaptureActiveFresh]) when an attempt starts and while it
 * plays, so enabling a capture VPN mid-stream stops playback
 * instead of handing segment URLs to the interceptor.
 */
class CaptureBlockedException : IllegalStateException("Capture tools detected")

object CaptureGuard {

    const val BLOCK_MESSAGE =
        "Playback is blocked while a VPN, proxy or capture app is active. " +
            "Turn the VPN / capture app off and try again."

    private const val CACHE_MS = 30_000L
    @Volatile
    private var cachedAt = 0L
    @Volatile
    private var cachedResult = false

    /** True when a capture VPN, HTTP proxy, or known capture app is active. */
    fun isCaptureActive(context: Context): Boolean {
        val now = System.currentTimeMillis()
        if (now - cachedAt < CACHE_MS) return cachedResult
        val result = evaluate(context)
        cachedAt = now
        cachedResult = result
        return result
    }

    /**
     * Uncached verdict, for the playback gate: a capture VPN
     * enabled mid-stream must be caught at the next check, not
     * up to 30s later. Updates the cache like [isCaptureActive].
     */
    fun isCaptureActiveFresh(context: Context): Boolean {
        val result = evaluate(context)
        cachedAt = System.currentTimeMillis()
        cachedResult = result
        return result
    }

    private fun evaluate(context: Context): Boolean =
        vpnActive(context) || proxyActive() || captureAppInstalled(context)

    /** Throws [CaptureBlockedException] when capture tools are active. */
    fun check(context: Context) {
        if (isCaptureActive(context)) throw CaptureBlockedException()
    }

    private fun vpnActive(context: Context): Boolean {
        return try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } catch (_: Exception) {
            false
        }
    }

    private fun proxyActive(): Boolean {
        return try {
            val proxies = ProxySelector.getDefault()?.select(URI("https://my.eplayhd.net/"))
                ?: return false
            proxies.any { it.type() == java.net.Proxy.Type.HTTP && it.address() != null }
        } catch (_: Exception) {
            false
        }
    }

    /** Best-effort denylist: known capture / packet-sniffing apps. */
    private val CAPTURE_PACKAGES = arrayOf(
        "com.guoshi.httpcanary",
        "app.greyshirts.sslcapture",
        "com.emanuelef.pcapdroid"
    )

    @Suppress("DEPRECATION")
    private fun captureAppInstalled(context: Context): Boolean {
        for (pkg in CAPTURE_PACKAGES) {
            try {
                context.packageManager.getPackageInfo(pkg, 0)
                return true
            } catch (_: PackageManager.NameNotFoundException) {
                // Not installed — keep checking the rest.
            } catch (_: Exception) {
                // Never let a package-manager failure block playback.
            }
        }
        return false
    }
}
