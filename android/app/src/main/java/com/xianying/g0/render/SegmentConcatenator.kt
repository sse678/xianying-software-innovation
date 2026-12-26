package com.xianying.g0.render

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * Sample-level concatenation of rendered clips via MediaMuxer. PTS offsets come
 * from cumulative frame counts so joins stay frame exact without drift.
 *
 * Strictness contract (G0-05 / P0-16): non-monotonic source PTS raises
 * PTS_NON_MONOTONIC instead of being silently rewritten, mismatched segment
 * track formats raise SEGMENT_FORMAT_MISMATCH, and muxer.stop()/release()
 * failures propagate so a corrupt MP4 is never reported as success.
 */
object SegmentConcatenator {

    data class SegmentInput(val file: File, val frameCount: Long)

    fun concatenate(segments: List<SegmentInput>, outputFile: File) {
        require(segments.isNotEmpty()) { "empty concatenation" }
        require(segments.all { it.frameCount > 0 }) { "invalid frame count" }
        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var started = false
        var primaryFailure: Throwable? = null
        try {
            var videoTrack = -1
            var audioTrack = -1
            var videoFormat: MediaFormat? = null
            var audioFormat: MediaFormat? = null
            var cumulativeFrames = 0L
            var lastVideoPts = -1L
            var lastAudioPts = -1L
            val buffer = ByteBuffer.allocate(2 shl 20)
            val info = MediaCodec.BufferInfo()
            for (segment in segments) {
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(segment.file.absolutePath)
                    var extractorVideo = -1
                    var extractorAudio = -1
                    for (i in 0 until extractor.trackCount) {
                        val format = extractor.getTrackFormat(i)
                        val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                        when {
                            mime.startsWith("video/") && extractorVideo < 0 -> {
                                extractorVideo = i
                                val first = videoFormat
                                if (first == null) {
                                    videoFormat = format
                                    videoTrack = muxer.addTrack(format)
                                } else if (!sameTrackFormat(first, format)) {
                                    throw IllegalStateException("SEGMENT_FORMAT_MISMATCH")
                                }
                            }
                            mime.startsWith("audio/") && extractorAudio < 0 -> {
                                extractorAudio = i
                                val first = audioFormat
                                if (first == null) {
                                    audioFormat = format
                                    audioTrack = muxer.addTrack(format)
                                } else if (!sameTrackFormat(first, format)) {
                                    throw IllegalStateException("SEGMENT_FORMAT_MISMATCH")
                                }
                            }
                        }
                    }
                    check(videoTrack >= 0 && audioTrack >= 0) { "MISSING_TRACK" }
                    if (extractorVideo < 0 || extractorAudio < 0) {
                        throw IllegalStateException("MISSING_TRACK")
                    }
                    if (!started) {
                        muxer.start()
                        started = true
                    }
                    val offsetUs = PtsOffsetPlanner.offsetUs(cumulativeFrames)
                    if (extractorVideo >= 0) {
                        lastVideoPts = copyTrack(extractor, extractorVideo, videoTrack, muxer, buffer, info, offsetUs, lastVideoPts)
                    }
                    if (extractorAudio >= 0) {
                        lastAudioPts = copyTrack(extractor, extractorAudio, audioTrack, muxer, buffer, info, offsetUs, lastAudioPts)
                    }
                    cumulativeFrames += segment.frameCount
                } finally {
                    extractor.release()
                }
            }
        } catch (error: Throwable) {
            primaryFailure = error
            throw error
        } finally {
            var closeFailure: Throwable? = null
            if (started) {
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
            if (closeFailure != null) {
                if (primaryFailure != null) primaryFailure.addSuppressed(closeFailure) else throw closeFailure
            }
        }
    }

    private fun sameTrackFormat(expected: MediaFormat, actual: MediaFormat): Boolean {
        if (expected.getString(MediaFormat.KEY_MIME) != actual.getString(MediaFormat.KEY_MIME)) return false
        for (key in listOf(
            MediaFormat.KEY_WIDTH,
            MediaFormat.KEY_HEIGHT,
            MediaFormat.KEY_SAMPLE_RATE,
            MediaFormat.KEY_CHANNEL_COUNT,
        )) {
            val expectedHas = expected.containsKey(key)
            val actualHas = actual.containsKey(key)
            if (expectedHas != actualHas) return false
            if (expectedHas && expected.getInteger(key) != actual.getInteger(key)) return false
        }
        for (key in listOf("csd-0", "csd-1")) {
            val expectedBytes = expected.getByteBuffer(key)?.let(::copyBytes)
            val actualBytes = actual.getByteBuffer(key)?.let(::copyBytes)
            if ((expectedBytes == null) != (actualBytes == null)) return false
            if (expectedBytes != null && !expectedBytes.contentEquals(actualBytes)) return false
        }
        if (optionalInt(expected, MediaFormat.KEY_FRAME_RATE) != optionalInt(actual, MediaFormat.KEY_FRAME_RATE)) {
            return false
        }
        if (optionalInt(expected, MediaFormat.KEY_AAC_PROFILE) != optionalInt(actual, MediaFormat.KEY_AAC_PROFILE)) {
            return false
        }
        return true
    }

    private fun optionalInt(format: MediaFormat, key: String): Int? =
        if (format.containsKey(key)) format.getInteger(key) else null

    private fun copyBytes(buffer: ByteBuffer): ByteArray {
        val duplicate = buffer.duplicate()
        val bytes = ByteArray(duplicate.remaining())
        duplicate.get(bytes)
        return bytes
    }

    private fun copyTrack(
        extractor: MediaExtractor,
        extractorTrack: Int,
        muxerTrack: Int,
        muxer: MediaMuxer,
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo,
        offsetUs: Long,
        previousPts: Long,
    ): Long {
        extractor.selectTrack(extractorTrack)
        extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        var lastPts = previousPts
        while (true) {
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) break
            val sampleFlags = extractor.sampleFlags
            if (sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0) {
                extractor.advance()
                continue
            }
            val pts = extractor.sampleTime + offsetUs
            if (pts <= lastPts) {
                throw IllegalStateException("PTS_NON_MONOTONIC")
            }
            val codecFlags = if (sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            info.set(0, size, pts, codecFlags)
            muxer.writeSampleData(muxerTrack, buffer, info)
            lastPts = pts
            extractor.advance()
        }
        extractor.unselectTrack(extractorTrack)
        return lastPts
    }
}
