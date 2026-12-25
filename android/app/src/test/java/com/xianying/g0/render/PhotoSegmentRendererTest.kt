package com.xianying.g0.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PhotoSegmentRendererTest {

    // ---- Reuse contract: reuse only when key is verified AND file present ----
    @Test
    fun reuseRequiresVerifiedKey() {
        assertFalse(shouldReuseClip(exists = true, cacheKey = "k", reusableKeys = emptySet()))
    }

    @Test
    fun reusesWhenKeyVerifiedAndFilePresent() {
        assertTrue(shouldReuseClip(exists = true, cacheKey = "k", reusableKeys = setOf("k")))
    }

    @Test
    fun notReuseWhenKeyVerifiedButFileMissing() {
        assertFalse(shouldReuseClip(exists = false, cacheKey = "k", reusableKeys = setOf("k")))
    }

    @Test
    fun notReuseWhenFilePresentButKeyNotVerified() {
        assertFalse(shouldReuseClip(exists = true, cacheKey = "k", reusableKeys = setOf("other")))
    }

    // ---- Fallback cleanup: only clips rendered this call are deleted ----
    @Test
    fun fallbackCleanupDeletesOnlyRenderedClips() {
        val dir = Files.createTempDirectory("render-test").toFile()
        val rendered = File(dir, "rendered.mp4").apply { createNewFile() }
        val reused = File(dir, "reused.mp4").apply { createNewFile() }
        val survivors = cleanUpRenderedClips(listOf(rendered))
        assertTrue(survivors.isEmpty())
        assertFalse(rendered.exists())
        assertTrue(reused.exists())
    }

    // ---- Reason sanitization: never leak drive letter / absolute path / url ----
    @Test
    fun stripsWindowsDrivePath() {
        val reason = sanitizeFallbackReason(IllegalStateException("Cannot open C:\\Users\\ZR\\secret.mp4"))
        assertFalse(reason.contains("C:"))
        assertFalse(reason.contains("\\"))
        assertTrue(reason.isNotEmpty())
    }

    @Test
    fun stripsUnixAbsolutePath() {
        val reason = sanitizeFallbackReason(RuntimeException("failed to load /private/var/mobileclip.onnx"))
        assertFalse(reason.contains("/private"))
        assertFalse(reason.contains("mobileclip.onnx"))
        assertTrue(reason.isNotEmpty())
    }

    @Test
    fun stripsModelUrl() {
        val reason = sanitizeFallbackReason(RuntimeException("download https://example.com/model.onnx failed"))
        assertFalse(reason.contains("http"))
        assertFalse(reason.contains("://"))
        assertTrue(reason.isNotEmpty())
    }

    @Test
    fun blankMessageFallsBackToClassName() {
        assertEquals("IllegalStateException", sanitizeFallbackReason(IllegalStateException("   ")))
    }

    @Test
    fun reasonIsBoundedLength() {
        val reason = sanitizeFallbackReason(RuntimeException("x".repeat(500)))
        assertTrue(reason.length <= 64)
    }
}
