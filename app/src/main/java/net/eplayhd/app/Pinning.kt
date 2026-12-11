package net.eplayhd.app

import java.net.HttpURLConnection
import java.security.MessageDigest
import java.security.cert.Certificate
import java.util.Base64
import javax.net.ssl.HttpsURLConnection

/**
 * Certificate pinning for the hosts that carry stream links.
 *
 * Two layers, kept in sync by hand (see the rotation note below):
 * 1. `res/xml/network_security_config.xml` pins the same SPKI
 *    hashes at the platform layer, so EVERY HttpsURLConnection in
 *    the app — feed fetches, JSON fetches, and ExoPlayer's
 *    HTTPS segment requests — is pinned.
 * 2. [verify] re-checks the presented chain in the link-resolution
 *    fetch path (StreamPlayerActivity), so a pinned host can never
 *    be fetched past a platform misconfiguration.
 *
 * Pins were computed 2026-12-11 with:
 * `openssl s_client -servername <host> -connect <host>:443 -showcerts`
 * then SPKI SHA-256 over each certificate's SubjectPublicKeyInfo.
 * Each host pins THREE values: the leaf, the issuing intermediate
 * (WE1, Google Trust Services), and the root (GTS Root R4). A
 * connection passes when ANY presented certificate matches ANY
 * pin, so a leaf renewal by the same intermediate keeps working.
 *
 * ROTATION RISK: if a host migrates to a different CA (new
 * intermediate AND new root), every pin fails and the app cannot
 * fetch from that host until an update ships new pins. Never
 * remove a pin without adding its replacement first, and always
 * update this file AND network_security_config.xml together.
 * Hosts NOT listed here are unpinned (base-config behaviour);
 * a future feed host therefore keeps working without an update.
 */
object Pinning {

    private const val LEAF_EPLAYHD = "VUO33MnBSC3JRJa382il/nHrb3thWp6CQ6vtBr+Bg/A="
    private const val LEAF_CRINFOOTS = "q5djGK2KPZzW2KXAUqCV6cVOg20dvhiUujeM+wN5FKA="
    private const val INTERMEDIATE_WE1 = "kIdp6NNEd8wsugYyyIYFsi1ylMCED3hZbSR8ZFsa/A4="
    private const val ROOT_GTS_R4 = "mEflZT5enoR1FuXLgYYGqnVEoZvmf9c2bVBpiOjYQ0c="

    private val PINS: Map<String, Set<String>> = mapOf(
        "my.eplayhd.net" to setOf(LEAF_EPLAYHD, INTERMEDIATE_WE1, ROOT_GTS_R4),
        "foot.eplayhd.net" to setOf(LEAF_EPLAYHD, INTERMEDIATE_WE1, ROOT_GTS_R4),
        "bok.eplayhd.net" to setOf(LEAF_EPLAYHD, INTERMEDIATE_WE1, ROOT_GTS_R4),
        "cricfoots.com" to setOf(LEAF_CRINFOOTS, INTERMEDIATE_WE1, ROOT_GTS_R4)
    )

    /**
     * True when the connection's presented chain satisfies this
     * host's pins, or when the host is not pinned / the connection
     * is not HTTPS. False only on a genuine pin mismatch or a
     * failure to read the chain — callers treat false as a failed
     * fetch and never fall back to an unverified connection. No
     * certificate data is ever logged.
     */
    fun verify(conn: HttpURLConnection): Boolean {
        val https = conn as? HttpsURLConnection ?: return true
        val pins = PINS[https.url.host.lowercase()] ?: return true
        return try {
            val chain = https.serverCertificates
            if (chain.isEmpty()) return false
            chain.any { spkiPin(it) in pins }
        } catch (_: Exception) {
            false
        }
    }

    /** Base64 SHA-256 of a certificate's SubjectPublicKeyInfo (SPKI). */
    internal fun spkiPin(cert: Certificate): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(cert.publicKey.encoded)
        return Base64.getEncoder().encodeToString(digest)
    }
}
