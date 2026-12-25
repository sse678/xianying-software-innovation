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

    /** 替换候选：同事件内 INDEXED 照片（跨事件替换会被同事件≤3 校验拒绝）。 */
    suspend fun replacementCandidates(eventId: String?): List<AssetEntity> {
        if (eventId == null) return emptyList()
        return assetDao.all().filter {
            it.eventId == eventId && it.type == "PHOTO" && it.indexState == "INDEXED"
        }.sortedBy { it.dateMs }
    }
}
