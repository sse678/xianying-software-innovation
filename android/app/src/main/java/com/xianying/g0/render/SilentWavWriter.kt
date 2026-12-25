package com.xianying.g0.render

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Generates a silent PCM WAV track for the photo SILENT_AAC audio policy. */
object SilentWavWriter {

    private const val HEADER_BYTES = 44
    private const val BITS_PER_SAMPLE = 16

    fun sampleCount(durationMs: Long, sampleRate: Int): Long {
        require(durationMs > 0) { "invalid duration" }
        require(sampleRate > 0) { "invalid sample rate" }
        return Math.round(durationMs * sampleRate / 1000.0)
    }

    fun write(out: OutputStream, durationMs: Long, sampleRate: Int = 48000, channels: Int = 1) {
        require(channels in 1..2) { "invalid channel count" }
        val samples = sampleCount(durationMs, sampleRate)
        val blockAlign = channels * BITS_PER_SAMPLE / 8
        val dataBytes = samples * blockAlign
        require(dataBytes <= Int.MAX_VALUE - HEADER_BYTES) { "track too long" }
        val header = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt((dataBytes + HEADER_BYTES - 8).toInt())
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1)
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(sampleRate * blockAlign)
        header.putShort(blockAlign.toShort())
        header.putShort(BITS_PER_SAMPLE.toShort())
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataBytes.toInt())
        out.write(header.array())
        val silence = ByteArray(8192)
        var remaining = dataBytes
        while (remaining > 0) {
            val chunk = minOf(remaining, silence.size.toLong()).toInt()
            out.write(silence, 0, chunk)
            remaining -= chunk
        }
    }
}
