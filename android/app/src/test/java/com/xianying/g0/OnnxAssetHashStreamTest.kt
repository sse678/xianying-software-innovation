package com.xianying.g0

import com.xianying.g0.model.OnnxMobileClipProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.security.MessageDigest
import kotlin.random.Random

class OnnxAssetHashStreamTest {
    @Test
    fun streamingShaMatchesJdkMessageDigestOnLargePayload() {
        val bytes = Random(42).nextBytes(5 * 1024 * 1024 + 137)
        val expected = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        assertEquals(expected, OnnxMobileClipProvider.sha256Hex(ByteArrayInputStream(bytes)))
    }

    @Test
    fun streamingShaHandlesTinyFragmentedReads() {
        val bytes = Random(7).nextBytes(65_537)
        val expected = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        val fragmented: InputStream = object : FilterInputStream(ByteArrayInputStream(bytes)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, minOf(len, 97))
        }
        assertEquals(expected, OnnxMobileClipProvider.sha256Hex(fragmented))
    }

    @Test
    fun singleBitTamperChangesStreamHash() {
        val a = ByteArray(1024) { it.toByte() }
        val b = a.clone().also { it[512] = (it[512].toInt() xor 0x01).toByte() }
        assertNotEquals(
            OnnxMobileClipProvider.sha256Hex(ByteArrayInputStream(a)),
            OnnxMobileClipProvider.sha256Hex(ByteArrayInputStream(b)),
        )
    }
}
