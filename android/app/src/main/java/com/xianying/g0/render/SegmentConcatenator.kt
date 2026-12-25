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
 */
object SegmentConcatenator {

    data class SegmentInput(val file: File, val frameCount: Long)

    fun concatenate(segments: List<SegmentInput>, outputFile: File) {
        require(segments.isNotEmpty()) { "empty concatenation" }
        require(segments.all { it.frameCount > 0 }) { "invalid frame count" }
        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var started = false
        try {
            var videoTrack = -1
            var audioTrack = -1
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
                                if (videoTrack < 0) videoTrack = muxer.addTrack(format)
                            }
                            mime.startsWith("audio/") && extractorAudio < 0 -> {
                                extractorAudio = i
                                if (audioTrack < 0) audioTrack = muxer.addTrack(format)
                            }
                        }
                    }
                    check(videoTrack >= 0 && audioTrack >= 0) { "MISSING_TRACK" }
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
        } finally {
            if (started) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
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
            var pts = extractor.sampleTime + offsetUs
            if (pts <= lastPts) pts = lastPts + 1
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
