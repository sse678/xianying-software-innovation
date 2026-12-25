package com.xianying.beta.domain.event

import com.xianying.beta.domain.testAsset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EventBuilderTest {
    private val builder = EventBuilder()
    private val hour = 3_600_000L

    @Test
    fun emptyInputProducesNoEvents() {
        assertTrue(builder.build(emptyList(), emptyMap()).isEmpty())
    }

    @Test
    fun splitsOnTimeGapOverSixHours() {
        val assets = listOf(
            testAsset("a1", 0),
            testAsset("a2", hour),
            testAsset("a3", 8 * hour),
        )
        val events = builder.build(assets, emptyMap())
        assertEquals(listOf("evt-a1", "evt-a3"), events.map { it.id })
        assertEquals(listOf("a1", "a2"), events[0].assetIds)
        assertEquals(listOf("a3"), events[1].assetIds)
        assertEquals(0L, events[0].startMs)
        assertEquals(hour, events[0].endMs)
    }

    @Test
    fun mergesAdjacentSimilarClusters() {
        val assets = listOf(
            testAsset("a1", 0),
            testAsset("a2", hour),
            testAsset("a3", 8 * hour),
            testAsset("a4", 9 * hour),
        )
        val vectors = mapOf(
            "a1" to floatArrayOf(1f, 0f),
            "a2" to floatArrayOf(1f, 0f),
            "a3" to floatArrayOf(0.9f, 0.1f),
            "a4" to floatArrayOf(0.9f, 0.1f),
        )
        val events = builder.build(assets, vectors)
        assertEquals(1, events.size)
        assertEquals("evt-a1", events[0].id)
        assertEquals(listOf("a1", "a2", "a3", "a4"), events[0].assetIds)
    }

    @Test
    fun keepsAdjacentDissimilarClustersApart() {
        val assets = listOf(
            testAsset("a1", 0),
            testAsset("a2", hour),
            testAsset("a3", 8 * hour),
        )
        val vectors = mapOf(
            "a1" to floatArrayOf(1f, 0f),
            "a2" to floatArrayOf(1f, 0f),
            "a3" to floatArrayOf(0f, 1f),
        )
        val events = builder.build(assets, vectors)
        assertEquals(listOf("evt-a1", "evt-a3"), events.map { it.id })
    }

    @Test
    fun splitsOnLocationJumpEvenWithSimilarVectors() {
        val assets = listOf(
            testAsset("a1", 0, latitude = 30.0, longitude = 120.0),
            testAsset("a2", hour, latitude = 30.2, longitude = 120.0),
        )
        val vectors = mapOf(
            "a1" to floatArrayOf(1f, 0f),
            "a2" to floatArrayOf(1f, 0f),
        )
        val events = builder.build(assets, vectors)
        assertEquals(listOf("evt-a1", "evt-a2"), events.map { it.id })
    }

    @Test
    fun unknownLocationDoesNotSplit() {
        val assets = listOf(
            testAsset("a1", 0, latitude = 30.0, longitude = 120.0),
            testAsset("a2", hour),
        )
        val events = builder.build(assets, emptyMap())
        assertEquals(1, events.size)
        assertEquals(listOf("a1", "a2"), events[0].assetIds)
    }

    @Test
    fun sortsByDateThenId() {
        val assets = listOf(
            testAsset("a2", 0),
            testAsset("a1", 0),
            testAsset("a0", hour),
        )
        val events = builder.build(assets, emptyMap())
        assertEquals(1, events.size)
        assertEquals("evt-a1", events[0].id)
        assertEquals(listOf("a1", "a2", "a0"), events[0].assetIds)
    }

    @Test
    fun rebuildOnlyAffectsNeighborhood() {
        val existing = builder.build(
            listOf(
                testAsset("a1", 0),
                testAsset("a2", hour),
                testAsset("b1", 100 * hour),
                testAsset("b2", 101 * hour),
            ),
            emptyMap(),
        )
        val farCluster = existing.first { it.id == "evt-b1" }
        val assets = listOf(
            testAsset("a1", 0),
            testAsset("a2", hour),
            testAsset("a3", 2 * hour),
            testAsset("b1", 100 * hour),
            testAsset("b2", 101 * hour),
        )
        val rebuilt = builder.rebuildNeighborhood(existing, assets, emptyMap(), 2 * hour)
        assertEquals(farCluster, rebuilt.first { it.id == "evt-b1" })
        assertEquals(listOf("a1", "a2", "a3"), rebuilt.first { it.id == "evt-a1" }.assetIds)
        assertEquals(2, rebuilt.size)
    }

    @Test
    fun rebuildCreatesClusterForNewNeighborhoodAsset() {
        val existing = builder.build(listOf(testAsset("a1", 0)), emptyMap())
        val assets = listOf(testAsset("a1", 0), testAsset("c1", 50 * hour))
        val rebuilt = builder.rebuildNeighborhood(existing, assets, emptyMap(), 50 * hour)
        assertEquals(existing[0], rebuilt.first { it.id == "evt-a1" })
        assertEquals(listOf("c1"), rebuilt.first { it.id == "evt-c1" }.assetIds)
        assertEquals(listOf("evt-a1", "evt-c1"), rebuilt.map { it.id })
    }
}
