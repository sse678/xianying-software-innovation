package com.xianying.beta.domain.narrative

import com.xianying.beta.domain.model.OutputSpec
import java.security.MessageDigest

object ShotCacheKey {

    fun compute(fingerprint: String, inMs: Long, outMs: Long, captionText: String?): String {
        val captionHash = captionText?.let { sha256(it) } ?: "none"
        val payload = "v1|$fingerprint|$inMs|$outMs|" +
            "${OutputSpec.WIDTH}x${OutputSpec.HEIGHT}@${OutputSpec.FPS}|" +
            "${OutputSpec.AUDIO_POLICY_VERSION}|$captionHash"
        return sha256(payload)
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
