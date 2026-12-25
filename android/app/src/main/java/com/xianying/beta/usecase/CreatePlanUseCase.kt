package com.xianying.beta.usecase

import com.xianying.beta.data.db.AssetDao
import com.xianying.beta.data.db.EdlDao
import com.xianying.beta.data.db.EmbeddingDao
import com.xianying.beta.data.db.EventDao
import com.xianying.beta.data.db.ProjectDao
import com.xianying.beta.data.db.ProjectEntity
import com.xianying.beta.data.db.RevisionSegmentRef
import com.xianying.beta.data.db.SegmentDao
import com.xianying.beta.data.db.buildEventClusters
import com.xianying.beta.data.db.toEdlBundle
import com.xianying.beta.data.db.toEmbeddingRecord
import com.xianying.beta.data.db.toMediaAsset
import com.xianying.beta.data.index.IndexVersions
import com.xianying.beta.domain.anchor.AnchorPlanner
import com.xianying.beta.domain.edl.EdlValidationResult
import com.xianying.beta.domain.edl.EdlValidator
import com.xianying.beta.domain.intent.IntentParser
import com.xianying.beta.domain.model.EditDecisionList
import com.xianying.beta.domain.model.EdlSource
import com.xianying.beta.domain.model.IntentSpec
import com.xianying.beta.domain.model.ParseStatus
import com.xianying.beta.domain.narrative.NarrativePlanner
import com.xianying.beta.domain.narrative.NarrativeResult
import com.xianying.beta.domain.narrative.ShotCacheKey
import com.xianying.beta.domain.retrieval.RetrievalService
import com.xianying.beta.domain.state.FlowType
import com.xianying.beta.domain.state.ProjectState
import com.xianying.beta.domain.state.ProjectStateMachine
import com.xianying.beta.domain.state.TaskState
import com.xianying.beta.domain.state.TransitionResult
import java.util.UUID

sealed class PlanOutcome {
    data class Created(val projectId: String, val revision: Long, val edl: EditDecisionList, val intent: IntentSpec) : PlanOutcome()
    data class Rejected(val reasonCode: String, val intent: IntentSpec, val projectId: String?) : PlanOutcome()
}

/**
 * 意图 -> 检索 -> 锚点 -> 叙事 -> 校验 -> 字幕 -> 修订持久化。
 * UNSUPPORTED 停止且不建项目；PARTIAL 返回缺失字段等待补全；
 * 素材不足/EDL 无效时项目落 FAILED（初始创建即 FAILED，非迁移）。
 */
class CreatePlanUseCase(
    private val assetDao: AssetDao,
    private val embeddingDao: EmbeddingDao,
    private val eventDao: EventDao,
    private val projectDao: ProjectDao,
    private val edlDao: EdlDao,
    private val segmentDao: SegmentDao,
    private val embedder: TextEmbedder,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val newProjectId: () -> String = { "p-" + UUID.randomUUID() },
) {

    suspend fun create(intentText: String): PlanOutcome {
        val intent = IntentParser().parse(intentText, nowMs())
        if (intent.status == ParseStatus.UNSUPPORTED) {
            return PlanOutcome.Rejected("INTENT_UNSUPPORTED", intent, null)
        }
        if (intent.prompts.isEmpty()) {
            return PlanOutcome.Rejected("INTENT_INCOMPLETE", intent, null)
        }
        val projectId = newProjectId()
        val assets = assetDao.byIndexState("INDEXED").map { it.toMediaAsset() }
        val embeddings = embeddingDao
            .byVersion(IndexVersions.MODEL_VERSION, IndexVersions.PREPROCESS_VERSION)
            .associateBy { it.assetFingerprint }
        val vectors = assets.mapNotNull { asset ->
            embeddings[asset.fingerprint]?.let { asset.id to it.toEmbeddingRecord().vector }
        }.toMap()
        val queryVectors = intent.prompts.map { embedder.embed(it) }
        val candidates = RetrievalService().retrieve(queryVectors, assets, vectors, intent.timeRange)
        val events = buildEventClusters(eventDao.allEvents(), eventDao.allRefs())
        val anchors = AnchorPlanner().plan(candidates, events, assets)
        val narrative = NarrativePlanner().plan(anchors, candidates, events, assets)
        if (narrative is NarrativeResult.Failure) {
            return failProject(projectId, intentText, narrative.reasonCode, intent)
        }
        val assetById = assets.associateBy { it.id }
        val shots = (narrative as NarrativeResult.Success).shots.map { shot ->
            val asset = assetById.getValue(shot.assetId)
            val caption = dateCaption(asset)
            shot.copy(
                caption = caption,
                cacheKey = ShotCacheKey.compute(asset.fingerprint, shot.inMs, shot.outMs, caption?.text),
            )
        }
        val draft = EditDecisionList(projectId, 1, 30_000, shots, EdlSource.LOCAL_TEMPLATE)
        val validation = EdlValidator().validateWithFallback(draft, assets) { draft }
        if (validation is EdlValidationResult.Failed) {
            return failProject(projectId, intentText, "EDL_INVALID", intent)
        }
        val edl = (validation as EdlValidationResult.Valid).edl
        projectDao.upsert(ProjectEntity(projectId, nowMs(), intentText, ProjectState.SEARCHABLE.name, FlowType.INDEX.name, null, 0))
        val planning = ProjectStateMachine.transition(
            TaskState(ProjectState.SEARCHABLE, FlowType.INDEX),
            ProjectState.PLANNING,
        )
        check(planning is TransitionResult.Accepted) { "SEARCHABLE->PLANNING must be legal" }
        projectDao.updateState(projectId, ProjectState.PLANNING.name, FlowType.RENDER.name, null)
        val bundle = edl.toEdlBundle()
        edlDao.insertRevision(bundle.edl, bundle.shots, bundle.evidence)
        segmentDao.upsertRefs(edl.shots.map { RevisionSegmentRef(projectId, edl.revision, it.order, it.cacheKey) })
        projectDao.updateRevision(projectId, edl.revision)
        return PlanOutcome.Created(projectId, edl.revision, edl, intent)
    }

    private suspend fun failProject(projectId: String, intentText: String, reasonCode: String, intent: IntentSpec): PlanOutcome {
        projectDao.upsert(ProjectEntity(projectId, nowMs(), intentText, ProjectState.FAILED.name, FlowType.INDEX.name, reasonCode, 0))
        return PlanOutcome.Rejected(reasonCode, intent, projectId)
    }
}
