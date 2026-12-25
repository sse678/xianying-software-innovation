package com.xianying.beta.domain.anchor

import com.xianying.beta.domain.model.EventCluster
import com.xianying.beta.domain.retrieval.ScoredAsset
import com.xianying.beta.domain.testAsset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnchorPlannerTest {
    private val planner = AnchorPlanner()

    private fun event(id: String, assetIds: List<String>) =
        EventCluster(id, 0, 1, null, assetIds)

    @Test
    fun emptyCandidatesReturnEmpty() {
        assertTrue(planner.plan(emptyList(), emptyList(), emptyList()).isEmpty())
    }

    @Test
    fun picksAtMostThreeFromDistinctEvents() {
        val assets = listOf(
            testAsset("a1", 0, eventId = "e1"),
            testAsset("a2", 1, eventId = "e2"),
            testAsset("a3", 2, eventId = "e3"),
            testAsset("a4", 3, eventId = "e4"),
        )
        val events = listOf(
            event("e1", listOf("a1")),
            event("e2", listOf("a2")),
            event("e3", listOf("a3")),
            event("e4", listOf("a4")),
        )
        val candidates = listOf(
            ScoredAsset("a1", 0.9f, 0.9f),
            ScoredAsset("a2", 0.8f, 0.8f),
            ScoredAsset("a3", 0.7f, 0.7f),
            ScoredAsset("a4", 0.6f, 0.6f),
        )
        val anchors = planner.plan(candidates, events, assets)
        assertEquals(listOf("a1", "a2", "a3"), anchors.map { it.assetId })
        assertEquals(3, anchors.map { it.eventId }.distinct().size)
    }

    @Test
    fun diversityPenalizesSameEvent() {
        val assets = listOf(
            testAsset("a", 0, quality = 0.9f, eventId = "e1"),
            testAsset("b", 1, quality = 0.8f, eventId = "e1"),
            testAsset("c", 2, quality = 0.6f, eventId = "e2"),
        )
        val events = listOf(event("e1", listOf("a", "b")), event("e2", listOf("c")))
        val candidates = listOf(
            ScoredAsset("a", 0.9f, 0.9f),
            ScoredAsset("b", 0.85f, 0.85f),
            ScoredAsset("c", 0.6f, 0.6f),
        )
        val anchors = planner.plan(candidates, events, assets, maxAnchors = 2)
        assertEquals(listOf("a", "c"), anchors.map { it.assetId })
    }

    @Test
    fun representativeBoostsEventBestQuality() {
        val assets = listOf(
            testAsset("a", 0, quality = 0.95f, eventId = "e1"),
            testAsset("b", 1, quality = 0.5f, eventId = "e1"),
            testAsset("c", 2, quality = 0.8f, eventId = "e2"),
        )
        val events = listOf(event("e1", listOf("a", "b")), event("e2", listOf("c")))
        val candidates = listOf(
            ScoredAsset("a", 0.7f, 0.7f),
            ScoredAsset("b", 0.9f, 0.9f),
            ScoredAsset("c", 0.7f, 0.7f),
        )
        val anchors = planner.plan(candidates, events, assets, maxAnchors = 1)
        assertEquals(listOf("a"), anchors.map { it.assetId })
    }

    @Test
    fun fewerCandidatesThanMax() {
        val assets = listOf(testAsset("a1", 0, eventId = "e1"))
        val events = listOf(event("e1", listOf("a1")))
        val anchors = planner.plan(listOf(ScoredAsset("a1", 0.9f, 0.9f)), events, assets)
        assertEquals(1, anchors.size)
    }

    @Test
    fun candidatesWithoutKnownEventExcluded() {
        val assets = listOf(
            testAsset("a1", 0, eventId = null),
            testAsset("a2", 1, eventId = "ghost"),
        )
        val events = listOf(event("e1", listOf("other")))
        val candidates = listOf(
            ScoredAsset("a1", 0.9f, 0.9f),
            ScoredAsset("a2", 0.8f, 0.8f),
        )
        assertTrue(planner.plan(candidates, events, assets).isEmpty())
    }

    @Test
    fun reasonsAreReadable() {
        val assets = listOf(testAsset("a1", 0, eventId = "e1"))
        val events = listOf(event("e1", listOf("a1")))
        val anchors = planner.plan(listOf(ScoredAsset("a1", 0.9f, 0.9f)), events, assets)
        assertTrue(anchors[0].reasons.isNotEmpty())
        assertTrue(anchors[0].reasons.all { it.isNotBlank() })
        assertTrue(anchors[0].score > 0f)
    }
}
