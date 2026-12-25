package com.xianying.beta.domain.narrative

import com.xianying.beta.domain.model.AnchorCandidate
import com.xianying.beta.domain.model.AssetType
import com.xianying.beta.domain.model.EventCluster
import com.xianying.beta.domain.model.MediaAsset
import com.xianying.beta.domain.model.Shot
import com.xianying.beta.domain.model.ShotRole
import com.xianying.beta.domain.retrieval.ScoredAsset
import kotlin.math.abs

sealed class NarrativeResult {
    data class Success(val shots: List<Shot>) : NarrativeResult()
    data class Failure(val reasonCode: String, val message: String) : NarrativeResult()
}

class NarrativePlanner {

    fun plan(
        anchors: List<AnchorCandidate>,
        candidates: List<ScoredAsset>,
        events: List<EventCluster>,
        assets: List<MediaAsset>,
        targetDurationMs: Int = 30_000,
    ): NarrativeResult {
        val target = targetDurationMs.toLong().coerceIn(MIN_TOTAL_MS, MAX_TOTAL_MS)
        val eventById = events.associateBy { it.id }
        val assetById = assets.associateBy { it.id }
        val pool = candidates
            .mapNotNull { assetById[it.assetId] }
            .distinctBy { it.id }
            .filter { it.type == AssetType.PHOTO && it.eventId != null && eventById.containsKey(it.eventId) }
        if (pool.size < MIN_SHOTS) {
            return NarrativeResult.Failure("INSUFFICIENT_ASSETS", "匹配的照片素材不足，无法生成成片")
        }
        val desired = minOf(pool.size, maxOf(MIN_SHOTS, (target / 3000).toInt())).coerceAtMost(MAX_SHOTS)

        val selected = linkedMapOf<String, MediaAsset>()
        val eventCount = mutableMapOf<String, Int>()
        fun tryAdd(asset: MediaAsset): Boolean {
            val eventId = asset.eventId ?: return false
            if (selected.size >= desired || selected.containsKey(asset.id)) return false
            if (eventCount.getOrDefault(eventId, 0) >= MAX_PER_EVENT) return false
            selected[asset.id] = asset
            eventCount[eventId] = eventCount.getOrDefault(eventId, 0) + 1
            return true
        }

        val anchorAssets = anchors.mapNotNull { anchor -> pool.firstOrNull { it.id == anchor.assetId } }
        anchorAssets.forEach { tryAdd(it) }

        // 先同事件扩展
        for (anchor in anchorAssets) {
            val eventId = anchor.eventId ?: continue
            pool.filter { it.eventId == eventId }.forEach { tryAdd(it) }
        }
        // 再邻近事件（按与锚点事件的时间距离）
        val anchorEvents = anchorAssets.mapNotNull { it.eventId }.distinct().mapNotNull { eventById[it] }
        if (anchorEvents.isNotEmpty()) {
            val otherEvents = events
                .filter { event -> anchorEvents.none { it.id == event.id } }
                .sortedWith(
                    compareBy<EventCluster> { event ->
                        anchorEvents.minOf { abs(event.startMs - it.startMs) }
                    }.thenBy { it.id },
                )
            for (event in otherEvents) {
                pool.filter { it.eventId == event.id }.forEach { tryAdd(it) }
            }
        }
        // 最后按检索顺序补齐
        pool.forEach { tryAdd(it) }

        if (selected.size < MIN_SHOTS) {
            return NarrativeResult.Failure("INSUFFICIENT_EVENT_DIVERSITY", "事件覆盖不足，请扩大时间范围后重试")
        }

        var ordered = selected.values.sortedWith(compareBy({ it.dateMs }, { it.id }))
        val climaxAssetId = anchorAssets.firstOrNull()?.id
            ?: candidates.firstOrNull { selected.containsKey(it.assetId) }?.assetId
            ?: ordered.first().id
        val climaxIndex = ordered.size * 2 / 3
        val climaxAsset = ordered.first { it.id == climaxAssetId }
        ordered = ordered.toMutableList().apply {
            remove(climaxAsset)
            add(climaxIndex, climaxAsset)
        }

        val count = ordered.size
        val base = target / count
        val remainder = (target % count).toInt()
        val shots = ordered.mapIndexed { index, asset ->
            val duration = base + if (index < remainder) 1 else 0
            val role = when {
                index == 0 -> ShotRole.OPENING
                index == count - 1 -> ShotRole.CLOSING
                index == climaxIndex -> ShotRole.CLIMAX
                index < climaxIndex -> if (index <= climaxIndex / 2) ShotRole.SETUP else ShotRole.DEVELOPMENT
                else -> ShotRole.DEVELOPMENT
            }
            Shot(
                assetId = asset.id,
                inMs = 0,
                outMs = duration,
                order = index,
                role = role,
                durationMs = duration,
                caption = null,
                cacheKey = ShotCacheKey.compute(asset.fingerprint, 0, duration, null),
            )
        }
        return NarrativeResult.Success(shots)
    }

    private companion object {
        const val MIN_SHOTS = 6
        const val MAX_SHOTS = 12
        const val MAX_PER_EVENT = 3
        const val MIN_TOTAL_MS = 25_000L
        const val MAX_TOTAL_MS = 35_000L
    }
}
