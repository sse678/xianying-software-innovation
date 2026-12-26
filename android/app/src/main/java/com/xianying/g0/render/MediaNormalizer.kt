package com.xianying.g0.render

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

data class SourceMediaInfo(
    val width: Int,
    val height: Int,
    val frameRate: Float,
    val sampleRate: Int,
    val hasAudio: Boolean,
    val audioStartUs: Long,
)

data class NormalizedSegment(
    val file: File,
    val durationUs: Long,
    val width: Int,
    val height: Int,
    val fps: Int,
    val sampleRate: Int,
    val audioStartUs: Long,
    val audioPolicy: AudioPolicy,
)

/**
 * G0-06 normalizer: accepts landscape, 44.1kHz, non-zero audio start PTS and
 * no-audio inputs. Only photo segments may synthesize silent AAC; a video
 * without an audio track returns an explicit MISSING_AUDIO_TRACK error.
 * Every normalized segment is 720x1280, 30fps, H.264, AAC 48kHz, PTS 0 with
 * a 10ms fade in/out at the audio boundaries.
 */
@OptIn(UnstableApi::class)
object MediaNormalizer {
    const val AUDIO_FADE_MS = 10L
    const val ERROR_MISSING_AUDIO = "MISSING_AUDIO_TRACK"
    const val ERROR_SPEC_MISMATCH = "SPEC_MISMATCH"

    fun inspect(file: File): SourceMediaInfo = inspect(null, Uri.fromFile(file))

    fun inspect(context: Context?, uri: Uri): SourceMediaInfo {
        val extractor = MediaExtractor()
        try {
            if (context != null) {
                extractor.setDataSource(context, uri, emptyMap())
            } else {
                extractor.setDataSource(uri.path ?: throw IllegalArgumentException("file uri required"))
            }
            var width = 0
            var height = 0
            var frameRate = 0f
            var sampleRate = 0
            var hasAudio = false
            var audioStartUs = 0L
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                when {
                    mime.startsWith("video/") -> {
                        width = format.getInteger(MediaFormat.KEY_WIDTH)
                        height = format.getInteger(MediaFormat.KEY_HEIGHT)
                        if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                            frameRate = format.getFloat(MediaFormat.KEY_FRAME_RATE)
                        }
                    }
                    mime.startsWith("audio/") -> {
                        hasAudio = true
                        sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        extractor.selectTrack(index)
                        audioStartUs = extractor.sampleTime.coerceAtLeast(0L)
                        extractor.unselectTrack(index)
                    }
                }
            }
            return SourceMediaInfo(width, height, frameRate, sampleRate, hasAudio, audioStartUs)
        } finally {
            extractor.release()
        }
    }

    suspend fun normalize(
        context: Context,
        uri: Uri,
        range: LongRange? = null,
        outputFile: File,
    ): NormalizedSegment {
        val source = inspect(context, uri)
        if (!source.hasAudio) throw IllegalStateException(ERROR_MISSING_AUDIO)
        val durationUs = range?.let { (it.last - it.first) * 1000L }
            ?: readDurationUs(context, uri)
        require(durationUs > 0) { "invalid source duration" }

        val intermediate = File(outputFile.parentFile, ".${outputFile.name}.video.tmp.mp4")
        try {
            exportVideo(context, uri, range, durationUs, intermediate)
            val pcm = decodeToPcm16Mono(context, uri, range, durationUs)
            val pcm16 = ShortArray(pcm.size / 2) { index ->
                ByteBuffer.wrap(pcm, index * 2, 2).order(ByteOrder.LITTLE_ENDIAN).short
            }
            val resampled = PcmAudioFade.resampleAndFade(pcm16, source.sampleRate, SegmentSpec.AUDIO_SAMPLE_RATE)
            val aac = encodeAac(resampled, SegmentSpec.AUDIO_SAMPLE_RATE)
            remux(intermediate, aac, durationUs, outputFile)

            val result = inspect(outputFile)
            check(
                result.width == SegmentSpec.WIDTH &&
                    result.height == SegmentSpec.HEIGHT &&
                    result.sampleRate == SegmentSpec.AUDIO_SAMPLE_RATE &&
                    result.hasAudio &&
                    result.audioStartUs == 0L,
            ) { ERROR_SPEC_MISMATCH }
            return NormalizedSegment(
                file = outputFile,
                durationUs = durationUs,
                width = result.width,
                height = result.height,
                fps = SegmentSpec.FPS,
                sampleRate = result.sampleRate,
                audioStartUs = result.audioStartUs,
                audioPolicy = AudioPolicy.VIDEO_ORIGINAL,
            )
        } finally {
            intermediate.delete()
        }
    }

    private fun readDurationUs(context: Context, uri: Uri): Long {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, emptyMap())
            var durationUs = 0L
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    durationUs = maxOf(durationUs, format.getLong(MediaFormat.KEY_DURATION))
                }
            }
            return durationUs
        } finally {
            extractor.release()
        }
    }

    private suspend fun exportVideo(
        context: Context,
        uri: Uri,
        range: LongRange?,
        durationUs: Long,
        outputFile: File,
    ) {
        val item = EditedMediaItem.Builder(MediaItem.fromUri(uri))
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
        val composition = Composition.Builder(EditedMediaItemSequence(listOf(item))).build()
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<Unit> { continuation ->
                val transformer = Transformer.Builder(context)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .build()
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

    private fun decodeToPcm16Mono(
        context: Context,
        uri: Uri,
        range: LongRange?,
        durationUs: Long,
    ): ByteArray {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, emptyMap())
            val track = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IllegalStateException(ERROR_MISSING_AUDIO)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            extractor.selectTrack(track)
            val decoder = MediaCodec.createDecoderByType(mime)
            var started = false
            var primaryFailure: Throwable? = null
            try {
                decoder.configure(format, null, null, 0)
                decoder.start()
                started = true
                return decodePcm(decoder, extractor, range, durationUs, sampleRate, channels)
            } catch (error: Throwable) {
                primaryFailure = error
                throw error
            } finally {
                var closeFailure: Throwable? = null
                if (started) {
                    try {
                        decoder.stop()
                    } catch (closeError: Throwable) {
                        closeFailure = closeError
                    }
                }
                try {
                    decoder.release()
                } catch (closeError: Throwable) {
                    if (closeFailure == null) closeFailure = closeError else closeFailure.addSuppressed(closeError)
                }
                if (closeFailure != null) {
                    if (primaryFailure != null) primaryFailure.addSuppressed(closeFailure) else throw closeFailure
                }
            }
        } finally {
            extractor.release()
        }
    }

    private fun decodePcm(
        decoder: MediaCodec,
        extractor: MediaExtractor,
        range: LongRange?,
        durationUs: Long,
        sampleRate: Int,
        channels: Int,
    ): ByteArray {
        val startUs = (range?.first ?: 0L) * 1000L
        val endUs = startUs + durationUs
        val result = java.io.ByteArrayOutputStream()
        val info = MediaCodec.BufferInfo()
        val timeoutUs = 10_000L
        var sawInputEos = false
        var sawOutputEos = false
        while (!sawOutputEos) {
            if (!sawInputEos) {
                val index = decoder.dequeueInputBuffer(timeoutUs)
                if (index >= 0) {
                    val input = decoder.getInputBuffer(index)!!
                    input.clear()
                    val size = extractor.readSampleData(input, 0)
                    val timeUs = extractor.sampleTime
                    if (size < 0 || timeUs >= endUs) {
                        decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        sawInputEos = true
                    } else {
                        if (timeUs >= startUs) {
                            decoder.queueInputBuffer(index, 0, size, timeUs, 0)
                        } else {
                            decoder.queueInputBuffer(index, 0, 0, 0, 0)
                        }
                        extractor.advance()
                    }
                }
            }
            val status = decoder.dequeueOutputBuffer(info, timeoutUs)
            if (status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                continue
            }
            if (status < 0) continue
            val buffer = decoder.getOutputBuffer(status)!!
            if (info.size > 0) {
                val bytes = ByteArray(info.size)
                buffer.get(bytes)
                result.write(mixToMono(bytes, channels))
            }
            decoder.releaseOutputBuffer(status, false)
            sawOutputEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
        }
        val expected = (durationUs * sampleRate / 1_000_000L).toInt() * 2
        val pcm = result.toByteArray()
        return if (pcm.size >= expected) pcm.copyOf(expected) else pcm
    }

    private fun mixToMono(bytes: ByteArray, channels: Int): ByteArray {
        if (channels == 1) return bytes
        val frames = bytes.size / (2 * channels)
        val mono = ByteArray(frames * 2)
        for (frame in 0 until frames) {
            var sum = 0
            for (channel in 0 until channels) {
                val offset = (frame * channels + channel) * 2
                sum += ByteBuffer.wrap(bytes, offset, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
            }
            val value = (sum / channels).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            mono[frame * 2] = value.toByte()
            mono[frame * 2 + 1] = (value.toInt() ushr 8).toByte()
        }
        return mono
    }

    private fun encodeAac(pcm: ShortArray, sampleRate: Int): List<EncodedSample> {
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            sampleRate,
            1,
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        var started = false
        var primaryFailure: Throwable? = null
        try {
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
        started = true
        val samples = mutableListOf<EncodedSample>()
        val totalBytes = pcm.size * 2
        var offset = 0
        val info = MediaCodec.BufferInfo()
        var sawEos = false
        while (!sawEos) {
            val inputIndex = encoder.dequeueInputBuffer(10_000L)
            if (inputIndex >= 0) {
                val buffer = encoder.getInputBuffer(inputIndex)!!
                buffer.clear()
                val chunk = minOf(buffer.capacity(), totalBytes - offset)
                if (chunk > 0) {
                    val frames = chunk / 2
                    val startFrame = offset / 2
                    val byteBuffer = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
                    for (frame in 0 until frames) {
                        byteBuffer.putShort(pcm[startFrame + frame])
                    }
                    buffer.put(byteBuffer.array(), 0, frames * 2)
                    encoder.queueInputBuffer(
                        inputIndex,
                        0,
                        frames * 2,
                        startFrame * 1_000_000L / sampleRate,
                        0,
                    )
                    offset += frames * 2
                } else {
                    encoder.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                }
            }
            val status = encoder.dequeueOutputBuffer(info, 10_000L)
            if (status >= 0) {
                val buffer = encoder.getOutputBuffer(status)!!
                val bytes = ByteArray(info.size)
                buffer.get(bytes)
                samples += EncodedSample(bytes, info.presentationTimeUs, info.flags)
                encoder.releaseOutputBuffer(status, false)
                sawEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
            }
        }
        return samples
        } catch (error: Throwable) {
            primaryFailure = error
            throw error
        } finally {
            var closeFailure: Throwable? = null
            if (started) {
                try {
                    encoder.stop()
                } catch (closeError: Throwable) {
                    closeFailure = closeError
                }
            }
            try {
                encoder.release()
            } catch (closeError: Throwable) {
                if (closeFailure == null) closeFailure = closeError else closeFailure.addSuppressed(closeError)
            }
            if (closeFailure != null) {
                if (primaryFailure != null) primaryFailure.addSuppressed(closeFailure) else throw closeFailure
            }
        }
    }

    private fun remux(
        videoFile: File,
        audio: List<EncodedSample>,
        durationUs: Long,
        outputFile: File,
    ) {
        val extractor = MediaExtractor()
        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerStarted = false
        var primaryFailure: Throwable? = null
        try {
            extractor.setDataSource(videoFile.absolutePath)
            val videoTrack = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: throw IllegalStateException("missing video track in normalized segment")
            val videoFormat = extractor.getTrackFormat(videoTrack)
            val audioFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                SegmentSpec.AUDIO_SAMPLE_RATE,
                1,
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            }
            val outVideo = muxer.addTrack(videoFormat)
            val outAudio = muxer.addTrack(audioFormat)
            muxer.start()
            muxerStarted = true
            extractor.selectTrack(videoTrack)
            val buffer = ByteBuffer.allocate(2 shl 20)
            val info = MediaCodec.BufferInfo()
            while (true) {
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                info.set(0, size, extractor.sampleTime, 0)
                muxer.writeSampleData(outVideo, buffer, info)
                extractor.advance()
            }
            extractor.unselectTrack(videoTrack)
            audio.forEach { sample ->
                if (sample.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 ||
                    sample.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                ) {
                    return@forEach
                }
                if (sample.presentationTimeUs <= durationUs) {
                    info.set(0, sample.bytes.size, sample.presentationTimeUs, 0)
                    muxer.writeSampleData(outAudio, ByteBuffer.wrap(sample.bytes), info)
                }
            }
        } catch (error: Throwable) {
            primaryFailure = error
            throw error
        } finally {
            var closeFailure: Throwable? = null
            if (muxerStarted) {
                try {
                    muxer.stop()
                } catch (closeError: Throwable) {
                    closeFailure = closeError
                }
            }
            try {
                muxer.release()
            } catch (closeError: Throwable) {
                if (closeFailure == null) closeFailure = closeError else closeFailure.addSuppressed(closeError)
            }
            try {
                extractor.release()
            } catch (closeError: Throwable) {
                if (closeFailure == null) closeFailure = closeError else closeFailure.addSuppressed(closeError)
            }
            if (closeFailure != null) {
                if (primaryFailure != null) primaryFailure.addSuppressed(closeFailure) else throw closeFailure
            }
        }
    }

    private data class EncodedSample(
        val bytes: ByteArray,
        val presentationTimeUs: Long,
        val flags: Int,
    )
}

/** Pure PCM resampling and 10ms boundary fade, decoupled from Android codecs. */
object PcmAudioFade {
    const val FADE_MS = 10L

    fun resampleAndFade(
        input: ShortArray,
        sourceRate: Int,
        targetRate: Int,
        fadeMs: Long = FADE_MS,
    ): ShortArray {
        require(sourceRate > 0 && targetRate > 0) { "invalid sample rate" }
        if (input.isEmpty()) return input
        val ratio = sourceRate.toDouble() / targetRate.toDouble()
        val outputSize = maxOf(1, (input.size / ratio).toInt())
        val fadeFrames = (targetRate * fadeMs / 1000L).toInt().coerceAtMost(outputSize / 2)
        return ShortArray(outputSize) { index ->
            val position = index * ratio
            val low = position.toInt().coerceIn(0, input.size - 1)
            val high = (low + 1).coerceIn(0, input.size - 1)
            val fraction = position - low
            val value = input[low] * (1.0 - fraction) + input[high] * fraction
            val gain = when {
                fadeFrames <= 0 -> 1.0
                index < fadeFrames -> index.toDouble() / fadeFrames
                index >= outputSize - fadeFrames -> (outputSize - 1 - index).toDouble() / fadeFrames
                else -> 1.0
            }
            (value * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }
}
