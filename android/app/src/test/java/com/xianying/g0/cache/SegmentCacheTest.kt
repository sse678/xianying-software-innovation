package com.xianying.g0.cache

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SegmentCacheTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val specHash = "a".repeat(64)
    private val captionHash = "b".repeat(64)

    private fun key(
        revision: String = "rev-1",
        asset: String = "asset-1",
        inMs: Long = 0L,
        outMs: Long = 5000L,
        caption: String = captionHash,
    ): SegmentCacheKey = SegmentCacheKey(revision, asset, inMs, outMs, specHash, caption)

    private fun clip(content: String): File =
        folder.newFile().apply { writeText(content) }

    @Test
    fun sameKeyReusesCachedSegment() {
        val cache = SegmentCache(folder.newFolder())
        val original = clip("cached-clip-bytes")
        val entry = cache.put(key(), original)

        val reused = cache.verify(key())

        assertNotNull(reused)
        assertEquals(entry.sha256, reused!!.sha256)
        assertEquals(entry.length, reused.length)
        assertEquals("cached-clip-bytes", reused.file.readText())
    }

    @Test
    fun captionChangeInvalidatesCache() {
        val cache = SegmentCache(folder.newFolder())
        cache.put(key(), clip("with-caption-a"))

        val changed = key(caption = "c".repeat(64))

        assertNull(cache.verify(changed))
    }

    @Test
    fun durationChangeInvalidatesCache() {
        val cache = SegmentCache(folder.newFolder())
        cache.put(key(), clip("five-seconds"))

        assertNull(cache.verify(key(outMs = 6000L)))
    }

    @Test
    fun corruptedFileFailsLengthAndSha256Check() {
        val cache = SegmentCache(folder.newFolder())
        val entry = cache.put(key(), clip("original-bytes"))
        entry.file.writeText("tampered-bytes-extra")

        assertNull(cache.verify(key()))
        assertNull(cache.verify(key()))
    }

    @Test
    fun atomicRegistrationDoesNotPublishPartialEntry() {
        val cache = SegmentCache(folder.newFolder())
        val missing = File(folder.root, "does-not-exist.mp4")

        assertThrows(IllegalArgumentException::class.java) {
            cache.put(key(), missing)
        }
        assertEquals(0, folder.root.listFiles { it.isFile && it.name.endsWith(".meta") }?.size ?: 0)
        assertEquals(0, folder.root.listFiles { it.isFile && it.name.endsWith(".mp4") }?.size ?: 0)
    }

    @Test
    fun putIfAbsentCallsProducerOnlyOnCacheMiss() {
        val cache = SegmentCache(folder.newFolder())
        var produced = 0
        val producer: (File) -> Unit = {
            produced++
            it.writeText("produced-clip")
        }

        val first = cache.putIfAbsent(key(), producer)
        val second = cache.putIfAbsent(key(), producer)

        assertEquals(1, produced)
        assertEquals(first.file.absolutePath, second.file.absolutePath)
        assertTrue(second.sha256.matches(Regex("^[0-9a-f]{64}$")))
    }

    @Test
    fun concurrentPutIfAbsentProducesClipOnceAndSharesEntry() {
        val cache = SegmentCache(folder.newFolder())
        val produced = java.util.concurrent.atomic.AtomicInteger(0)
        val producer: (File) -> Unit = {
            produced.incrementAndGet()
            Thread.sleep(20)
            it.writeText("concurrent-clip")
        }
        val threads = (0 until 4).map {
            Thread { cache.putIfAbsent(key(), producer) }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }

        assertEquals(1, produced.get())
        assertNotNull(cache.verify(key()))
    }

    @Test
    fun streamedSha256MatchesByteDigestForLargeFile() {
        val payload = ByteArray(300_000) { (it % 251).toByte() }
        val file = folder.newFile().apply { writeBytes(payload) }

        assertEquals(Hashes.sha256Hex(payload), Hashes.sha256Hex(file))
    }
}
