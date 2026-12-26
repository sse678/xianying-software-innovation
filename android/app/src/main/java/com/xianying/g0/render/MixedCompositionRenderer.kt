package com.xianying.g0.render

import android.content.Context
import android.net.Uri
import java.io.File

data class MixedSegment(
    val photoUri: Uri? = null,
    val videoUri: Uri? = null,
    val durationMs: Long,
    val caption: String? = null,
    val cacheKey: String,
) {
    init {
        require((photoUri == null) != (videoUri == null)) { "segment must be either photo or video" }
        require(durationMs in SegmentSpec.MIN_DURATION_MS..SegmentSpec.MAX_DURATION_MS) {
            "invalid mixed segment duration"
        }
        require(cacheKey.matches(Regex("^[A-Za-z0-9._-]{1,64}$"))) {
            "cacheKey must match [A-Za-z0-9._-]{1,64} and must not be a path"
        }
    }

    val isVideo: Boolean get() = videoUri != null
}

data class MixedRenderResult(
    val outputFile: File,
    val clipFiles: List<File>,
    val normalizedVideoCount: Int,
    val photoCount: Int,
    val usedCompositionFallback: Boolean,
)

/**
 * G0-06 mixed composition: at least three photo segments and three normalized
 * video segments, preserving original video audio (no background music) with
 * 10ms boundary fades applied by MediaNormalizer. Concatenation failure is
 * surfaced explicitly instead of silently declaring success.
 */
class MixedCompositionRenderer(private val context: Context) {

    suspend fun render(
        segments: List<MixedSegment>,
        workDir: File,
        outputFile: File,
    ): MixedRenderResult {
        require(segments.count { it.isVideo } >= 3) { "G0-06 requires at least three video segments" }
        require(segments.count { !it.isVideo } >= 3) { "G0-06 requires at least three photo segments" }
        require(!outputFile.exists()) { "mixed output must not overwrite an existing film" }
        workDir.mkdirs()
        val photoRenderer = PhotoSegmentRenderer(context)
        val clipFiles = mutableListOf<File>()
        val inputs = mutableListOf<SegmentConcatenator.SegmentInput>()

        segments.forEach { segment ->
            val clipFile = File(workDir, "${segment.cacheKey}.mp4")
            when {
                segment.photoUri != null -> {
                    photoRenderer.renderSegment(
                        PhotoSegmentRenderer.SegmentRequest(
                            photoUri = segment.photoUri,
                            durationMs = segment.durationMs,
                            caption = segment.caption,
                            cacheKey = segment.cacheKey,
                        ),
                        clipFile,
                    )
                }
                else -> {
                    MediaNormalizer.normalize(
                        context = context,
                        uri = segment.videoUri!!,
                        range = null,
                        outputFile = clipFile,
                    )
                }
            }
            val frames = Math.round(segment.durationMs * SegmentSpec.FPS / 1000.0)
            require(frames > 0) { "invalid segment frame count" }
            clipFiles += clipFile
            inputs += SegmentConcatenator.SegmentInput(clipFile, frames)
        }

        SegmentConcatenator.concatenate(inputs, outputFile)
        return MixedRenderResult(
            outputFile = outputFile,
            clipFiles = clipFiles,
            normalizedVideoCount = segments.count { it.isVideo },
            photoCount = segments.count { !it.isVideo },
            usedCompositionFallback = false,
        )
    }
}
