package com.xianying.beta.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "assets",
    indices = [Index("sourceUri", unique = true), Index("eventId"), Index("dateMs")],
)
data class AssetEntity(
    @PrimaryKey val id: String,
    val sourceUri: String,
    val dateModified: Long,
    val sizeBytes: Long,
    val type: String,
    val dateMs: Long,
    val latitude: Double?,
    val longitude: Double?,
    val qualityScore: Float,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val fingerprint: String,
    val eventId: String?,
    val indexState: String,
    val accessScope: String,
)

@Entity(
    tableName = "embeddings",
    primaryKeys = ["assetFingerprint", "modelVersion", "preprocessVersion"],
)
data class EmbeddingEntity(
    val assetFingerprint: String,
    val modelVersion: String,
    val preprocessVersion: String,
    val vector: ByteArray,
    val dim: Int,
)

@Entity(tableName = "events", indices = [Index("startMs")])
data class EventEntity(
    @PrimaryKey val id: String,
    val startMs: Long,
    val endMs: Long,
    val representativeLocation: String?,
)

@Entity(tableName = "event_assets", primaryKeys = ["eventId", "assetId"])
data class EventAssetRef(
    val eventId: String,
    val assetId: String,
    val position: Int,
)

@Entity(tableName = "projects")
data class ProjectEntity(
    @PrimaryKey val id: String,
    val createdAtMs: Long,
    val intentRawText: String,
    val state: String,
    val flowType: String,
    val reasonCode: String?,
    val currentRevision: Long,
)

@Entity(tableName = "edls", primaryKeys = ["projectId", "revision"])
data class EdlEntity(
    val projectId: String,
    val revision: Long,
    val targetDurationMs: Int,
    val source: String,
    val audioPolicyVersion: String,
)

@Entity(tableName = "shots", primaryKeys = ["projectId", "revision", "orderIndex"])
data class ShotEntity(
    val projectId: String,
    val revision: Long,
    val orderIndex: Int,
    val assetId: String,
    val inMs: Long,
    val outMs: Long,
    val role: String,
    val durationMs: Long,
    val captionText: String?,
    val cacheKey: String,
)

@Entity(tableName = "caption_evidence", primaryKeys = ["projectId", "revision", "shotOrder", "position"])
data class CaptionEvidenceEntity(
    val projectId: String,
    val revision: Long,
    val shotOrder: Int,
    val position: Int,
    val sourceType: String,
    val sourceId: String,
    val factText: String,
    val status: String,
)

@Entity(tableName = "segments")
data class SegmentEntity(
    @PrimaryKey val cacheKey: String,
    val filePath: String,
    val sizeBytes: Long,
    val sha256: String,
    val status: String,
    val updatedAtMs: Long,
)

@Entity(tableName = "revision_segments", primaryKeys = ["projectId", "revision", "orderIndex"])
data class RevisionSegmentRef(
    val projectId: String,
    val revision: Long,
    val orderIndex: Int,
    val cacheKey: String,
)

@Entity(tableName = "outputs")
data class OutputEntity(
    @PrimaryKey val projectRevisionHash: String,
    val projectId: String,
    val revision: Long,
    val filePath: String,
    val sizeBytes: Long,
    val sha256: String,
    val mediaStoreUri: String?,
    val createdAtMs: Long,
)

@Entity(tableName = "sync_state")
data class SyncStateEntity(
    @PrimaryKey val id: Int = 0,
    val desiredGeneration: Long,
    val completedGeneration: Long,
    val lastScanModifiedMs: Long,
    val lastFullReconcileMs: Long,
    val scanRunId: String?,
    val lastMediaStoreId: Long,
    val state: String,
    val reasonCode: String?,
)

