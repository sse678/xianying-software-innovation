package com.xianying.g0.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class AudioTimelinePolicyTest {

    @Test
    fun photoUsesSilentAacVideoKeepsOriginal() {
        assertEquals(AudioPolicy.SILENT_AAC, AudioTimelinePolicy.policyFor(isVideo = false))
        assertEquals(AudioPolicy.VIDEO_ORIGINAL, AudioTimelinePolicy.policyFor(isVideo = true))
    }

    @Test
    fun silentAudioDurationEqualsVideoDuration() {
        for (duration in listOf(1000L, 5000L, 30000L, 3333L)) {
            assertEquals(duration, AudioTimelinePolicy.silentTrackDurationMs(duration))
        }
    }

    @Test
    fun frameAlignmentErrorWithinOneFrame() {
        val frameMs = 1000.0 / SegmentSpec.FPS
        for (time in listOf(0L, 33L, 100L, 4999L, 5000L, 12345L)) {
            val aligned = AudioTimelinePolicy.frameAlignedMs(time)
            assertTrue("aligned=$aligned for time=$time", abs(aligned - time) <= frameMs + 1e-9)
            assertEquals(aligned, AudioTimelinePolicy.frameAlignedMs(aligned))
        }
        assertEquals(5000L, AudioTimelinePolicy.frameAlignedMs(5000L))
        assertEquals(0L, AudioTimelinePolicy.frameAlignedMs(0L))
    }

    @Test
    fun subtitleBoundaryErrorWithinOneFrame() {
        val frameMs = 1000.0 / SegmentSpec.FPS
        val window = AudioTimelinePolicy.subtitleWindow(4999L, 10001L)
        assertTrue(abs(window.startMs - 4999L) <= frameMs + 1e-9)
        assertTrue(abs(window.endMs - 10001L) <= frameMs + 1e-9)
        assertTrue(window.endMs > window.startMs)
    }

    @Test
    fun compositionRequiresSixToTwelveShots() {
        assertTrue("SHOT_COUNT" in AudioTimelinePolicy.validateComposition(List(5) { 5000L }))
        assertTrue("SHOT_COUNT" in AudioTimelinePolicy.validateComposition(List(13) { 2500L }))
        assertTrue(AudioTimelinePolicy.validateComposition(List(6) { 5000L }).isEmpty())
    }

    @Test
    fun compositionDurationConstraints() {
        assertTrue("SHOT_DURATION" in AudioTimelinePolicy.validateComposition(listOf(500L, 5000L, 5000L, 5000L, 5000L, 5000L)))
        assertTrue("TOTAL_DURATION" in AudioTimelinePolicy.validateComposition(List(6) { 2000L }))
        assertTrue("TOTAL_DURATION" in AudioTimelinePolicy.validateComposition(List(6) { 8000L }))
    }

    @Test
    fun segmentSpecRejectsInvalidDuration() {
        for (invalid in listOf(0L, 999L, 8001L, -5L)) {
            var threw = false
            try {
                SegmentSpec(invalid, "hash", "key")
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("duration=$invalid should throw", threw)
        }
        val spec = SegmentSpec(5000, "hash", "key")
        assertEquals(150L, spec.frameCount)
    }

    @Test
    fun subtitleLayoutStaysInSafeArea() {
        for (length in listOf(1, 8, 24)) {
            val layout = SubtitleGeometry.layout(length)
            assertTrue(layout.leftPx >= SubtitleGeometry.SIDE_MARGIN_PX)
            assertTrue(layout.rightPx <= SegmentSpec.WIDTH - SubtitleGeometry.SIDE_MARGIN_PX)
            assertTrue(layout.bottomPx <= SegmentSpec.HEIGHT - SubtitleGeometry.BOTTOM_MARGIN_PX)
            assertTrue(layout.topPx >= 0)
            assertTrue(layout.textSizePx in SubtitleGeometry.MIN_TEXT_SIZE_PX..SubtitleGeometry.MAX_TEXT_SIZE_PX)
            assertTrue(layout.rightPx > layout.leftPx)
            assertTrue(layout.bottomPx > layout.topPx)
        }
    }

    @Test
    fun longerTextShrinksButNeverBelowMinimum() {
        val short = SubtitleGeometry.layout(4)
        val long = SubtitleGeometry.layout(24)
        assertTrue(long.textSizePx <= short.textSizePx)
        assertTrue(long.textSizePx >= SubtitleGeometry.MIN_TEXT_SIZE_PX)
    }
}

