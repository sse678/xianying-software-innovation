package com.xianying.beta.data.db

import com.xianying.beta.domain.model.AssetIndexState
import com.xianying.beta.domain.model.AssetType
import com.xianying.beta.domain.model.Caption
import com.xianying.beta.domain.model.CaptionEvidence
import com.xianying.beta.domain.model.EdlSource
import com.xianying.beta.domain.model.EditDecisionList
import com.xianying.beta.domain.model.EmbeddingRecord
import com.xianying.beta.domain.model.EventCluster
import com.xianying.beta.domain.model.EvidenceSourceType
import com.xianying.beta.domain.model.EvidenceStatus
import com.xianying.beta.domain.model.MediaAsset
import com.xianying.beta.domain.model.Shot
import com.xianying.beta.domain.model.ShotRole
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class AccessScope { FULL, SELECTED, IMPORTED }

data class EdlBundle(
    val edl: EdlEntity,
    val shots: List<ShotEntity>,
    val evidence: List<CaptionEvidenceEntity>,
)

fun AssetEntity.toMediaAsset(): MediaAsset = MediaAsset(
    id = id,
    uri = sourceUri,
    type = AssetType.valueOf(type),
    dateMs = dateMs,
    latitude = latitude,
    longitude = longitude,
    qualityScore = qualityScore,
    durationMs = durationMs,
    width = width,
    height = height,
    fingerprint = fingerprint,
    eventId = eventId,
    indexState = AssetIndexState.valueOf(indexState),
)

fun EmbeddingRecord.toEntity(): EmbeddingEntity {
    val values = vector
    val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
    values.forEach { buffer.putFloat(it) }
    return EmbeddingEntity(
        assetFingerprint = assetFingerprint,
        modelVersion = modelVersion,
        preprocessVersion = preprocessVersion,
        vector = buffer.array(),
        dim = values.size,
    )
}

fun EmbeddingEntity.toEmbeddingRecord(): EmbeddingRecord {
    val buffer = ByteBuffer.wrap(vector).order(ByteOrder.LITTLE_ENDIAN)
    val values = FloatArray(dim) { buffer.getFloat() }
    return EmbeddingRecord(assetFingerprint, modelVersion, preprocessVersion, values)
}

fun EventCluster.toEntity(): EventEntity = EventEntity(id, startMs, endMs, representativeLocation)

fun EventCluster.toRefs(): List<EventAssetRef> = assetIds.mapIndexed { position, assetId -> EventAssetRef(id, assetId, position) }

fun buildEventClusters(events: List<EventEntity>, refs: List<EventAssetRef>): List<EventCluster> {
    val idsByEvent = refs.groupBy { it.eventId }
        .mapValues { (_, list) -> list.sortedBy { it.position }.map { it.assetId } }
    return events
        .sortedWith(compareBy({ it.startMs }, { it.id }))
        .map { EventCluster(it.id, it.startMs, it.endMs, it.representativeLocation, idsByEvent[it.id].orEmpty()) }
}

fun EditDecisionList.toEdlBundle(): EdlBundle {
    val edlEntity = EdlEntity(projectId, revision, targetDurationMs, source.name, audioPolicyVersion)
    val shotEntities = shots.map { shot ->
        ShotEntity(
            projectId = projectId,
            revision = revision,
            orderIndex = shot.order,
            assetId = shot.assetId,
            inMs = shot.inMs,
            outMs = shot.outMs,
            role = shot.role.name,
            durationMs = shot.durationMs,
            captionText = shot.caption?.text,
            cacheKey = shot.cacheKey,
        )
    }
    val evidenceEntities = shots.flatMap { shot ->
        shot.caption?.evidence.orEmpty().mapIndexed { position, evidence ->
            CaptionEvidenceEntity(
                projectId = projectId,
                revision = revision,
                shotOrder = shot.order,
                position = position,
                sourceType = evidence.sourceType.name,
                sourceId = evidence.sourceId,
                factText = evidence.factText,
                status = evidence.status.name,
            )
        }
    }
    return EdlBundle(edlEntity, shotEntities, evidenceEntities)
}

fun buildEdl(
    edl: EdlEntity,
    shots: List<ShotEntity>,
    evidence: List<CaptionEvidenceEntity>,
): EditDecisionList {
    val evidenceByShot = evidence.groupBy { it.shotOrder }
    val domainShots = shots.sortedBy { it.orderIndex }.map { shot ->
        val shotEvidence = evidenceByShot[shot.orderIndex].orEmpty()
            .sortedBy { it.position }
            .map {
                CaptionEvidence(
                    sourceType = EvidenceSourceType.valueOf(it.sourceType),
                    sourceId = it.sourceId,
                    factText = it.factText,
                    status = EvidenceStatus.valueOf(it.status),
                )
            }
        val caption = shot.captionText?.let { Caption(it, shotEvidence) }
        Shot(
            assetId = shot.assetId,
            inMs = shot.inMs,
            outMs = shot.outMs,
            order = shot.orderIndex,
            role = ShotRole.valueOf(shot.role),
            durationMs = shot.durationMs,
            caption = caption,
            cacheKey = shot.cacheKey,
        )
    }
    return EditDecisionList(
        projectId = edl.projectId,
        revision = edl.revision,
        targetDurationMs = edl.targetDurationMs,
        shots = domainShots,
        source = EdlSource.valueOf(edl.source),
        audioPolicyVersion = edl.audioPolicyVersion,
    )
}

