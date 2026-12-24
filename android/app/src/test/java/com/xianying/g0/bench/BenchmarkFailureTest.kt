package com.xianying.g0.bench

import android.graphics.Bitmap
import com.xianying.g0.EvidenceContext
import com.xianying.g0.EvidenceRecorder
import com.xianying.g0.MonotonicClock
import com.xianying.g0.WallClock
import com.xianying.g0.model.CachedPromptLookup
import com.xianying.g0.model.EmbeddingProvider
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.Instant

class BenchmarkFailureTest {
    private class FixedClock : MonotonicClock {
        var nanos = 1_000_000_000L
        override fun elapsedNanos(): Long = nanos
    }

    private class FixedWallClock : WallClock {
        override fun nowUtc(): Instant = Instant.parse("2026-12-23T10:00:00.000Z")
    }

    private object FailingProvider : EmbeddingProvider {
        override fun embedImage(bitmap: Bitmap): FloatArray =
            throw IllegalStateException("image failed")

        override fun embedText(prompt: String): FloatArray =
            throw IllegalStateException("text failed")
    }

    private object EmptyCache : CachedPromptLookup {
        override fun lookup(themeKey: String): FloatArray =
            throw IllegalStateException("cache failed")

        override fun prompt(themeKey: String): String? = null
    }

    private fun recorder(directory: java.nio.file.Path): EvidenceRecorder =
        EvidenceRecorder(
            outputDirectory = directory,
            runId = "failure-run",
            context = EvidenceContext(
                gate = "G0-03",
                deviceSlot = "D1",
                buildSha = "a".repeat(64),
                appVersion = "0.1.0-g0",
                cacheState = "WARM",
                thermalState = "NORMAL",
                modelSha = "b".repeat(64),
                corpusSha = "c".repeat(64),
                configSha = "d".repeat(64),
            ),
            clock = FixedClock(),
            wallClock = FixedWallClock(),
        )

    @Test
    fun queryFailureWritesFailureEvidenceAndReleasesSample() {
        val directory = Files.createTempDirectory("query-failure")
        val recorder = recorder(directory)
        val benchmark = QueryBenchmark(FailingProvider, EmptyCache, emptyList(), recorder)

        assertThrows(IllegalStateException::class.java) {
            benchmark.measure(QueryMode.DYNAMIC_PROMPT, 0, "query-fail", prompt = "test")
        }

        val files = Files.list(directory).use { it.toList() }
        assertTrue(files.size == 1)
        val json = Files.readAllLines(files.single()).single()
        assertTrue(json.contains("\"success\":false"))
        assertTrue(json.contains("\"errorCode\":\"QUERY_FAILED\""))
        recorder.start("next-sample")
    }

    @Test
    fun imageLoaderFailureWritesFailureEvidenceAndReleasesSample() {
        val directory = Files.createTempDirectory("image-failure")
        val recorder = recorder(directory)
        val benchmark = ImageEncodingBenchmark(FailingProvider, recorder)

        assertThrows(IllegalStateException::class.java) {
            benchmark.measure(0, "image-fail") {
                throw IllegalStateException("decode failed")
            }
        }

        val files = Files.list(directory).use { it.toList() }
        val json = Files.readAllLines(files.single()).single()
        assertTrue(json.contains("\"success\":false"))
        assertTrue(json.contains("\"errorCode\":\"IMAGE_ENCODE_FAILED\""))
        recorder.start("next-sample")
    }
}
