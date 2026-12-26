package com.xianying.g0.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PcmAudioFadeTest {

    @Test
    fun resamplesFrom44100To48000WithExpectedLength() {
        val input = ShortArray(4410) { 1000 }
        val output = PcmAudioFade.resampleAndFade(input, 44100, 48000)

        assertEquals(4800, output.size)
        assertTrue(output.all { abs(it.toInt()) <= 1000 })
    }

    @Test
    fun appliesTenMillisecondFadeAtBothBoundaries() {
        val input = ShortArray(48000) { 10_000 }
        val output = PcmAudioFade.resampleAndFade(input, 48000, 48000, fadeMs = 10)

        assertEquals(48000, output.size)
        assertEquals(0, output.first().toInt())
        assertEquals(0, output.last().toInt())
        val fadeFrames = 480
        assertEquals(10_000, output[fadeFrames].toInt())
        assertEquals(10_000, output[48000 - fadeFrames - 1].toInt())
    }

    @Test
    fun rejectsInvalidSampleRates() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            PcmAudioFade.resampleAndFade(shortArrayOf(1, 2), 0, 48000)
        }
    }
}
