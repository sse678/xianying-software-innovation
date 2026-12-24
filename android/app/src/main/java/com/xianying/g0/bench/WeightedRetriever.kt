package com.xianying.g0.bench

import kotlin.math.sqrt

data class RetrievalResult(
    val record: IndexedVector,
    val semanticScore: Float,
    val score: Float,
)

object WeightedRetriever {
    private const val SEMANTIC_WEIGHT = 0.65f
    private const val TIME_WEIGHT = 0.20f
    private const val QUALITY_WEIGHT = 0.15f
    private const val CANDIDATE_LIMIT = 200
    private const val MMR_LAMBDA = 0.7f

    fun retrieve(
        queryVector: FloatArray,
        index: List<IndexedVector>,
        topK: Int = 12,
    ): List<RetrievalResult> {
        require(queryVector.isNotEmpty()) { "query vector must not be empty" }
        require(isUnitVector(queryVector)) { "query vector must be L2 normalized" }
        require(topK > 0) { "topK must be positive" }

        val candidates = index.map { record ->
            val semantic = record.dot(queryVector)
            val score = SEMANTIC_WEIGHT * semantic +
                TIME_WEIGHT * record.timeScore +
                QUALITY_WEIGHT * record.qualityScore
            RetrievalResult(record, semantic, score)
        }.sortedWith(
            compareByDescending<RetrievalResult> { it.score }
                .thenBy { it.record.recordId }
        ).take(CANDIDATE_LIMIT)

        require(topK <= candidates.size) { "topK exceeds candidate count" }
        val selected = ArrayList<RetrievalResult>(topK)
        val remaining = candidates.toMutableList()
        while (selected.size < topK) {
            val next = remaining.maxWithOrNull(
                compareBy<RetrievalResult> { candidate ->
                    val maxSimilarity = selected.maxOfOrNull { chosen ->
                        candidate.record.dot(chosen.record.vector)
                    } ?: 0f
                    MMR_LAMBDA * candidate.score -
                        (1f - MMR_LAMBDA) * maxSimilarity
                }.thenByDescending { it.score }
                    .thenByDescending { it.record.recordId }
            ) ?: error("no retrieval candidate available")
            selected += next
            remaining.remove(next)
        }
        return selected
    }

    private fun isUnitVector(vector: FloatArray): Boolean {
        val norm = sqrt(vector.sumOf { (it * it).toDouble() })
        return norm.isFinite() && kotlin.math.abs(norm - 1.0) <= 1e-4
    }
}
