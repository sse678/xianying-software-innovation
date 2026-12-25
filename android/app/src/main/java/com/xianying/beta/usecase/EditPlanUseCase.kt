package com.xianying.beta.usecase

import com.xianying.beta.data.db.AssetDao
import com.xianying.beta.data.db.EdlDao
import com.xianying.beta.data.db.ProjectDao
import com.xianying.beta.data.db.RevisionSegmentRef
import com.xianying.beta.data.db.SegmentDao
import com.xianying.beta.data.db.buildEdl
import com.xianying.beta.data.db.toEdlBundle
import com.xianying.beta.data.db.toMediaAsset
import com.xianying.beta.domain.caption.CaptionService
import com.xianying.beta.domain.edl.EdlValidator
import com.xianying.beta.domain.model.AssetType
import com.xianying.beta.domain.model.CaptionEvidence
import com.xianying.beta.domain.model.EditDecisionList
import com.xianying.beta.domain.model.EvidenceSourceType
import com.xianying.beta.domain.model.EvidenceStatus
import com.xianying.beta.domain.narrative.ShotCacheKey
import com.xianying.beta.domain.state.FlowType
import com.xianying.beta.domain.state.ProjectState
import com.xianying.beta.domain.state.ProjectStateMachine
import com.xianying.beta.domain.state.TaskState
import com.xianying.beta.domain.state.TransitionResult

sealed class EditOutcome {
    data class Saved(val projectId: String, val revision: Long, val edl: EditDecisionList) : EditOutcome()
    data class Rejected(val reasonCode: String) : EditOutcome()
}

/**
 * BFD 10.3：单镜头替换 / 有证据字幕修改；总时长 25–35s 由校验器保证；
 * 每次编辑生成新修订（ABORT 防覆盖），旧成片与旧修订保留。
 */
class EditPlanUseCase(
    private val assetDao: AssetDao,
    private val projectDao: ProjectDao,
    private val edlDao: EdlDao,
    private val segmentDao: SegmentDao,
) {

    suspend fun replaceShot(projectId: String, shotOrder: Int, newAssetId: String): EditOutcome {
        val context = load(projectId) ?: return EditOutcome.Rejected("EDL_MISSING")
        val asset = assetDao.byIds(listOf(newAssetId)).firstOrNull()
            ?: return EditOutcome.Rejected("ASSET_MISSING")
        if (asset.type != AssetType.PHOTO.name) return EditOutcome.Rejected("ASSET_TYPE_INVALID")
        if (asset.indexState != "INDEXED") return EditOutcome.Rejected("ASSET_NOT_INDEXED")
        val old = context.edl.shots.firstOrNull { it.order == shotOrder }
            ?: return EditOutcome.Rejected("SHOT_MISSING")
        val mediaAsset = asset.toMediaAsset()
        val caption = dateCaption(mediaAsset)
        val replacement = old.copy(
            assetId = newAssetId,
            caption = caption,
            cacheKey = ShotCacheKey.compute(asset.fingerprint, old.inMs, old.outMs, caption?.text),
        )
        return save(context, replacement)
    }

    suspend fun editCaption(projectId: String, shotOrder: Int, newText: String?): EditOutcome {
        val context = load(projectId) ?: return EditOutcome.Rejected("EDL_MISSING")
        val old = context.edl.shots.firstOrNull { it.order == shotOrder }
            ?: return EditOutcome.Rejected("SHOT_MISSING")
        val caption = if (newText == null) {
            null
        } else {
            CaptionService().buildCaption(
                listOf(
                    CaptionEvidence(
                        sourceType = EvidenceSourceType.USER_INPUT,
                        sourceId = "user-input",
                        factText = newText.trim(),
                        status = EvidenceStatus.CONFIRMED,
                    ),
                ),
            ) ?: return EditOutcome.Rejected("CAPTION_INVALID")
        }
        val asset = assetDao.byIds(listOf(old.assetId)).firstOrNull()
            ?: return EditOutcome.Rejected("ASSET_MISSING")
        val replacement = old.copy(
            caption = caption,
            cacheKey = ShotCacheKey.compute(asset.fingerprint, old.inMs, old.outMs, caption?.text),
        )
        return save(context, replacement)
    }

    private class Context(val project: com.xianying.beta.data.db.ProjectEntity, val edl: EditDecisionList)

    private suspend fun load(projectId: String): Context? {
        val project = projectDao.byId(projectId) ?: return null
        val revision = edlDao.latestRevision(projectId)
        val edlEntity = edlDao.edl(projectId, revision) ?: return null
        val edl = buildEdl(edlEntity, edlDao.shots(projectId, revision), edlDao.evidence(projectId, revision))
        return Context(project, edl)
    }

    private suspend fun save(context: Context, replacement: com.xianying.beta.domain.model.Shot): EditOutcome {
        val projectId = context.project.id
        val newRevision = context.edl.revision + 1
        val shots = context.edl.shots.map { if (it.order == replacement.order) replacement else it }
        val newEdl = context.edl.copy(revision = newRevision, shots = shots)
        val assets = assetDao.all().map { it.toMediaAsset() }
        if (EdlValidator().validate(newEdl, assets).isNotEmpty()) {
            return EditOutcome.Rejected("EDL_INVALID")
        }
        if (context.project.state != ProjectState.PLANNING.name) {
            val current = TaskState(
                ProjectState.valueOf(context.project.state),
                FlowType.valueOf(context.project.flowType),
                context.project.reasonCode,
            )
            val planning = ProjectStateMachine.transition(current, ProjectState.PLANNING)
            if (planning is TransitionResult.Rejected) return EditOutcome.Rejected(planning.code)
        }
        val bundle = newEdl.toEdlBundle()
        edlDao.insertRevision(bundle.edl, bundle.shots, bundle.evidence)
        segmentDao.upsertRefs(shots.map { RevisionSegmentRef(projectId, newRevision, it.order, it.cacheKey) })
        projectDao.updateRevision(projectId, newRevision)
        projectDao.updateState(projectId, ProjectState.PLANNING.name, FlowType.RENDER.name, null)
        return EditOutcome.Saved(projectId, newRevision, newEdl)
    }
}
