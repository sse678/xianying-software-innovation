package com.xianying.beta.domain.anchor

import com.xianying.beta.domain.model.AnchorCandidate
import com.xianying.beta.domain.model.EventCluster
import com.xianying.beta.domain.model.MediaAsset
import com.xianying.beta.domain.retrieval.ScoredAsset
import java.util.Locale

class AnchorPlanner {

    private data class ValidCandidate(
        val scored: ScoredAsset,
        val asset: MediaAsset,
        val eventId: String,
        val representative: Float,
    )

    fun plan(
        candidates: List<ScoredAsset>,
        events: List<EventCluster>,
        assets: List<MediaAsset>,
        maxAnchors: Int = 3,
    ): List<AnchorCandidate> {
        if (candidates.isEmpty() || maxAnchors <= 0) return emptyList()
        val assetById = assets.associateBy { it.id }
        val eventById = events.associateBy { it.id }
        val valid = candidates.distinctBy { it.assetId }.mapNotNull { scored ->
            val asset = assetById[scored.assetId] ?: return@mapNotNull null
            val eventId = asset.eventId ?: return@mapNotNull null
            val event = eventById[eventId] ?: return@mapNotNull null
            val bestQuality = event.assetIds
                .mapNotNull { assetById[it] }
                .maxOfOrNull { it.qualityScore }
            val representative =
                if (bestQuality != null && asset.qualityScore == bestQuality) 1f else 0f
            ValidCandidate(scored, asset, eventId, representative)
        }

        val chosen = mutableListOf<AnchorCandidate>()
        val usedEvents = mutableSetOf<String>()
        val remaining = valid.toMutableList()
        while (chosen.size < maxAnchors && remaining.isNotEmpty()) {
            val ranked = remaining
                .map { it to anchorScore(it, usedEvents) }
                .sortedWith(
                    compareByDescending<Pair<ValidCandidate, Float>> { it.second }
                        .thenBy { it.first.scored.assetId },
                )
            val (best, score) = ranked.first()
            val diversity = if (best.eventId in usedEvents) 0f else 1f
            val reasons = buildList {
                add(String.format(Locale.ROOT, "检索相关度 %.2f", best.scored.score))
                if (best.representative == 1f) add("事件代表画面")
                add(String.format(Locale.ROOT, "画质 %.2f", best.asset.qualityScore))
                if (diversity == 1f) add("覆盖新事件")
            }
            chosen.add(AnchorCandidate(best.scored.assetId, best.eventId, score, reasons))
            usedEvents.add(best.eventId)
            remaining.remove(best)
        }
        return chosen
    }

    private fun anchorScore(candidate: ValidCandidate, usedEvents: Set<String>): Float {
        val diversity = if (candidate.eventId in usedEvents) 0f else 1f
        return 0.5f * candidate.scored.score +
            0.2f * candidate.representative +
            0.15f * candidate.asset.qualityScore +
            0.15f * diversity
    }
}
