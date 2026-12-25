package com.xianying.beta.data.render

import com.xianying.beta.data.db.RevisionSegmentRef
import com.xianying.beta.data.db.SegmentEntity

data class RenderPlan(
    val toRender: List<RevisionSegmentRef>,
    val reusable: List<RevisionSegmentRef>,
)

object RenderResumePlanner {

    fun plan(
        refs: List<RevisionSegmentRef>,
        segments: Map<String, SegmentEntity>,
        verifiedKeys: Set<String>,
    ): RenderPlan {
        val toRender = mutableListOf<RevisionSegmentRef>()
        val reusable = mutableListOf<RevisionSegmentRef>()
        for (ref in refs.sortedBy { it.orderIndex }) {
            val segment = segments[ref.cacheKey]
            if (segment != null && segment.status == "DONE" && ref.cacheKey in verifiedKeys) {
                reusable.add(ref)
            } else {
                toRender.add(ref)
            }
        }
        return RenderPlan(toRender, reusable)
    }
}
