package com.xianying.g0.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PtsOffsetPlannerTest {

    @Test
    fun zeroFramesIsZero() {
        assertEquals(0L, PtsOffsetPlanner.offsetUs(0))
    }

    @Test
    fun oneSecondIsExact() {
        assertEquals(1_000_000L, PtsOffsetPlanner.offsetUs(30))
    }

    @Test
    fun singleFrameUsesIntegerMicroseconds() {
        assertEquals(33_333L, PtsOffsetPlanner.offsetUs(1))
    }

    @Test
    fun thirtySecondsHasNoDrift() {
        assertEquals(30_000_000L, PtsOffsetPlanner.offsetUs(900))
    }

    @Test
    fun offsetsAreStrictlyIncreasing() {
        var prev = -1L
        for (frames in 0L..900L) {
            val value = PtsOffsetPlanner.offsetUs(frames)
            assertTrue(value > prev)
            prev = value
        }
    }

    @Test
    fun cumulativeMatchesSixFiveSecondSegments() {
        var frames = 0L
        for (i in 0 until 6) {
            assertEquals(i * 5_000_000L, PtsOffsetPlanner.offsetUs(frames))
            frames += 150
        }
    }

    @Test
    fun rejectsNegativeFrames() {
        assertThrows(IllegalArgumentException::class.java) { PtsOffsetPlanner.offsetUs(-1) }
    }

    @Test
    fun rejectsInvalidFps() {
        assertThrows(IllegalArgumentException::class.java) { PtsOffsetPlanner.offsetUs(30, fps = 0) }
    }
}
