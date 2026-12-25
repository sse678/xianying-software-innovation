package com.xianying.g0.render

/**
 * Computes concatenation PTS offsets from cumulative frame counts so rounding
 * never accumulates across segments (30 frames always equal exactly 1 second).
 */
object PtsOffsetPlanner {

    fun offsetUs(cumulativeFrames: Long, fps: Int = SegmentSpec.FPS): Long {
        require(cumulativeFrames >= 0) { "negative frame count" }
        require(fps > 0) { "invalid fps" }
        return cumulativeFrames * 1_000_000L / fps
    }
}
