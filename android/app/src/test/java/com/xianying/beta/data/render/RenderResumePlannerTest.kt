package com.xianying.beta.data.render

import com.xianying.beta.data.db.RevisionSegmentRef
import com.xianying.beta.data.db.SegmentEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class RenderResumePlannerTest {

    private fun ref(order: Int, key: String) = RevisionSegmentRef("p1", 2, order, key)

    private fun segment(key: String, status: String) =
        SegmentEntity(key, "/segments/$key.mp4", 1024, "sha-$key", status, 0)

    @Test
    fun missingSegmentNeedsRender() {
        val plan = RenderResumePlanner.plan(listOf(ref(0, "k0")), emptyMap(), emptySet())
        assertEquals(listOf("k0"), plan.toRender.map { it.cacheKey })
        assertEquals(0, plan.reusable.size)
    }

    @Test
    fun doneAndVerifiedSegmentReused() {
        val plan = RenderResumePlanner.plan(
            listOf(ref(0, "k0")),
            mapOf("k0" to segment("k0", "DONE")),
            setOf("k0"),
        )
        assertEquals(listOf("k0"), plan.reusable.map { it.cacheKey })
        assertEquals(0, plan.toRender.size)
    }

    @Test
    fun interruptedOrUnverifiedSegmentRerendered() {
        val refs = listOf(ref(0, "k0"), ref(1, "k1"), ref(2, "k2"))
        val segments = mapOf(
            "k0" to segment("k0", "RENDERING"),
            "k1" to segment("k1", "DONE"),
            "k2" to segment("k2", "FAILED"),
        )
        val plan = RenderResumePlanner.plan(refs, segments, emptySet())
        assertEquals(listOf("k0", "k1", "k2"), plan.toRender.map { it.cacheKey })
    }

    @Test
    fun mixedPlanKeepsOrder() {
        val refs = listOf(ref(0, "k0"), ref(1, "k1"), ref(2, "k2"), ref(3, "k3"))
        val segments = mapOf(
            "k0" to segment("k0", "DONE"),
            "k2" to segment("k2", "DONE"),
        )
        val plan = RenderResumePlanner.plan(refs, segments, setOf("k0", "k2"))
        assertEquals(listOf("k1", "k3"), plan.toRender.map { it.cacheKey })
        assertEquals(listOf("k0", "k2"), plan.reusable.map { it.cacheKey })
    }
}
