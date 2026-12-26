package com.xianying.g0.bench

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class PerformanceIndexTest {
    private fun normalized(values: FloatArray): FloatArray {
        val norm = sqrt(values.sumOf { (it * it).toDouble() }).toFloat()
        return FloatArray(values.size) { values[it] / norm }
    }

    private fun vectorForAsset(index: Int): FloatArray =
        normalized(
            FloatArray(PerformanceIndex.MODEL_EMBEDDING_DIMENSION) { dimension ->
                when (dimension) {
                    0 -> 1f
                    1 -> index / 520f
                    2 -> 0.25f
                    else -> 0.1f / (dimension + 1)
                }
            },
        )

    private fun assets(count: Int = 520): List<AssetVector> =
        List(count) { index ->
            AssetVector(
                assetId = "asset-%04d".format(index + 1),
                vector = vectorForAsset(index),
                timeScore = 1f,
                qualityScore = 0.8f,
            )
        }

    private fun queryVector(): FloatArray =
        normalized(
            FloatArray(PerformanceIndex.MODEL_EMBEDDING_DIMENSION) { dimension ->
                if (dimension == 0) 1f else 0f
            },
        )

    @Test
    fun buildCreatesExactlyTenThousandDeterministicUnitRecords() {
        val input = assets()
        val first = PerformanceIndex.build(input)
        val second = PerformanceIndex.build(input)

        assertEquals(10_000, first.size)
        assertEquals(first.map { it.recordId }, second.map { it.recordId })
        assertEquals(20, first.count { it.sourceAssetId == "asset-0001" })
        assertEquals(19, first.count { it.sourceAssetId == "asset-0520" })
        first.forEach { record ->
            assertEquals(PerformanceIndex.MODEL_EMBEDDING_DIMENSION, record.vector.size)
            val norm = sqrt(record.vector.sumOf { (it * it).toDouble() })
            assertEquals(1.0, norm, 1e-5)
        }
    }

    @Test
    fun recordsDefensivelyCopyMutableVectors() {
        val source = FloatArray(4) { 0.5f }
        val asset = AssetVector("asset-0001", source, 1f, 1f)
        source[0] = 99f
        val record = IndexedVector("record", "asset-0001", asset.vector, 1f, 1f)
        val exposed = record.vector
        exposed[1] = 88f

        assertEquals(0.5f, record.vector[0])
        assertEquals(0.5f, record.vector[1])
    }

    @Test
    fun rejectsWrongAssetCountDuplicateIdsAndNonUnitVectors() {
        assertThrows(IllegalArgumentException::class.java) {
            PerformanceIndex.build(assets(519))
        }
        val duplicate = assets().toMutableList()
        duplicate[1] = duplicate[0].copy(assetId = duplicate[0].assetId)
        assertThrows(IllegalArgumentException::class.java) {
            PerformanceIndex.build(duplicate)
        }
        val invalid = assets().toMutableList()
        invalid[0] = invalid[0].copy(
            vector = FloatArray(PerformanceIndex.MODEL_EMBEDDING_DIMENSION) { 2f },
        )
        assertThrows(IllegalArgumentException::class.java) {
            PerformanceIndex.build(invalid)
        }
    }

    @Test
    fun rejectsVectorDimensionDifferentFromModelEmbedding() {
        val invalid = assets().toMutableList()
        invalid[0] = invalid[0].copy(vector = floatArrayOf(1f, 0f, 0f, 0f))
        assertThrows(IllegalArgumentException::class.java) {
            PerformanceIndex.build(invalid)
        }
    }

    @Test
    fun retrievalUsesWeightedScoreAndReturnsTopTwelve() {
        val index = PerformanceIndex.build(assets())
        val query = queryVector()

        val results = WeightedRetriever.retrieve(
            queryVector = query,
            index = index,
            topK = 12,
        )

        assertEquals(12, results.size)
        assertEquals("asset-0001", results.first().record.sourceAssetId)
        assertEquals(
            0.65f * results.first().semanticScore +
                0.20f * results.first().record.timeScore +
                0.15f * results.first().record.qualityScore,
            results.first().score,
            1e-5f,
        )
        assertEquals(12, results.map { it.record.recordId }.toSet().size)
        assertTrue(results.all { it.score.isFinite() })
    }
}
