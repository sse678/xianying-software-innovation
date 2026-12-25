package com.xianying.beta.domain.narrative

import com.xianying.beta.domain.anchor.AnchorPlanner
import com.xianying.beta.domain.model.AssetType
import com.xianying.beta.domain.model.EventCluster
import com.xianying.beta.domain.model.MediaAsset
import com.xianying.beta.domain.model.ShotRole
import com.xianying.beta.domain.retrieval.ScoredAsset
import com.xianying.beta.domain.testAsset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NarrativePlannerTest {
    private val planner = NarrativePlanner()
    private val hour = 3_600_000L

    private class Scene(
        val assets: List<MediaAsset>,
        val events: List<EventCluster>,
        val candidates: List<ScoredAsset>,
    )

    private fun scene(eventStarts: List<Long>, perEvent: Int): Scene {
        val assets = mutableListOf<MediaAsset>()
        val events = mutableListOf<EventCluster>()
        eventStarts.forEachIndexed { e, start ->
            val eventId = "e${e + 1}"
            val ids = mutableListOf<String>()
            repeat(perEvent) { k ->
                val id = "a${e + 1}_${k + 1}"
                ids.add(id)
                assets.add(testAsset(id, start + k * 60_000L, eventId = eventId))
            }
            events.add(EventCluster(eventId, start, start + (perEvent - 1) * 60_000L, null, ids))
        }
        val candidates = assets.mapIndexed { index, asset ->
            val score = 0.9f - index * 0.01f
            ScoredAsset(asset.id, score, score)
        }
        return Scene(assets, events, candidates)
    }

    private fun plan(scene: Scene, target: Int = 30_000): NarrativeResult {
        val anchors = AnchorPlanner().plan(scene.candidates, scene.events, scene.assets)
        return planner.plan(anchors, scene.candidates, scene.events, scene.assets, target)
    }

    private fun success(result: NarrativeResult): List<com.xianying.beta.domain.model.Shot> {
        assertTrue("expected Success but was $result", result is NarrativeResult.Success)
        return (result as NarrativeResult.Success).shots
    }

    @Test
    fun insufficientAssetsFails() {
        val s = scene(listOf(0L, 10 * hour), 2)
        val result = plan(s)
        assertTrue(result is NarrativeResult.Failure)
        assertEquals("INSUFFICIENT_ASSETS", (result as NarrativeResult.Failure).reasonCode)
    }

    @Test
    fun singleEventCannotReachMinimumShots() {
        val s = scene(listOf(0L), 8)
        val result = plan(s)
        assertTrue(result is NarrativeResult.Failure)
        assertEquals("INSUFFICIENT_EVENT_DIVERSITY", (result as NarrativeResult.Failure).reasonCode)
    }

    @Test
    fun basicPlanMeetsAllConstraints() {
        val s = scene(listOf(0L, 10 * hour, 100 * hour), 4)
        val shots = success(plan(s))
        assertTrue(shots.size in 6..12)
        assertEquals(30_000L, shots.sumOf { it.durationMs })
        assertTrue(shots.all { it.durationMs in 1000..8000 })
        assertEquals(ShotRole.OPENING, shots.first().role)
        assertEquals(ShotRole.CLOSING, shots.last().role)
        assertEquals(1, shots.count { it.role == ShotRole.OPENING })
        assertEquals(1, shots.count { it.role == ShotRole.CLOSING })
        assertTrue(shots.count { it.role == ShotRole.CLIMAX } >= 1)
        assertEquals(shots.indices.toList(), shots.map { it.order })
        assertTrue(shots.all { it.caption == null && it.cacheKey.isNotBlank() })
        assertTrue(shots.all { it.inMs == 0L && it.outMs == it.durationMs })
        val eventByAsset = s.assets.associate { it.id to it.eventId }
        val perEvent = shots.groupingBy { eventByAsset.getValue(it.assetId) }.eachCount()
        assertTrue(perEvent.values.all { it <= 3 })
        assertEquals(shots.size, shots.map { it.assetId }.distinct().size)
    }

    @Test
    fun climaxIsBestAnchorAtTwoThirds() {
        val s = scene(listOf(0L, 10 * hour, 100 * hour), 4)
        val anchors = AnchorPlanner().plan(s.candidates, s.events, s.assets)
        val shots = success(planner.plan(anchors, s.candidates, s.events, s.assets))
        val climaxIndex = shots.size * 2 / 3
        assertEquals(ShotRole.CLIMAX, shots[climaxIndex].role)
        assertEquals(anchors.first().assetId, shots[climaxIndex].assetId)
    }

    @Test
    fun sameEventExpansionBeforeAdjacentEvents() {
        val s = scene(listOf(0L, 10 * hour, 100 * hour), 4)
        val boosted = s.candidates.map {
            if (it.assetId.startsWith("a3")) it.copy(score = 0.99f, semanticScore = 0.99f) else it
        }
        val anchors = listOf(
            com.xianying.beta.domain.model.AnchorCandidate("a1_1", "e1", 0.9f, listOf("检索相关度 0.90")),
        )
        val shots = success(planner.plan(anchors, boosted, s.events, s.assets, targetDurationMs = 25_000))
        val eventByAsset = s.assets.associate { it.id to it.eventId }
        val perEvent = shots.groupingBy { eventByAsset.getValue(it.assetId) }.eachCount()
        assertEquals(3, perEvent["e1"])
        assertEquals(3, perEvent["e2"])
        assertEquals(2, perEvent["e3"])
    }

    @Test
    fun deterministicOutput() {
        val s = scene(listOf(0L, 10 * hour, 100 * hour), 4)
        assertEquals(plan(s), plan(s))
    }

    @Test
    fun targetDurationClampedToValidRange() {
        val s = scene(listOf(0L, 10 * hour, 100 * hour), 4)
        assertEquals(25_000L, success(plan(s, 10_000)).sumOf { it.durationMs })
        assertEquals(35_000L, success(plan(s, 99_000)).sumOf { it.durationMs })
    }

    @Test
    fun videoAssetsExcludedFromPhotoChain() {
        val s = scene(listOf(0L, 10 * hour), 2)
        val videos = (1..8).map {
            testAsset("v$it", it * hour, eventId = "e1", type = AssetType.VIDEO, durationMs = 5000)
        }
        val assets = s.assets + videos
        val candidates = s.candidates + videos.map { ScoredAsset(it.id, 0.95f, 0.95f) }
        val anchors = AnchorPlanner().plan(candidates, s.events, assets)
        val result = planner.plan(anchors, candidates, s.events, assets)
        assertTrue(result is NarrativeResult.Failure)
        assertEquals("INSUFFICIENT_ASSETS", (result as NarrativeResult.Failure).reasonCode)
    }

    @Test
    fun noAnchorsStillPlans() {
        val s = scene(listOf(0L, 10 * hour, 100 * hour), 4)
        val shots = success(planner.plan(emptyList(), s.candidates, s.events, s.assets))
        assertTrue(shots.size in 6..12)
        assertTrue(shots.count { it.role == ShotRole.CLIMAX } >= 1)
    }

    @Test
    fun cacheKeyDependsOnCaptionAndIsStable() {
        val withoutCaption = ShotCacheKey.compute("fp-a", 0, 3000, null)
        val withCaption = ShotCacheKey.compute("fp-a", 0, 3000, "那年夏天")
        assertNotEquals(withoutCaption, withCaption)
        assertEquals(withCaption, ShotCacheKey.compute("fp-a", 0, 3000, "那年夏天"))
        assertNotEquals(withoutCaption, ShotCacheKey.compute("fp-a", 0, 4000, null))
        assertNotEquals(withoutCaption, ShotCacheKey.compute("fp-b", 0, 3000, null))
    }
}

