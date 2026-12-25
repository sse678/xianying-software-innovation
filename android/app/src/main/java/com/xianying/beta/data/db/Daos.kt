package com.xianying.beta.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert

@Dao
interface AssetDao {
    @Upsert
    suspend fun upsert(assets: List<AssetEntity>)

    @Query("SELECT * FROM assets")
    suspend fun all(): List<AssetEntity>

    @Query("SELECT * FROM assets WHERE id IN (:ids)")
    suspend fun byIds(ids: List<String>): List<AssetEntity>

    @Query("SELECT * FROM assets WHERE indexState = :state")
    suspend fun byIndexState(state: String): List<AssetEntity>

    @Query("SELECT COUNT(*) FROM assets WHERE indexState = :state")
    suspend fun countByIndexState(state: String): Int

    @Query("DELETE FROM assets WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("UPDATE assets SET eventId = :eventId WHERE id IN (:ids)")
    suspend fun assignEvent(ids: List<String>, eventId: String?)
}

@Dao
interface EmbeddingDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(embeddings: List<EmbeddingEntity>)

    @Query("SELECT * FROM embeddings WHERE assetFingerprint = :fingerprint AND modelVersion = :modelVersion AND preprocessVersion = :preprocessVersion")
    suspend fun find(fingerprint: String, modelVersion: String, preprocessVersion: String): EmbeddingEntity?

    @Query("SELECT * FROM embeddings WHERE modelVersion = :modelVersion AND preprocessVersion = :preprocessVersion")
    suspend fun byVersion(modelVersion: String, preprocessVersion: String): List<EmbeddingEntity>

    @Query("SELECT COUNT(*) FROM embeddings")
    suspend fun count(): Int
}

@Dao
interface EventDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEvents(events: List<EventEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertRefs(refs: List<EventAssetRef>)

    @Query("DELETE FROM event_assets WHERE eventId IN (:eventIds)")
    suspend fun deleteRefs(eventIds: List<String>)

    @Query("DELETE FROM events WHERE id IN (:eventIds)")
    suspend fun deleteEvents(eventIds: List<String>)

    @Query("SELECT * FROM events ORDER BY startMs, id")
    suspend fun allEvents(): List<EventEntity>

    @Query("SELECT * FROM event_assets")
    suspend fun allRefs(): List<EventAssetRef>

    @Transaction
    suspend fun rebuild(events: List<EventEntity>, refs: List<EventAssetRef>, removedEventIds: List<String>) {
        if (removedEventIds.isNotEmpty()) {
            deleteRefs(removedEventIds)
            deleteEvents(removedEventIds)
        }
        insertEvents(events)
        insertRefs(refs)
    }
}

@Dao
interface ProjectDao {
    @Upsert
    suspend fun upsert(project: ProjectEntity)

    @Query("SELECT * FROM projects WHERE id = :id")
    suspend fun byId(id: String): ProjectEntity?

    @Query("UPDATE projects SET state = :state, flowType = :flowType, reasonCode = :reasonCode WHERE id = :id")
    suspend fun updateState(id: String, state: String, flowType: String, reasonCode: String?)

    @Query("UPDATE projects SET currentRevision = :revision WHERE id = :id")
    suspend fun updateRevision(id: String, revision: Long)
}

@Dao
interface EdlDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertEdl(edl: EdlEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertShots(shots: List<ShotEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertEvidence(evidence: List<CaptionEvidenceEntity>)

    @Transaction
    suspend fun insertRevision(
        edl: EdlEntity,
        shots: List<ShotEntity>,
        evidence: List<CaptionEvidenceEntity>,
    ) {
        insertEdl(edl)
        insertShots(shots)
        if (evidence.isNotEmpty()) insertEvidence(evidence)
    }

    @Query("SELECT * FROM edls WHERE projectId = :projectId AND revision = :revision")
    suspend fun edl(projectId: String, revision: Long): EdlEntity?

    @Query("SELECT * FROM shots WHERE projectId = :projectId AND revision = :revision ORDER BY orderIndex")
    suspend fun shots(projectId: String, revision: Long): List<ShotEntity>

    @Query("SELECT * FROM caption_evidence WHERE projectId = :projectId AND revision = :revision ORDER BY shotOrder, position")
    suspend fun evidence(projectId: String, revision: Long): List<CaptionEvidenceEntity>

    @Query("SELECT COALESCE(MAX(revision), 0) FROM edls WHERE projectId = :projectId")
    suspend fun latestRevision(projectId: String): Long
}

@Dao
interface SegmentDao {
    @Upsert
    suspend fun upsert(segment: SegmentEntity)

    @Upsert
    suspend fun upsertRefs(refs: List<RevisionSegmentRef>)

    @Query("SELECT * FROM segments WHERE cacheKey = :cacheKey")
    suspend fun byKey(cacheKey: String): SegmentEntity?

    @Query("SELECT * FROM segments WHERE cacheKey IN (:keys)")
    suspend fun byKeys(keys: List<String>): List<SegmentEntity>

    @Query("SELECT * FROM revision_segments WHERE projectId = :projectId AND revision = :revision ORDER BY orderIndex")
    suspend fun refs(projectId: String, revision: Long): List<RevisionSegmentRef>

    @Query("UPDATE segments SET status = :status, updatedAtMs = :nowMs WHERE cacheKey = :cacheKey")
    suspend fun updateStatus(cacheKey: String, status: String, nowMs: Long)
}

@Dao
interface OutputDao {
    @Upsert
    suspend fun upsert(output: OutputEntity)

    @Query("SELECT * FROM outputs WHERE projectRevisionHash = :hash")
    suspend fun byHash(hash: String): OutputEntity?

    @Query("SELECT * FROM outputs WHERE projectId = :projectId ORDER BY revision DESC")
    suspend fun byProject(projectId: String): List<OutputEntity>

    @Query("UPDATE outputs SET mediaStoreUri = :uri WHERE projectRevisionHash = :hash")
    suspend fun updateMediaStoreUri(hash: String, uri: String)
}

@Dao
interface SyncStateDao {
    @Upsert
    suspend fun upsert(state: SyncStateEntity)

    @Query("SELECT * FROM sync_state WHERE id = 0")
    suspend fun get(): SyncStateEntity?

    @Query("UPDATE sync_state SET desiredGeneration = desiredGeneration + 1 WHERE id = 0")
    suspend fun bumpDesiredGeneration()

    @Query("UPDATE sync_state SET completedGeneration = :generation WHERE id = 0")
    suspend fun setCompletedGeneration(generation: Long)

    @Query("UPDATE sync_state SET lastScanModifiedMs = :lastModifiedMs, lastMediaStoreId = :lastId, scanRunId = :runId WHERE id = 0")
    suspend fun updateScanCheckpoint(lastModifiedMs: Long, lastId: Long, runId: String?)

    @Query("UPDATE sync_state SET lastFullReconcileMs = :nowMs WHERE id = 0")
    suspend fun updateFullReconcile(nowMs: Long)

    @Query("UPDATE sync_state SET state = :state, reasonCode = :reasonCode WHERE id = 0")
    suspend fun updateState(state: String, reasonCode: String?)
}
