package com.xianying.beta.usecase

import com.xianying.beta.data.db.AssetEntity

/** 替换候选来源：同事件内照片优先，跨事件相关照片兜底。 */
enum class ReplacementOrigin { SAME_EVENT, FALLBACK }

/** UI 来源标签（同事件 / 相关照片）。 */
fun replacementOrigin(candidate: AssetEntity, currentAsset: AssetEntity?): ReplacementOrigin =
    if (currentAsset?.eventId != null && candidate.eventId == currentAsset.eventId) {
        ReplacementOrigin.SAME_EVENT
    } else {
        ReplacementOrigin.FALLBACK
    }

/**
 * 纯 Kotlin 镜头替换候选选择：
 * - 只保留 INDEXED 照片（PhotoSegmentRenderer 只渲染照片）；
 * - 排除当前镜头素材与 excludedAssetIds（通常为当前 EDL 其它镜头的 assetId，规避 DUPLICATE_ASSET）；
 * - 优先按给定顺序返回 sameEvent 候选，不足 limit 时按 fallbackPool 给定顺序补足；
 * - 按素材 id 去重，不修改输入列表。
 */
fun chooseReplacementCandidates(
    currentAsset: AssetEntity?,
    sameEvent: List<AssetEntity>,
    fallbackPool: List<AssetEntity>,
    excludedAssetIds: Set<String>,
    limit: Int = 12,
): List<AssetEntity> {
    if (limit <= 0) return emptyList()
    val blockedIds = excludedAssetIds + setOfNotNull(currentAsset?.id)
    fun eligible(asset: AssetEntity): Boolean =
        asset.type == "PHOTO" && asset.indexState == "INDEXED" && asset.id !in blockedIds

    val sameEventAllowed = if (currentAsset?.eventId != null) {
        { asset: AssetEntity -> asset.eventId == currentAsset.eventId }
    } else {
        { _: AssetEntity -> false }
    }

    val result = LinkedHashMap<String, AssetEntity>()
    for (candidate in sameEvent) {
        if (result.size >= limit) break
        if (eligible(candidate) && sameEventAllowed(candidate)) result[candidate.id] = candidate
    }
    for (candidate in fallbackPool) {
        if (result.size >= limit) break
        if (eligible(candidate) && candidate.id !in result) result[candidate.id] = candidate
    }
    return result.values.toList()
}
