package com.xianying.beta.usecase

import com.xianying.beta.data.db.AssetDao
import com.xianying.beta.data.db.AssetEntity
import com.xianying.beta.data.db.CaptionEvidenceEntity
import com.xianying.beta.data.db.EdlDao
import com.xianying.beta.data.db.EdlEntity
import com.xianying.beta.data.db.EmbeddingDao
import com.xianying.beta.data.db.EmbeddingEntity
import com.xianying.beta.data.db.EventAssetRef
import com.xianying.beta.data.db.EventDao
import com.xianying.beta.data.db.EventEntity
import com.xianying.beta.data.db.ProjectDao
import com.xianying.beta.data.db.ProjectEntity
import com.xianying.beta.data.db.RevisionSegmentRef
import com.xianying.beta.data.db.SegmentDao
import com.xianying.beta.data.db.SegmentEntity
import com.xianying.beta.data.db.ShotEntity
import com.xianying.beta.data.db.SyncStateDao
import com.xianying.beta.data.db.SyncStateEntity

/** 内存 fake：语义与 Room DAO 契约一致（upsert 幂等、insertIgnore 保旧、ABORT 抛异常）。 */
class FakeAssetDao : AssetDao {
    val rows = linkedMapOf<String, AssetEntity>()
    override suspend fun upsert(assets: List<AssetEntity>) { assets.forEach { rows[it.id] = it } }
    override suspend fun all(): List<AssetEntity> = rows.values.toList()
    override suspend fun byIds(ids: List<String>): List<AssetEntity> = ids.mapNotNull { rows[it] }
    override suspend fun byIndexState(state: String): List<AssetEntity> = rows.values.filter { it.indexState == state }
    override suspend fun countByIndexState(state: String): Int = rows.values.count { it.indexState == state }
    override suspend fun deleteByIds(ids: List<String>) { ids.forEach { rows.remove(it) } }
    override suspend fun assignEvent(ids: List<String>, eventId: String?) {
        ids.forEach { id -> rows[id]?.let { rows[id] = it.copy(eventId = eventId) } }
    }
}

class FakeEmbeddingDao : EmbeddingDao {
    val rows = linkedMapOf<Triple<String, String, String>, EmbeddingEntity>()
    override suspend fun insertIgnore(embeddings: List<EmbeddingEntity>) {
        embeddings.forEach { rows.putIfAbsent(Triple(it.assetFingerprint, it.modelVersion, it.preprocessVersion), it) }
    }
    override suspend fun find(fingerprint: String, modelVersion: String, preprocessVersion: String): EmbeddingEntity? =
        rows[Triple(fingerprint, modelVersion, preprocessVersion)]
    override suspend fun byVersion(modelVersion: String, preprocessVersion: String): List<EmbeddingEntity> =
        rows.values.filter { it.modelVersion == modelVersion && it.preprocessVersion == preprocessVersion }
    override suspend fun count(): Int = rows.size
}

class FakeEventDao : EventDao {
    val events = linkedMapOf<String, EventEntity>()
    val refs = linkedMapOf<Pair<String, String>, EventAssetRef>()
    override suspend fun insertEvents(events: List<EventEntity>) { events.forEach { this.events[it.id] = it } }
    override suspend fun insertRefs(refs: List<EventAssetRef>) { refs.forEach { this.refs[it.eventId to it.assetId] = it } }
    override suspend fun deleteRefs(eventIds: List<String>) { refs.keys.removeAll { it.first in eventIds } }
    override suspend fun deleteEvents(eventIds: List<String>) { eventIds.forEach { events.remove(it) } }
    override suspend fun allEvents(): List<EventEntity> = events.values.sortedWith(compareBy({ it.startMs }, { it.id }))
    override suspend fun allRefs(): List<EventAssetRef> = refs.values.toList()
}

class FakeProjectDao : ProjectDao {
    val rows = linkedMapOf<String, ProjectEntity>()
    override suspend fun upsert(project: ProjectEntity) { rows[project.id] = project }
    override suspend fun byId(id: String): ProjectEntity? = rows[id]
    override suspend fun updateState(id: String, state: String, flowType: String, reasonCode: String?) {
        rows[id]?.let { rows[id] = it.copy(state = state, flowType = flowType, reasonCode = reasonCode) }
    }
    override suspend fun updateRevision(id: String, revision: Long) {
        rows[id]?.let { rows[id] = it.copy(currentRevision = revision) }
    }
}

class FakeEdlDao : EdlDao {
    val edls = linkedMapOf<Pair<String, Long>, EdlEntity>()
    val shots = linkedMapOf<Triple<String, Long, Int>, ShotEntity>()
    val evidence = linkedMapOf<List<Any>, CaptionEvidenceEntity>()
    override suspend fun insertEdl(edl: EdlEntity) {
        val key = edl.projectId to edl.revision
        check(key !in edls) { "ABORT: duplicate edl" }
        edls[key] = edl
    }
    override suspend fun insertShots(shots: List<ShotEntity>) {
        shots.forEach {
            val key = Triple(it.projectId, it.revision, it.orderIndex)
            check(key !in this.shots) { "ABORT: duplicate shot" }
            this.shots[key] = it
        }
    }
    override suspend fun insertEvidence(evidence: List<CaptionEvidenceEntity>) {
        evidence.forEach {
            val key = listOf(it.projectId, it.revision, it.shotOrder, it.position)
            check(key !in this.evidence) { "ABORT: duplicate evidence" }
            this.evidence[key] = it
        }
    }
    override suspend fun edl(projectId: String, revision: Long): EdlEntity? = edls[projectId to revision]
    override suspend fun shots(projectId: String, revision: Long): List<ShotEntity> =
        shots.values.filter { it.projectId == projectId && it.revision == revision }.sortedBy { it.orderIndex }
    override suspend fun evidence(projectId: String, revision: Long): List<CaptionEvidenceEntity> =
        evidence.values.filter { it.projectId == projectId && it.revision == revision }
            .sortedWith(compareBy({ it.shotOrder }, { it.position }))
    override suspend fun latestRevision(projectId: String): Long =
        edls.keys.filter { it.first == projectId }.maxOfOrNull { it.second } ?: 0L
}

class FakeSegmentDao : SegmentDao {
    val segments = linkedMapOf<String, SegmentEntity>()
    val refs = linkedMapOf<Triple<String, Long, Int>, RevisionSegmentRef>()
    override suspend fun upsert(segment: SegmentEntity) { segments[segment.cacheKey] = segment }
    override suspend fun upsertRefs(refs: List<RevisionSegmentRef>) {
        refs.forEach { this.refs[Triple(it.projectId, it.revision, it.orderIndex)] = it }
    }
    override suspend fun byKey(cacheKey: String): SegmentEntity? = segments[cacheKey]
    override suspend fun byKeys(keys: List<String>): List<SegmentEntity> = keys.mapNotNull { segments[it] }
    override suspend fun refs(projectId: String, revision: Long): List<RevisionSegmentRef> =
        refs.values.filter { it.projectId == projectId && it.revision == revision }.sortedBy { it.orderIndex }
    override suspend fun updateStatus(cacheKey: String, status: String, updatedAtMs: Long) {
        segments[cacheKey]?.let { segments[cacheKey] = it.copy(status = status, updatedAtMs = updatedAtMs) }
    }
}

class FakeSyncStateDao : SyncStateDao {
    var row: SyncStateEntity? = null
    override suspend fun upsert(state: SyncStateEntity) { row = state }
    override suspend fun get(): SyncStateEntity? = row
    override suspend fun bumpDesiredGeneration() {
        row = row!!.copy(desiredGeneration = row!!.desiredGeneration + 1)
    }
    override suspend fun setCompletedGeneration(generation: Long) {
        row = row!!.copy(completedGeneration = generation)
    }
    override suspend fun updateScanCheckpoint(lastModifiedMs: Long, lastId: Long, runId: String?) {
        row = row!!.copy(lastScanModifiedMs = lastModifiedMs, lastMediaStoreId = lastId, scanRunId = runId)
    }
    override suspend fun updateFullReconcile(nowMs: Long) {
        row = row!!.copy(lastFullReconcileMs = nowMs)
    }
    override suspend fun updateState(state: String, reasonCode: String?) {
        row = row!!.copy(state = state, reasonCode = reasonCode)
    }
}

class FakeScheduler : TaskScheduler {
    val syncCalls = mutableListOf<Pair<String, Boolean>>()
    val renderCalls = mutableListOf<Pair<String, Long>>()
    override fun scheduleSync(accessScope: String, includeVideo: Boolean) { syncCalls.add(accessScope to includeVideo) }
    override fun scheduleRender(projectId: String, revision: Long) { renderCalls.add(projectId to revision) }
}
