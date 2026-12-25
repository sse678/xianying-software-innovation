package com.xianying.beta.domain.retrieval

import com.xianying.beta.domain.model.MediaAsset
import com.xianying.beta.domain.model.TimeRange
import kotlin.math.sqrt

data class RetrievalConfig(
    val semanticWeight: Float = 0.65f,
    val timeWeight: Float = 0.20f,
    val qualityWeight: Float = 0.15f,
    val candidateLimit: Int = 200,
    val mmrLambda: Float = 0.7f,
    val topK: Int = 12,
    val version: String = "retrieval-v1",
)

data class ScoredAsset(val assetId: String, val score: Float, val semanticScore: Float)

class RetrievalService(private val config: RetrievalConfig = RetrievalConfig()) {

    private data class Candidate(
        val assetId: String,
        val score: Float,
        val semanticScore: Float,
        val unitVector: FloatArray,
    )

    fun retrieve(
        queryVectors: List<FloatArray>,
        assets: List<MediaAsset>,
        vectors: Map<String, FloatArray>,
        timeRange: TimeRange?,
        topK: Int = config.topK,
    ): List<ScoredAsset> {
        if (queryVectors.isEmpty() || assets.isEmpty() || topK <= 0) return emptyList()
        val queries = queryVectors.mapNotNull { normalize(it) }
        if (queries.isEmpty()) return emptyList()

        val candidates = assets.mapNotNull { asset ->
            val unit = vectors[asset.id]?.let { normalize(it) } ?: return@mapNotNull null
            val semantic = queries.maxOf { cosine(it, unit) }.coerceAtLeast(0f)
            val score = config.semanticWeight * semantic +
                config.timeWeight * timeScore(asset.dateMs, timeRange) +
                config.qualityWeight * asset.qualityScore
            Candidate(asset.id, score, semantic, unit)
        }
        val limited = candidates
            .sortedWith(compareByDescending<Candidate> { it.score }.thenBy { it.assetId })
            .take(config.candidateLimit)

        val selected = mutableListOf<Candidate>()
        val remaining = limited.toMutableList()
        while (remaining.isNotEmpty() && selected.size < topK) {
            val best = remaining
                .sortedWith(
                    compareByDescending<Candidate> { mmrScore(it, selected) }.thenBy { it.assetId },
                )
                .first()
            selected.add(best)
            remaining.remove(best)
        }
        return selected.map { ScoredAsset(it.assetId, it.score, it.semanticScore) }
    }

    private fun mmrScore(candidate: Candidate, selected: List<Candidate>): Float {
        val redundancy = if (selected.isEmpty()) {
            0f
        } else {
            selected.maxOf { cosine(it.unitVector, candidate.unitVector) }.coerceAtLeast(0f)
        }
        return config.mmrLambda * candidate.score - (1f - config.mmrLambda) * redundancy
    }

    private fun timeScore(dateMs: Long, range: TimeRange?): Float {
        if (range == null) return 1f
        if (dateMs in range.startMs..range.endMs) return 1f
        val outsideMs = if (dateMs < range.startMs) range.startMs - dateMs else dateMs - range.endMs
        val daysOutside = outsideMs.toFloat() / DAY_MS
        return (1f - daysOutside / 365f).coerceAtLeast(0f)
    }

    private fun normalize(vector: FloatArray): FloatArray? {
        var norm = 0f
        for (value in vector) norm += value * value
        if (norm <= 0f) return null
        val scale = sqrt(norm)
        return FloatArray(vector.size) { vector[it] / scale }
    }

    private fun cosine(unitA: FloatArray, unitB: FloatArray): Float {
        if (unitA.size != unitB.size) return 0f
        var dot = 0f
        for (i in unitA.indices) dot += unitA[i] * unitB[i]
        return dot
    }

    private companion object {
        const val DAY_MS = 86_400_000f
    }
}
