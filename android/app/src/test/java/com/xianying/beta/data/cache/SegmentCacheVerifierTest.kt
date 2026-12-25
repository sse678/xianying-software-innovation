package com.xianying.beta.data.cache

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SegmentCacheVerifierTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun fileWith(name: String, content: ByteArray): File {
        val file = folder.newFile(name)
        file.writeBytes(content)
        return file
    }

    @Test
    fun verifyAcceptsMatchingSizeAndHash() {
        val content = "segment-bytes".toByteArray()
        val file = fileWith("ok.mp4", content)
        val sha = SegmentCacheVerifier.sha256(file)
        assertTrue(SegmentCacheVerifier.verify(file, content.size.toLong(), sha))
    }

    @Test
    fun verifyRejectsSizeMismatchHashMismatchAndMissing() {
        val content = "segment-bytes".toByteArray()
        val file = fileWith("bad.mp4", content)
        val sha = SegmentCacheVerifier.sha256(file)
        assertFalse(SegmentCacheVerifier.verify(file, content.size + 1L, sha))
        assertFalse(SegmentCacheVerifier.verify(file, content.size.toLong(), "0".repeat(64)))
        assertFalse(SegmentCacheVerifier.verify(File(folder.root, "missing.mp4"), content.size.toLong(), sha))
    }

    @Test
    fun moveVerifiedMovesAtomicallyOnSuccess() {
        val content = "final-video".toByteArray()
        val temp = fileWith("temp.mp4", content)
        val target = File(folder.root, "out/final.mp4")
        val sha = SegmentCacheVerifier.sha256(temp)
        assertTrue(SegmentCacheVerifier.moveVerified(temp, target, content.size.toLong(), sha))
        assertTrue(target.isFile)
        assertFalse(temp.exists())
        assertEquals("final-video", target.readText())
    }

    @Test
    fun moveVerifiedRejectsInvalidTempWithoutMoving() {
        val temp = fileWith("temp2.mp4", "corrupt".toByteArray())
        val target = File(folder.root, "out2/final.mp4")
        assertFalse(SegmentCacheVerifier.moveVerified(temp, target, 999L, "0".repeat(64)))
        assertFalse(target.exists())
        assertTrue(temp.isFile)
    }
}
