package com.xianying.beta.domain.retrieval

import com.xianying.beta.domain.model.TimeRange
import com.xianying.beta.domain.testAsset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RetrievalServiceTest {
    private val service = RetrievalService()
    private val day = 86_400_000L
    private val delta = 1e-4f

    @Test
    fun emptyInputsReturnEmpty() {
        assertTrue(service.retrieve(emptyList(), listOf(testAsset("a1", 0)), mapOf("a1" to floatArrayOf(1f, 0f)), null).isEmpty())
        assertTrue(service.retrieve(listOf(floatArrayOf(1f, 0f)), emptyList(), emptyMap(), null).isEmpty())
    }

    @Test
    fun semanticIsMaxCosineAcrossPrompts() {
        val result = service.retrieve(
            queryVectors = listOf(floatArrayOf(0f, 1f), floatArrayOf(1f, 0f)),
            assets = listOf(testAsset("a1", 0)),
            vectors = mapOf("a1" to floatArrayOf(1f, 0f)),
            timeRange = null,
        )
        assertEquals(1f, result[0].semanticScore, delta)
    }

    @Test
    fun negativeCosineClampedToZero() {
        val result = service.retrieve(
            queryVectors = listOf(floatArrayOf(1f, 0f)),
            assets = listOf(testAsset("a1", 0)),
            vectors = mapOf("a1" to floatArrayOf(-1f, 0f)),
            timeRange = null,
        )
        assertEquals(0f, result[0].semanticScore, delta)
    }

    @Test
    fun scoreWeightsWithoutTimeRange() {
        val result = service.retrieve(
            queryVectors = listOf(floatArrayOf(1f, 0f)),
            assets = listOf(testAsset("a1", 0, quality = 0.8f)),
            vectors = mapOf("a1" to floatArrayOf(1f, 0f)),
            timeRange = null,
        )
        assertEquals(0.65f + 0.20f + 0.15f * 0.8f, result[0].score, delta)
    }

    @Test
    fun timeDecayOutsideRange() {
        val range = TimeRange(10 * day, 20 * day, "test")
        val assets = listOf(
            testAsset("in", 15 * day),
            testAsset("near", 20 * day + 36.5.toLong() * day + 12 * 3_600_000L),
            testAsset("far", 20 * day + 400 * day),
        )
        val vectors = assets.associate { it.id to floatArrayOf(1f, 0f) }
        val result = service.retrieve(listOf(floatArrayOf(1f, 0f)), assets, vectors, range)
        val byId = result.associateBy { it.assetId }
        assertEquals(0.97f, byId.getValue("in").score, delta)
        assertEquals(0.95f, byId.getValue("near").score, delta)
        assertEquals(0.77f, byId.getValue("far").score, delta)
        assertEquals(listOf("in", "near", "far"), result.map { it.assetId })
    }

    @Test
    fun assetsWithoutVectorsExcluded() {
        val result = service.retrieve(
            queryVectors = listOf(floatArrayOf(1f, 0f)),
            assets = listOf(testAsset("a1", 0), testAsset("a2", 0)),
            vectors = mapOf("a1" to floatArrayOf(1f, 0f)),
            timeRange = null,
        )
        assertEquals(listOf("a1"), result.map { it.assetId })
    }

    @Test
    fun mmrPrefersDiversityOverDuplicate() {
        val assets = listOf(
            testAsset("a", 0, quality = 0.9f),
            testAsset("b", 0, quality = 0.5f),
            testAsset("c", 0, quality = 0.9f),
        )
        val vectors = mapOf(
            "a" to floatArrayOf(1f, 0f),
            "b" to floatArrayOf(1f, 0f),
            "c" to floatArrayOf(0.8f, 0.6f),
        )
        val result = service.retrieve(listOf(floatArrayOf(1f, 0f)), assets, vectors, null, topK = 2)
        assertEquals(listOf("a", "c"), result.map { it.assetId })
    }

    @Test
    fun tieBreakByIdAscending() {
        val assets = listOf(testAsset("a2", 0), testAsset("a1", 0))
        val vectors = assets.associate { it.id to floatArrayOf(1f, 0f) }
        val result = service.retrieve(listOf(floatArrayOf(1f, 0f)), assets, vectors, null, topK = 1)
        assertEquals(listOf("a1"), result.map { it.assetId })
    }

    @Test
    fun respectsCandidateLimit() {
        val limited = RetrievalService(RetrievalConfig(candidateLimit = 2))
        val assets = listOf(
            testAsset("a1", 0, quality = 0.9f),
            testAsset("a2", 0, quality = 0.8f),
            testAsset("a3", 0, quality = 0.7f),
        )
        val vectors = assets.associate { it.id to floatArrayOf(1f, 0f) }
        val result = limited.retrieve(listOf(floatArrayOf(1f, 0f)), assets, vectors, null, topK = 5)
        assertEquals(2, result.size)
        assertTrue(result.none { it.assetId == "a3" })
    }
}

