package com.xianying.beta.domain.event

import com.xianying.beta.domain.model.EventCluster
import com.xianying.beta.domain.model.MediaAsset
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

class EventBuilder {

    fun build(assets: List<MediaAsset>, vectors: Map<String, FloatArray>): List<EventCluster> {
        if (assets.isEmpty()) return emptyList()
        val sorted = assets.sortedWith(compareBy({ it.dateMs }, { it.id }))
        val groups = mutableListOf<MutableList<MediaAsset>>()
        var current = mutableListOf(sorted.first())
        for (index in 1 until sorted.size) {
            val previous = sorted[index - 1]
            val asset = sorted[index]
            if (shouldSplit(previous, asset)) {
                groups.add(current)
                current = mutableListOf(asset)
            } else {
                current.add(asset)
            }
        }
        groups.add(current)

        val merged = mutableListOf<MutableList<MediaAsset>>()
        for (group in groups) {
            val last = merged.lastOrNull()
            if (last != null && canMerge(last, group, vectors)) {
                last.addAll(group)
            } else {
                merged.add(group)
            }
        }
        return merged.map { toCluster(it) }
    }

    fun rebuildNeighborhood(
        existing: List<EventCluster>,
        assets: List<MediaAsset>,
        vectors: Map<String, FloatArray>,
        changedDateMs: Long,
    ): List<EventCluster> {
        val windowStart = changedDateMs - SPLIT_GAP_MS
        val windowEnd = changedDateMs + SPLIT_GAP_MS
        val affected = existing.filter { it.startMs <= windowEnd && it.endMs >= windowStart }
        val affectedIds = affected.flatMap { it.assetIds }.toSet()
        val unaffected = existing.filter { it !in affected }
        val neighborhoodAssets = assets.filter {
            it.id in affectedIds || it.dateMs in windowStart..windowEnd
        }
        val rebuilt = build(neighborhoodAssets, vectors)
        return (unaffected + rebuilt).sortedWith(compareBy({ it.startMs }, { it.id }))
    }

    private fun shouldSplit(previous: MediaAsset, asset: MediaAsset): Boolean {
        if (asset.dateMs - previous.dateMs > SPLIT_GAP_MS) return true
        return locationJump(
            previous.latitude, previous.longitude,
            asset.latitude, asset.longitude,
        )
    }

    private fun canMerge(
        left: List<MediaAsset>,
        right: List<MediaAsset>,
        vectors: Map<String, FloatArray>,
    ): Boolean {
        if (right.first().dateMs - left.last().dateMs > MERGE_GAP_MS) return false
        val leftLocation = left.firstOrNull { it.latitude != null && it.longitude != null }
        val rightLocation = right.firstOrNull { it.latitude != null && it.longitude != null }
        if (leftLocation != null && rightLocation != null &&
            locationJump(
                leftLocation.latitude, leftLocation.longitude,
                rightLocation.latitude, rightLocation.longitude,
            )
        ) {
            return false
        }
        val leftCentroid = centroid(left, vectors) ?: return false
        val rightCentroid = centroid(right, vectors) ?: return false
        return cosine(leftCentroid, rightCentroid) >= MERGE_COSINE_THRESHOLD
    }

    private fun locationJump(lat1: Double?, lon1: Double?, lat2: Double?, lon2: Double?): Boolean {
        if (lat1 == null || lon1 == null || lat2 == null || lon2 == null) return false
        return max(abs(lat2 - lat1), abs(lon2 - lon1)) > LOCATION_JUMP_DEG
    }

    private fun centroid(group: List<MediaAsset>, vectors: Map<String, FloatArray>): FloatArray? {
        val memberVectors = group.mapNotNull { vectors[it.id] }
        if (memberVectors.isEmpty()) return null
        val dim = memberVectors.first().size
        val sum = FloatArray(dim)
        var count = 0
        for (vector in memberVectors) {
            if (vector.size != dim) continue
            for (i in 0 until dim) sum[i] += vector[i]
            count++
        }
        if (count == 0) return null
        for (i in 0 until dim) sum[i] /= count
        return sum
    }

    private fun cosine(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        var normA = 0f
        var normB = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
            normA += a[i] * a[i]
            normB += b[i] * b[i]
        }
        if (normA <= 0f || normB <= 0f) return 0f
        return dot / (sqrt(normA) * sqrt(normB))
    }

    private fun toCluster(group: List<MediaAsset>): EventCluster {
        val first = group.first()
        val location = group.firstOrNull { it.latitude != null && it.longitude != null }
        return EventCluster(
            id = "evt-${first.id}",
            startMs = first.dateMs,
            endMs = group.last().dateMs,
            representativeLocation = location?.let {
                String.format(Locale.ROOT, "%.4f,%.4f", it.latitude, it.longitude)
            },
            assetIds = group.map { it.id },
        )
    }

    private companion object {
        const val SPLIT_GAP_MS = 6 * 3_600_000L
        const val MERGE_GAP_MS = 24 * 3_600_000L
        const val LOCATION_JUMP_DEG = 0.1
        const val MERGE_COSINE_THRESHOLD = 0.85f
    }
}
