package com.xianying.g0.render

enum class AudioPolicy { VIDEO_ORIGINAL, SILENT_AAC }

data class SubtitleWindow(val startMs: Long, val endMs: Long)

object AudioTimelinePolicy {

    fun policyFor(isVideo: Boolean): AudioPolicy =
        if (isVideo) AudioPolicy.VIDEO_ORIGINAL else AudioPolicy.SILENT_AAC

    fun silentTrackDurationMs(videoDurationMs: Long): Long = videoDurationMs

    fun frameAlignedMs(timeMs: Long, fps: Int = SegmentSpec.FPS): Long {
        val frames = Math.round(timeMs * fps / 1000.0)
        return Math.round(frames * 1000.0 / fps)
    }

    fun subtitleWindow(shotStartMs: Long, shotEndMs: Long, fps: Int = SegmentSpec.FPS): SubtitleWindow {
        val start = frameAlignedMs(shotStartMs, fps)
        var end = frameAlignedMs(shotEndMs, fps)
        if (end <= start) end = frameAlignedMs(start + 1000L / fps + 1, fps)
        return SubtitleWindow(start, end)
    }

    fun validateComposition(durationsMs: List<Long>): List<String> {
        val violations = mutableListOf<String>()
        if (durationsMs.size !in 6..12) violations.add("SHOT_COUNT")
        if (durationsMs.any { it !in SegmentSpec.MIN_DURATION_MS..SegmentSpec.MAX_DURATION_MS }) {
            violations.add("SHOT_DURATION")
        }
        val total = durationsMs.sum()
        if (total !in 25_000L..35_000L) violations.add("TOTAL_DURATION")
        return violations
    }
}
