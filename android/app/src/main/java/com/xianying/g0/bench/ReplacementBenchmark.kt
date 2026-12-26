package com.xianying.g0.bench

import com.xianying.g0.EvidenceRecorder
import com.xianying.g0.EvidenceResult
import com.xianying.g0.cache.Hashes
import com.xianying.g0.render.ReplacementOutcome
import java.io.File
import kotlin.math.ceil

data class ReplacementTiming(
    val sampleIndex: Int,
    val durationMs: Double,
    val reusedSegments: Int,
    val success: Boolean,
    val errorCode: String?,
)

/**
 * G0-07 timing harness. Hot replacement is timed from confirmation to a
 * playable new MP4 published to MediaStore; cold replacement is reported
 * separately and never mixed with the 10-second hot threshold.
 */
object ReplacementBenchmark {
    const val HOT_SAMPLES = 10
    const val WARMUP_SAMPLES = 1
    const val HOT_P95_LIMIT_MS = 10_000.0

    fun p95Ms(values: List<Double>): Double? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val rank = maxOf(1, ceil(0.95 * sorted.size).toInt())
        return sorted[rank - 1]
    }

    suspend fun run(
        workDir: File,
        recorderFactory: (String) -> EvidenceRecorder,
        render: suspend (Int, File) -> ReplacementOutcome,
        onPublished: suspend (File) -> Unit = {},
        warmup: Boolean = true,
        samples: Int = HOT_SAMPLES,
    ): List<ReplacementTiming> {
        workDir.mkdirs()
        if (warmup) {
            val warmupOutput = File(workDir, "warmup-${System.currentTimeMillis()}.mp4")
            render(-1, warmupOutput)
        }
        val timings = mutableListOf<ReplacementTiming>()
        repeat(samples) { sampleIndex ->
            val caseId = "replacement-$sampleIndex"
            val recorder = recorderFactory(caseId)
            val output = File(workDir, "film-hot-$sampleIndex.mp4")
            require(!output.exists()) { "replacement output must not overwrite an existing film" }
            val startedNanos = System.nanoTime()
            recorder.start(caseId)
            try {
                val outcome = render(sampleIndex, output)
                if (outcome.usedCompositionFallback) {
                    throw IllegalStateException("COMPOSITION_FALLBACK: replacement fell back to whole-film re-render")
                }
                onPublished(outcome.outputFile)
                val outputSha = Hashes.sha256Hex(outcome.outputFile)
                val elapsed = (System.nanoTime() - startedNanos) / 1_000_000.0
                recorder.stop(
                    EvidenceResult(
                        sampleIndex = sampleIndex,
                        caseId = caseId,
                        metric = "render.replacement.hot.latency",
                        metricType = "latency",
                        unit = "ms",
                        value = null,
                        success = true,
                        errorCode = null,
                        outputSha = outputSha,
                    ),
                )
                timings += ReplacementTiming(
                    sampleIndex = sampleIndex,
                    durationMs = elapsed,
                    reusedSegments = outcome.reusedKeys.size,
                    success = true,
                    errorCode = null,
                )
            } catch (error: Exception) {
                val errorCode = if (error.message?.startsWith("COMPOSITION_FALLBACK") == true) {
                    "COMPOSITION_FALLBACK"
                } else {
                    "REPLACEMENT_FAILED"
                }
                try {
                    recorder.stop(
                        EvidenceResult(
                            sampleIndex = sampleIndex,
                            caseId = caseId,
                            metric = "render.replacement.hot.latency",
                            metricType = "latency",
                            unit = "ms",
                            value = null,
                            success = false,
                            errorCode = errorCode,
                        ),
                    )
                } catch (evidenceError: Exception) {
                    error.addSuppressed(evidenceError)
                }
                throw error
            }
        }
        return timings
    }
}
