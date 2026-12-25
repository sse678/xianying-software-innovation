package com.xianying.g0.render

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Renders photo clips with Media3 Transformer (still image + silent audio track,
 * SILENT_AAC policy) and joins them with MediaMuxer. When muxing fails the whole
 * film is re-rendered as one Media3 Composition (BFD degradation order).
 */
@OptIn(UnstableApi::class)
class PhotoSegmentRenderer(private val context: Context) {

    data class SegmentRequest(
        val photoUri: Uri,
        val durationMs: Long,
        val caption: String?,
        val cacheKey: String,
    )

    data class FilmResult(
        val outputFile: File,
        val usedCompositionFallback: Boolean,
        val fallbackReason: String?,
        val clipFiles: List<File>,
    )

    suspend fun renderSegment(request: SegmentRequest, outputFile: File) {
        val workDir = outputFile.parentFile ?: throw IllegalArgumentException("invalid output location")
        val prepared = prepareFrame(request, workDir)
        val wavFile = File(workDir, "audio-${request.cacheKey}.wav")
        try {
            writeSilentWav(wavFile, prepared.durationUs)
            val videoSequence = EditedMediaItemSequence(listOf(photoItem(prepared.frameFile, prepared.durationUs)))
            val audioSequence = EditedMediaItemSequence(listOf(silentAudioItem(wavFile, prepared.durationUs)))
            export(Composition.Builder(listOf(videoSequence, audioSequence)).build(), outputFile)
        } finally {
            prepared.frameFile.delete()
            wavFile.delete()
        }
    }

    suspend fun renderFilm(
        requests: List<SegmentRequest>,
        clipDir: File,
        outputFile: File,
        reusableKeys: Set<String> = emptySet(),
    ): FilmResult {
        require(requests.isNotEmpty()) { "empty film" }
        clipDir.mkdirs()
        val clipFiles = mutableListOf<File>()
        val renderedClips = mutableListOf<File>()
        val inputs = mutableListOf<SegmentConcatenator.SegmentInput>()
        for (request in requests) {
            val frames = frameCount(request.durationMs)
            val clipFile = File(clipDir, request.cacheKey + ".mp4")
            if (!shouldReuseClip(clipFile.exists(), request.cacheKey, reusableKeys)) {
                renderSegment(request, clipFile)
                renderedClips.add(clipFile)
            }
            clipFiles.add(clipFile)
            inputs.add(SegmentConcatenator.SegmentInput(clipFile, frames))
        }
        return try {
            SegmentConcatenator.concatenate(inputs, outputFile)
            FilmResult(outputFile, usedCompositionFallback = false, fallbackReason = null, clipFiles = clipFiles)
        } catch (failure: Exception) {
            renderWholeFilm(requests, outputFile)
            cleanUpRenderedClips(renderedClips)
            FilmResult(
                outputFile,
                usedCompositionFallback = true,
                fallbackReason = sanitizeFallbackReason(failure),
                clipFiles = emptyList(),
            )
        }
    }

    private suspend fun renderWholeFilm(requests: List<SegmentRequest>, outputFile: File) {
        val workDir = outputFile.parentFile ?: throw IllegalArgumentException("invalid output location")
        val prepared = requests.map { prepareFrame(it, workDir) }
        val wavFile = File(workDir, "film-audio-" + System.currentTimeMillis() + ".wav")
        try {
            val totalUs = prepared.sumOf { it.durationUs }
            writeSilentWav(wavFile, totalUs)
            val videoSequence = EditedMediaItemSequence(prepared.map { photoItem(it.frameFile, it.durationUs) })
            val audioSequence = EditedMediaItemSequence(listOf(silentAudioItem(wavFile, totalUs)))
            export(Composition.Builder(listOf(videoSequence, audioSequence)).build(), outputFile)
        } finally {
            prepared.forEach { it.frameFile.delete() }
            wavFile.delete()
        }
    }

    private class PreparedFrame(val frameFile: File, val durationUs: Long)

    private fun frameCount(durationMs: Long): Long {
        val frames = Math.round(durationMs * SegmentSpec.FPS / 1000.0)
        require(frames > 0) { "invalid clip duration" }
        return frames
    }

    private fun prepareFrame(request: SegmentRequest, workDir: File): PreparedFrame {
        val frames = frameCount(request.durationMs)
        val photo = BitmapSubtitleRenderer.decodePhoto(context, request.photoUri)
        val frame = BitmapSubtitleRenderer.composeFrame(photo, request.caption)
        photo.recycle()
        val frameFile = File(workDir, "frame-" + request.cacheKey + ".png")
        FileOutputStream(frameFile).use { frame.compress(Bitmap.CompressFormat.PNG, 100, it) }
        frame.recycle()
        return PreparedFrame(frameFile, frames * 1_000_000L / SegmentSpec.FPS)
    }

    private fun writeSilentWav(wavFile: File, durationUs: Long) {
        // Extra 100ms headroom covers encoder priming; setDurationUs trims the
        // audible timeline to exactly the video duration (SILENT_AAC policy).
        val wavMs = AudioTimelinePolicy.silentTrackDurationMs(Math.round(durationUs / 1000.0)) + 100
        FileOutputStream(wavFile).use { SilentWavWriter.write(it, wavMs) }
    }

    private fun photoItem(frameFile: File, durationUs: Long): EditedMediaItem =
        EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(frameFile)))
            .setDurationUs(durationUs)
            .setRemoveAudio(true)
            .setEffects(
                Effects(
                    emptyList(),
                    listOf(
                        Presentation.createForWidthAndHeight(
                            SegmentSpec.WIDTH,
                            SegmentSpec.HEIGHT,
                            Presentation.LAYOUT_SCALE_TO_FIT,
                        ),
                    ),
                ),
            )
            .build()

    private fun silentAudioItem(wavFile: File, durationUs: Long): EditedMediaItem =
        EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(wavFile)))
            .setDurationUs(durationUs)
            .setRemoveVideo(true)
            .build()

    private suspend fun export(composition: Composition, outputFile: File) {
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<Unit> { continuation ->
                val transformer = Transformer.Builder(context).build()
                transformer.addListener(
                    object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            if (continuation.isActive) continuation.resume(Unit)
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException,
                        ) {
                            if (continuation.isActive) continuation.resumeWithException(exportException)
                        }
                    },
                )
                continuation.invokeOnCancellation { transformer.cancel() }
                try {
                    transformer.start(composition, outputFile.absolutePath)
                } catch (error: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
            }
        }
    }
}

/**
 * A cached clip is reused only when its cacheKey is in the verified set AND the
 * file exists; file presence alone never grants reuse.
 */
internal fun shouldReuseClip(exists: Boolean, cacheKey: String, reusableKeys: Set<String>): Boolean =
    exists && cacheKey in reusableKeys

/**
 * Deletes only the clips rendered during the current whole-film fallback; reused
 * cache clips (not in the list) are left intact. Returns the surviving clip list.
 */
internal fun cleanUpRenderedClips(renderedClips: List<File>): List<File> {
    renderedClips.forEach { it.delete() }
    return emptyList()
}

/**
 * Sanitizes a fallback reason so it never leaks absolute paths, drive letters,
 * URLs (model/content addresses) or unbounded private text; falls back to the
 * exception class name when the sanitized message would be empty.
 */
internal fun sanitizeFallbackReason(failure: Throwable): String {
    val base = failure.message?.takeIf { it.isNotBlank() } ?: failure.javaClass.simpleName
    return stripSensitive(base).ifBlank { failure.javaClass.simpleName }
}

private fun stripSensitive(raw: String): String = raw
    .replace(Regex("(?i)(?:https?|file|content)://[^\\s]+"), " ")
    .replace(Regex("(?i)[a-z]:(\\\\|/)[^\\s]*"), " ")
    .replace(Regex("/[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)+"), " ")
    .replace(Regex("\\s+"), " ")
    .trim()
    .take(64)
