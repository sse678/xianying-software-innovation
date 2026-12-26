package com.xianying.beta.usecase

import com.xianying.beta.data.db.AccessScope
import com.xianying.beta.data.db.EdlDao
import com.xianying.beta.data.db.ProjectDao
import com.xianying.beta.data.db.SegmentDao
import com.xianying.beta.domain.state.FlowType
import com.xianying.beta.domain.state.ProjectState
import com.xianying.beta.domain.state.ProjectStateMachine
import com.xianying.beta.domain.state.TaskState
import com.xianying.beta.domain.state.TransitionResult

sealed class RetryOutcome {
    data class Scheduled(val action: String) : RetryOutcome()
    data class Rejected(val reasonCode: String) : RetryOutcome()
}

/**
 * FAILED 项目重试：INDEX 流按当前真实授权范围重新扫描（不越权 FULL），
 * 并把项目从 FAILED 迁移到状态机允许的恢复态 INDEXING（flowType=INDEX、reasonCode=null）；
 * 预览页轮询调用 reconcileIndexRetry，按真实 sync 状态推进到 SEARCHABLE 或退回 FAILED，
 * 避免项目停留在无 UI 出口的状态。RENDER 流保持原有逻辑：重新调度渲染，状态迁移由 RenderWorker 持久化。
 * accessScopeProvider 返回 null 表示当前无可用相册授权，拒绝重试且不调度扫描。
 */
class RetryTaskUseCase(
    private val projectDao: ProjectDao,
    private val startScan: StartScanUseCase,
    private val scheduler: TaskScheduler,
    private val accessScopeProvider: () -> Pair<AccessScope, Boolean>? = { AccessScope.FULL to true },
) {
    suspend fun retry(projectId: String): RetryOutcome {
        val project = projectDao.byId(projectId) ?: return RetryOutcome.Rejected("PROJECT_MISSING")
        if (project.state != ProjectState.FAILED.name) return RetryOutcome.Rejected("NOT_FAILED")
        return when (FlowType.valueOf(project.flowType)) {
            FlowType.INDEX -> {
                val (scope, includeVideo) = accessScopeProvider()
                    ?: return RetryOutcome.Rejected("PERMISSION_REVOKED")
                startScan.start(scope, includeVideo = includeVideo)
                val recovery = ProjectStateMachine.transition(
                    TaskState(ProjectState.FAILED, FlowType.INDEX),
                    ProjectState.INDEXING,
                )
                if (recovery is TransitionResult.Accepted) {
                    projectDao.updateState(
                        projectId,
                        recovery.next.state.name,
                        recovery.next.flowType.name,
                        recovery.next.reasonCode,
                    )
                }
                RetryOutcome.Scheduled("SYNC")
            }
            FlowType.RENDER -> {
                if (project.currentRevision < 1) return RetryOutcome.Rejected("REVISION_MISSING")
                scheduler.scheduleRender(projectId, project.currentRevision)
                RetryOutcome.Scheduled("RENDER")
            }
        }
    }

    /**
     * 索引重试期间的进度收敛（预览页轮询调用）：
     * - 项目处于 INDEXING/SCANNING 且 sync 已完成 SEARCHABLE → 迁移到 SEARCHABLE（清 reasonCode）；
     * - sync 变为 FAILED → 退回 FAILED（reasonCode 保证匹配 [A-Z0-9_]+）以便用户再次重试；
     * - 其它状态保持不动返回 false。返回 true 表示项目状态发生了持久化变更。
     */
    suspend fun reconcileIndexRetry(
        projectId: String,
        syncState: String,
        syncReason: String?,
    ): Boolean {
        val project = projectDao.byId(projectId) ?: return false
        val currentState = runCatching { ProjectState.valueOf(project.state) }.getOrNull() ?: return false
        if (project.flowType != FlowType.INDEX.name ||
            (currentState != ProjectState.INDEXING && currentState != ProjectState.SCANNING)
        ) {
            return false
        }
        val current = TaskState(currentState, FlowType.INDEX, project.reasonCode)
        return when (syncState) {
            ProjectState.SEARCHABLE.name -> {
                val via = if (currentState == ProjectState.SCANNING) {
                    (ProjectStateMachine.transition(current, ProjectState.INDEXING) as? TransitionResult.Accepted)?.next
                } else {
                    current
                } ?: return false
                val accepted = ProjectStateMachine.transition(via, ProjectState.SEARCHABLE)
                    as? TransitionResult.Accepted ?: return false
                projectDao.updateState(projectId, accepted.next.state.name, accepted.next.flowType.name, null)
                true
            }
            "FAILED" -> {
                val safeReason = syncReason?.takeIf { it.matches(Regex("[A-Z0-9_]+")) } ?: "INDEX_RETRY_FAILED"
                val accepted = ProjectStateMachine.transition(current, ProjectState.FAILED, safeReason)
                    as? TransitionResult.Accepted ?: return false
                projectDao.updateState(
                    projectId,
                    accepted.next.state.name,
                    accepted.next.flowType.name,
                    accepted.next.reasonCode,
                )
                true
            }
            else -> false
        }
    }
}

sealed class ExportOutcome {
    data class Scheduled(val projectId: String, val revision: Long) : ExportOutcome()
    data class Rejected(val reasonCode: String) : ExportOutcome()
}

/** 手动导出：只校验状态机与 EDL 存在性，渲染与状态持久化由 RenderWorker 执行。 */
class ExportUseCase(
    private val projectDao: ProjectDao,
    private val edlDao: EdlDao,
    private val segmentDao: SegmentDao,
    private val scheduler: TaskScheduler,
) {
    suspend fun export(projectId: String, revision: Long? = null): ExportOutcome {
        val project = projectDao.byId(projectId) ?: return ExportOutcome.Rejected("PROJECT_MISSING")
        val target = revision ?: edlDao.latestRevision(projectId)
        if (target < 1 || edlDao.edl(projectId, target) == null || segmentDao.refs(projectId, target).isEmpty()) {
            return ExportOutcome.Rejected("EDL_MISSING")
        }
        val current = TaskState(
            ProjectState.valueOf(project.state),
            FlowType.valueOf(project.flowType),
            project.reasonCode,
        )
        val rendering = ProjectStateMachine.transition(current, ProjectState.RENDERING)
        if (rendering is TransitionResult.Rejected) return ExportOutcome.Rejected(rendering.code)
        scheduler.scheduleRender(projectId, target)
        return ExportOutcome.Scheduled(projectId, target)
    }
}
