package com.xianying.beta.usecase

import com.xianying.beta.data.db.AssetDao
import com.xianying.beta.data.db.AssetEntity
import com.xianying.beta.data.db.EdlDao
import com.xianying.beta.data.db.EventDao
import com.xianying.beta.data.db.OutputDao
import com.xianying.beta.data.db.OutputEntity
import com.xianying.beta.data.db.ProjectDao
import com.xianying.beta.data.db.ProjectEntity
import com.xianying.beta.data.db.SyncStateDao
import com.xianying.beta.data.db.buildEdl
import com.xianying.beta.data.db.buildEventClusters
import com.xianying.beta.domain.model.EditDecisionList
import com.xianying.beta.domain.model.EventCluster

data class SyncStatusView(
    val state: String,
    val reasonCode: String?,
    val total: Int,
    val indexed: Int,
    val pending: Int,
    val failed: Int,
)

/** UI 只读查询入口：UI 不直接触碰 DAO。 */
class QueryUseCase(
    private val assetDao: AssetDao,
    private val eventDao: EventDao,
    private val projectDao: ProjectDao,
    private val edlDao: EdlDao,
    private val outputDao: OutputDao,
    private val syncDao: SyncStateDao,
) {

    suspend fun syncStatus(): SyncStatusView {
        val sync = syncDao.get()
        val all = assetDao.all()
        return SyncStatusView(
            state = sync?.state ?: "PENDING",
            reasonCode = sync?.reasonCode,
            total = all.size,
            indexed = all.count { it.indexState == "INDEXED" },
            pending = all.count { it.indexState == "PENDING" },
            failed = all.count { it.indexState == "FAILED" },
        )
    }

    suspend fun events(): List<EventCluster> = buildEventClusters(eventDao.allEvents(), eventDao.allRefs())

    suspend fun project(projectId: String): ProjectEntity? = projectDao.byId(projectId)

    suspend fun latestRevision(projectId: String): Long = edlDao.latestRevision(projectId)

    suspend fun edl(projectId: String, revision: Long): EditDecisionList? {
        val edl = edlDao.edl(projectId, revision) ?: return null
        return buildEdl(edl, edlDao.shots(projectId, revision), edlDao.evidence(projectId, revision))
    }

    suspend fun outputs(projectId: String): List<OutputEntity> = outputDao.byProject(projectId)

    suspend fun asset(assetId: String): AssetEntity? = assetDao.byIds(listOf(assetId)).firstOrNull()

    /** 替换候选：同事件内 INDEXED 照片（保持原有行为，供同事件查询使用）。 */
    suspend fun replacementCandidates(eventId: String?): List<AssetEntity> {
        if (eventId == null) return emptyList()
        return assetDao.all().filter {
            it.eventId == eventId && it.type == "PHOTO" && it.indexState == "INDEXED"
        }.sortedBy { it.dateMs }
    }

    /**
     * 镜头替换候选（含跨事件兜底）：
     * 同事件 INDEXED 照片优先，不足时以全库 INDEXED 照片按「与当前素材拍摄时间接近程度 + 画质分」排序补足；
     * 排除当前镜头、excludedAssetIds（当前 EDL 其它镜头素材，防 DUPLICATE_ASSET），
     * 并预排除会触发 EdlValidator EVENT_LIMIT（同事件镜头 >3）的候选。
     */
    suspend fun replacementCandidatesForShot(
        projectId: String,
        currentAsset: AssetEntity?,
        excludedAssetIds: Set<String>,
        limit: Int = 12,
    ): List<AssetEntity> {
        val indexedPhotos = assetDao.byIndexState("INDEXED").filter { it.type == "PHOTO" }
        val currentEventId = currentAsset?.eventId
        val sameEvent = indexedPhotos
            .filter { currentEventId != null && it.eventId == currentEventId }
            .sortedBy { it.dateMs }
        val fallbackPool = indexedPhotos
            .filter { currentEventId == null || it.eventId != currentEventId }
            .sortedWith(
                compareBy<AssetEntity> {
                    if (currentAsset == null) Long.MAX_VALUE else kotlin.math.abs(it.dateMs - currentAsset.dateMs)
                }.thenByDescending { it.qualityScore }.thenBy { it.id },
            )

        val rev = edlDao.latestRevision(projectId)
        val edlShots = if (rev > 0) edlDao.shots(projectId, rev) else emptyList()
        val assetById = assetDao.all().associateBy { it.id }
        val eventCounts = edlShots
            .mapNotNull { assetById[it.assetId]?.eventId }
            .groupingBy { it }
            .eachCount()
        fun eventLimitOk(candidate: AssetEntity): Boolean {
            val eventId = candidate.eventId ?: return true
            if (currentEventId == eventId) return true // 同事件替换不改变该事件镜头数
            return (eventCounts[eventId] ?: 0) < 3
        }

        return chooseReplacementCandidates(
            currentAsset = currentAsset,
            sameEvent = sameEvent.filter(::eventLimitOk),
            fallbackPool = fallbackPool.filter(::eventLimitOk),
            excludedAssetIds = excludedAssetIds,
            limit = limit,
        )
    }
}
