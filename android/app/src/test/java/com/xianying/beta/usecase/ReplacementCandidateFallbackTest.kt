package com.xianying.beta.usecase

import com.xianying.beta.data.db.AssetEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplacementCandidateFallbackTest {

    private fun asset(
        id: String,
        eventId: String? = "e1",
        type: String = "PHOTO",
        state: String = "INDEXED",
        dateMs: Long = 1_000L,
        quality: Float = 0.5f,
    ) = AssetEntity(
        id = id,
        sourceUri = "content://media/$id",
        dateModified = 1_000L,
        sizeBytes = 100L,
        type = type,
        dateMs = dateMs,
        latitude = null,
        longitude = null,
        qualityScore = quality,
        durationMs = 0L,
        width = 4000,
        height = 3000,
        fingerprint = "fp-$id",
        eventId = eventId,
        indexState = state,
        accessScope = "FULL",
    )

    @Test
    fun sameEventSufficientUsesOnlySameEventAndExcludesSelf() {
        val current = asset("cur", "e1")
        val same = listOf(current, asset("s1", "e1"), asset("s2", "e1"), asset("s3", "e1"))
        val fallback = listOf(asset("f1", "e2"), asset("f2", "e2"))
        val result = chooseReplacementCandidates(current, same, fallback, emptySet(), limit = 3)
        assertEquals(listOf("s1", "s2", "s3"), result.map { it.id })
    }

    @Test
    fun sameEventOnlyOneOtherFillsFromFallbackAndExcludesEdlAssetsAndCurrent() {
        val current = asset("cur", "e1")
        val same = listOf(current, asset("s1", "e1"))
        val fallback = listOf(
            asset("cur", "e2"), // 当前素材即使出现在 fallback 也排除
            asset("usedA", "e2"), // EDL 已用素材
            asset("f1", "e2"),
            asset("usedB", "e3"), // EDL 已用素材
            asset("f2", null),
        )
        val result = chooseReplacementCandidates(
            currentAsset = current,
            sameEvent = same,
            fallbackPool = fallback,
            excludedAssetIds = setOf("usedA", "usedB"),
        )
        assertEquals(listOf("s1", "f1", "f2"), result.map { it.id })
        assertEquals(ReplacementOrigin.SAME_EVENT, replacementOrigin(result[0], current))
        assertEquals(ReplacementOrigin.FALLBACK, replacementOrigin(result[1], current))
    }

    @Test
    fun excludesVideosAndNonIndexedItemsInBothPools() {
        val current = asset("cur", "e1")
        val same = listOf(
            asset("v1", "e1", type = "VIDEO"),
            asset("p1", "e1", state = "PENDING"),
            asset("okSame", "e1"),
        )
        val fallback = listOf(
            asset("v2", "e2", type = "VIDEO"),
            asset("f1Pending", "e2", state = "PENDING"),
            asset("f2Failed", "e2", state = "FAILED"),
            asset("okFallback", "e2", type = "PHOTO", state = "INDEXED"),
        )
        val result = chooseReplacementCandidates(current, same, fallback, emptySet())
        assertEquals(listOf("okSame", "okFallback"), result.map { it.id })
    }

    @Test
    fun deduplicatesWithinPoolsAndAcrossPools() {
        val current = asset("cur", "e1")
        val dup = asset("dup", "e2")
        val same = listOf(asset("s1", "e1"), asset("s1", "e1"))
        val fallback = listOf(asset("s1", "e1"), dup, dup, asset("f2", "e2"))
        val result = chooseReplacementCandidates(current, same, fallback, emptySet())
        assertEquals(listOf("s1", "dup", "f2"), result.map { it.id })
    }

    @Test
    fun fallbackOrderFollowsGivenPoolOrderStably() {
        val current = asset("cur", "e1", dateMs = 0L)
        val fallback = listOf(
            asset("p5", "e3", dateMs = 500L),
            asset("p2", "e4", dateMs = 200L),
            asset("p9", "e5", dateMs = 900L),
            asset("p1", "e6", dateMs = 100L),
        )
        val result = chooseReplacementCandidates(current, emptyList(), fallback, emptySet())
        assertEquals(listOf("p5", "p2", "p9", "p1"), result.map { it.id })
    }

    @Test
    fun returnsEmptyWhenAllSourcesEmptyOrOnlyExcluded() {
        val current = asset("cur", "e1")
        assertTrue(chooseReplacementCandidates(current, emptyList(), emptyList(), emptySet()).isEmpty())
        assertTrue(
            chooseReplacementCandidates(
                current,
                listOf(current),
                listOf(asset("a1", "e2")),
                excludedAssetIds = setOf("a1"),
            ).isEmpty(),
        )
    }

    @Test
    fun respectsLimitAndNonPositiveLimit() {
        val current = asset("cur", "e1")
        val fallback = (1..10).map { asset("f$it", "e2") }
        assertEquals(3, chooseReplacementCandidates(current, emptyList(), fallback, emptySet(), limit = 3).size)
        assertTrue(chooseReplacementCandidates(current, emptyList(), fallback, emptySet(), limit = 0).isEmpty())
    }

    @Test
    fun sameEventListOnlyAcceptsMatchingEventOfCurrentAsset() {
        val current = asset("cur", "e1")
        val sameWithWrongEvent = listOf(asset("wrong", "e2"))
        val fallback = listOf(asset("right", "e3"))
        val result = chooseReplacementCandidates(current, sameWithWrongEvent, fallback, emptySet())
        // wrong 事件混进 sameEvent 也不算同事件优先，走后续；cur.eventId 为空时无同事件优先
        assertEquals(listOf("right"), result.map { it.id })
        assertEquals(ReplacementOrigin.FALLBACK, replacementOrigin(result.first(), current))

        val nullEventCurrent = asset("curNull", null)
        val result2 = chooseReplacementCandidates(nullEventCurrent, listOf(asset("s", "e1")), emptyList(), emptySet())
        assertTrue(result2.isEmpty())
    }
}
