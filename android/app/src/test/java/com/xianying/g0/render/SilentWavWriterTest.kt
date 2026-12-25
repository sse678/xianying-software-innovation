package com.xianying.g0.render

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SilentWavWriterTest {

    private fun write(durationMs: Long, sampleRate: Int = 48000, channels: Int = 1): ByteArray {
        val out = ByteArrayOutputStream()
        SilentWavWriter.write(out, durationMs, sampleRate, channels)
        return out.toByteArray()
    }

    private fun le(bytes: ByteArray): ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    @Test
    fun headerFieldsAreValidPcm() {
        val bytes = write(5000)
        assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(bytes, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(bytes, 12, 4, Charsets.US_ASCII))
        val buf = le(bytes)
        assertEquals(16, buf.getInt(16))
        assertEquals(1, buf.getShort(20).toInt())
        assertEquals(1, buf.getShort(22).toInt())
        assertEquals(48000, buf.getInt(24))
        assertEquals(96000, buf.getInt(28))
        assertEquals(2, buf.getShort(32).toInt())
        assertEquals(16, buf.getShort(34).toInt())
        assertEquals("data", String(bytes, 36, 4, Charsets.US_ASCII))
    }

    @Test
    fun riffAndDataSizesMatchDuration() {
        val bytes = write(5000)
        val buf = le(bytes)
        assertEquals(480000, buf.getInt(40))
        assertEquals(480036, buf.getInt(4))
        assertEquals(480044, bytes.size)
    }

    @Test
    fun samplesAreAllZero() {
        val bytes = write(1000)
        for (i in 44 until bytes.size) assertEquals(0, bytes[i].toInt())
    }

    @Test
    fun stereoDoublesByteRateAndData() {
        val bytes = write(1000, channels = 2)
        val buf = le(bytes)
        assertEquals(2, buf.getShort(22).toInt())
        assertEquals(192000, buf.getInt(28))
        assertEquals(4, buf.getShort(32).toInt())
        assertEquals(192000, buf.getInt(40))
    }

    @Test
    fun sampleCountRoundsToNearest() {
        assertEquals(240000L, SilentWavWriter.sampleCount(5000, 48000))
        assertEquals(239184L, SilentWavWriter.sampleCount(4983, 48000))
    }

    @Test
    fun rejectsInvalidArguments() {
        assertThrows(IllegalArgumentException::class.java) { write(0) }
        assertThrows(IllegalArgumentException::class.java) { write(-5) }
        assertThrows(IllegalArgumentException::class.java) { write(1000, sampleRate = 0) }
        assertThrows(IllegalArgumentException::class.java) { write(1000, channels = 3) }
    }
}
