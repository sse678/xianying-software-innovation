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

/** FAILED 项目重试：INDEX 流重新扫描；RENDER 流重新调度渲染（状态迁移由 Worker 持久化）。 */
class RetryTaskUseCase(
    private val projectDao: ProjectDao,
    private val startScan: StartScanUseCase,
    private val scheduler: TaskScheduler,
) {
    suspend fun retry(projectId: String): RetryOutcome {
        val project = projectDao.byId(projectId) ?: return RetryOutcome.Rejected("PROJECT_MISSING")
        if (project.state != ProjectState.FAILED.name) return RetryOutcome.Rejected("NOT_FAILED")
        return when (FlowType.valueOf(project.flowType)) {
            FlowType.INDEX -> {
                startScan.start(AccessScope.FULL, includeVideo = true)
                RetryOutcome.Scheduled("SYNC")
            }
            FlowType.RENDER -> {
                if (project.currentRevision < 1) return RetryOutcome.Rejected("REVISION_MISSING")
                scheduler.scheduleRender(projectId, project.currentRevision)
                RetryOutcome.Scheduled("RENDER")
            }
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
