package com.xianying.g0.render

data class SegmentSpec(
    val durationMs: Long,
    val captionHash: String,
    val cacheKey: String,
) {
    init {
        require(durationMs in MIN_DURATION_MS..MAX_DURATION_MS) { "invalid segment duration" }
    }

    val frameCount: Long get() = durationMs * FPS / 1000

    companion object {
        const val WIDTH = 720
        const val HEIGHT = 1280
        const val FPS = 30
        const val VIDEO_CODEC = "H.264"
        const val AUDIO_CODEC = "AAC"
        const val AUDIO_SAMPLE_RATE = 48000
        const val MIN_DURATION_MS = 1000L
        const val MAX_DURATION_MS = 8000L

        /** 1 frame at 30fps in microseconds: BFD 表7-1 duration tolerance (≤1 frame). */
        const val FRAME_TOLERANCE_US = 33_333L
    }
}
