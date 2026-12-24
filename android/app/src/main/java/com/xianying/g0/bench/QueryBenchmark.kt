package com.xianying.g0.bench

import com.xianying.g0.EvidenceRecorder
import com.xianying.g0.EvidenceResult
import com.xianying.g0.model.CachedPromptLookup
import com.xianying.g0.model.EmbeddingProvider
import java.nio.file.Path

enum class QueryMode {
    DYNAMIC_PROMPT,
    CACHED_PROMPT,
}

data class QueryBenchmarkOutcome(
    val mode: QueryMode,
    val queryVector: FloatArray,
    val results: List<RetrievalResult>,
    val evidencePath: Path,
)

class QueryBenchmark(
    private val provider: EmbeddingProvider,
    private val cachedPrompts: CachedPromptLookup,
    private val index: List<IndexedVector>,
    private val recorder: EvidenceRecorder,
) {
    fun measure(
        mode: QueryMode,
        sampleIndex: Int,
        caseId: String,
        prompt: String? = null,
        themeKey: String? = null,
        topK: Int = 12,
    ): QueryBenchmarkOutcome {
        recorder.start(caseId)
        try {
            val queryVector = when (mode) {
                QueryMode.DYNAMIC_PROMPT -> provider.embedText(
                    requireNotNull(prompt) { "dynamic mode requires prompt" }
                )
                QueryMode.CACHED_PROMPT -> cachedPrompts.lookup(
                    requireNotNull(themeKey) { "cached mode requires themeKey" }
                )
            }
            val results = WeightedRetriever.retrieve(queryVector, index, topK)
            val path = recorder.stop(
                EvidenceResult(
                    sampleIndex = sampleIndex,
                    caseId = caseId,
                    metric = "query.service.latency",
                    metricType = "latency",
                    unit = "ms",
                    value = null,
                    success = true,
                    errorCode = null,
                )
            )
            return QueryBenchmarkOutcome(mode, queryVector, results, path)
        } catch (error: Exception) {
            try {
                recorder.stop(
                    EvidenceResult(
                        sampleIndex = sampleIndex,
                        caseId = caseId,
                        metric = "query.service.latency",
                        metricType = "latency",
                        unit = "ms",
                        value = null,
                        success = false,
                        errorCode = "QUERY_FAILED",
                    )
                )
            } catch (evidenceError: Exception) {
                error.addSuppressed(evidenceError)
            }
            throw error
        }
    }
}
