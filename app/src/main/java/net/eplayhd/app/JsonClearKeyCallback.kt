package net.eplayhd.app

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.drm.ExoMediaDrm
import androidx.media3.exoplayer.drm.MediaDrmCallback
import java.util.Base64
import java.util.UUID

/**
 * Local ClearKey license callback: answers ExoPlayer's key
 * requests from ClearKey pairs already held in memory (read from
 * the JSON entry that named this stream). No network call is
 * made and no token is needed. Key values are used ONLY to build
 * the license response handed to MediaDrm; they are never
 * logged, persisted, or stored anywhere else. The pairs die
 * with this callback when the player is released.
 */
@OptIn(UnstableApi::class)
internal class JsonClearKeyCallback(
    private val keys: List<JsonClearKey>
) : MediaDrmCallback {

    /** ClearKey JWK license set for every key request. */
    private val licenseJson: ByteArray by lazy {
        val sb = StringBuilder("{\"keys\":[")
        for ((index, pair) in keys.withIndex()) {
            if (index > 0) sb.append(',')
            sb.append("{\"kty\":\"oct\",\"kid\":\"")
                .append(b64url(pair.kid))
                .append("\",\"k\":\"")
                .append(b64url(pair.key))
                .append("\"}")
        }
        sb.append("]}")
        sb.toString().toByteArray(Charsets.UTF_8)
    }

    override fun executeProvisionRequest(
        uuid: UUID,
        request: ExoMediaDrm.ProvisionRequest
    ): ByteArray {
        // ClearKey needs no provisioning; this is never called
        // for a ClearKey session. Return empty rather than fail.
        return ByteArray(0)
    }

    override fun executeKeyRequest(
        uuid: UUID,
        request: ExoMediaDrm.KeyRequest
    ): ByteArray {
        // The request names the kids the manifest needs; the
        // license set carries every pair from this entry, and
        // MediaDrm picks the ones it needs. No request content
        // is read, stored, or logged.
        return licenseJson
    }

    private fun b64url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}
