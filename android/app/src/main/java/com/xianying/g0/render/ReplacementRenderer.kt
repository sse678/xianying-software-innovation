package com.xianying.g0.render

import android.content.Context
import android.net.Uri
import com.xianying.g0.cache.Hashes
import com.xianying.g0.cache.SegmentCache
import com.xianying.g0.cache.SegmentCacheKey
import java.io.File

data class ReplacementClip(
    val revision: String,
    val assetFingerprint: String,
    val photoUri: Uri,
    val durationMs: Long,
    val caption: String,
    val inMs: Long = 0L,
    val outMs: Long = durationMs,
)

data class ReplacementOutcome(
    val outputFile: File,
    val reusedKeys: Set<String>,
    val replacedKey: String,
    val usedCompositionFallback: Boolean,
)

/**
 * G0-07 hot replacement: only the replaced segment gets a new revision; the
 * remaining segments reuse their verified cache entries. New output is always
 * written to a fresh file so the previous film is never overwritten.
 */
class ReplacementRenderer(
    private val context: Context,
    private val cache: SegmentCache,
) {
    private val specHash = Hashes.sha256Hex(
        (
            "${SegmentSpec.WIDTH}x${SegmentSpec.HEIGHT}|${SegmentSpec.FPS}|" +
                "${SegmentSpec.VIDEO_CODEC}|${SegmentSpec.AUDIO_CODEC}|${SegmentSpec.AUDIO_SAMPLE_RATE}"
            ).toByteArray(Charsets.UTF_8),
    )

    suspend fun render(
        clips: List<ReplacementClip>,
        replacedIndex: Int,
        outputFile: File,
        clipDir: File,
    ): ReplacementOutcome {
        require(clips.isNotEmpty()) { "empty replacement clips" }
        require(replacedIndex in clips.indices) { "invalid replaced index" }
        require(!outputFile.exists()) { "replacement must not overwrite an existing film" }
        clipDir.mkdirs()
        val photoRenderer = PhotoSegmentRenderer(context)
        val keys = clips.map(::cacheKey)
        val reusedKeys = mutableSetOf<String>()
        val inputs = mutableListOf<SegmentConcatenator.SegmentInput>()
        val requests = mutableListOf<PhotoSegmentRenderer.SegmentRequest>()

        clips.forEachIndexed { index, clip ->
            val key = keys[index]
            val frameCount = Math.round(clip.durationMs * SegmentSpec.FPS / 1000.0)
            require(frameCount > 0) { "invalid clip duration" }
            val verified = cache.verify(key)
            val clipFile = if (verified != null) {
                reusedKeys += key.asString()
                verified.file
            } else {
                val rendered = File(clipDir, "${key.safeId}.mp4")
                photoRenderer.renderSegment(
                    PhotoSegmentRenderer.SegmentRequest(
                        photoUri = clip.photoUri,
                        durationMs = clip.durationMs,
                        caption = clip.caption,
                        cacheKey = key.safeId,
                    ),
                    rendered,
                )
                cache.put(key, rendered).file
            }
            inputs += SegmentConcatenator.SegmentInput(clipFile, frameCount)
            requests += PhotoSegmentRenderer.SegmentRequest(
                photoUri = clip.photoUri,
                durationMs = clip.durationMs,
                caption = clip.caption,
                cacheKey = key.safeId,
            )
        }

        return try {
            SegmentConcatenator.concatenate(inputs, outputFile)
            ReplacementOutcome(outputFile, reusedKeys, keys[replacedIndex].asString(), false)
        } catch (failure: Exception) {
            outputFile.delete()
            photoRenderer.renderFilm(requests, clipDir, outputFile)
            ReplacementOutcome(outputFile, emptySet(), keys[replacedIndex].asString(), true)
        }
    }

    private fun cacheKey(clip: ReplacementClip): SegmentCacheKey =
        SegmentCacheKey(
            revision = clip.revision,
            assetFingerprint = clip.assetFingerprint,
            inMs = clip.inMs,
            outMs = clip.outMs,
            segmentSpecHash = specHash,
            captionHash = Hashes.sha256Hex(clip.caption.toByteArray(Charsets.UTF_8)),
        )
}
