package com.xianying.beta.domain.state

enum class ProjectState { PENDING, SCANNING, INDEXING, SEARCHABLE, PLANNING, RENDERING, PARTIAL_READY, FAILED, EXPORTED }

enum class FlowType { INDEX, RENDER }

data class TaskState(val state: ProjectState, val flowType: FlowType, val reasonCode: String? = null)

sealed class TransitionResult {
    data class Accepted(val next: TaskState) : TransitionResult()
    data class Rejected(val code: String, val message: String) : TransitionResult()
}

object ProjectStateMachine {

    // 迁移表来自 BFD 表8-2；FAILED 的进入条件"重试耗尽或不可恢复错误"
    // 适用于全部活动阶段，因此活动阶段均可携带 reasonCode 进入 FAILED。
    private val allowed = mapOf(
        ProjectState.PENDING to setOf(ProjectState.SCANNING, ProjectState.RENDERING, ProjectState.FAILED),
        ProjectState.SCANNING to setOf(ProjectState.INDEXING, ProjectState.SCANNING, ProjectState.FAILED),
        ProjectState.INDEXING to setOf(ProjectState.SEARCHABLE, ProjectState.PARTIAL_READY, ProjectState.INDEXING, ProjectState.FAILED),
        ProjectState.SEARCHABLE to setOf(ProjectState.PLANNING),
        ProjectState.PLANNING to setOf(ProjectState.RENDERING, ProjectState.SEARCHABLE, ProjectState.FAILED),
        ProjectState.RENDERING to setOf(ProjectState.EXPORTED, ProjectState.PARTIAL_READY, ProjectState.FAILED),
        ProjectState.PARTIAL_READY to setOf(ProjectState.INDEXING, ProjectState.RENDERING, ProjectState.SEARCHABLE),
        ProjectState.FAILED to setOf(ProjectState.SCANNING, ProjectState.INDEXING, ProjectState.PLANNING, ProjectState.RENDERING),
        ProjectState.EXPORTED to setOf(ProjectState.RENDERING, ProjectState.PLANNING),
    )

    private val reasonPattern = Regex("[A-Z0-9_]+")

    fun transition(current: TaskState, target: ProjectState, reasonCode: String? = null): TransitionResult {
        if (target !in allowed.getValue(current.state)) {
            return TransitionResult.Rejected("ILLEGAL_TRANSITION", "当前状态不允许该迁移")
        }
        val targetFlow = when (target) {
            ProjectState.SCANNING, ProjectState.INDEXING, ProjectState.SEARCHABLE -> FlowType.INDEX
            ProjectState.PLANNING, ProjectState.RENDERING, ProjectState.EXPORTED -> FlowType.RENDER
            else -> current.flowType
        }
        if (targetFlow != current.flowType) {
            val crossFlowAllowed =
                (current.state == ProjectState.SEARCHABLE && target == ProjectState.PLANNING) ||
                    (current.state == ProjectState.PLANNING && target == ProjectState.SEARCHABLE)
            if (!crossFlowAllowed) {
                return TransitionResult.Rejected("FLOW_MISMATCH", "该迁移与当前任务流不符")
            }
        }
        if (target == ProjectState.FAILED || target == ProjectState.PARTIAL_READY) {
            if (reasonCode.isNullOrBlank()) {
                return TransitionResult.Rejected("REASON_REQUIRED", "该状态必须携带原因码")
            }
        }
        if (reasonCode != null && !reasonPattern.matches(reasonCode)) {
            return TransitionResult.Rejected("REASON_FORMAT", "原因码格式不合法")
        }
        return TransitionResult.Accepted(TaskState(target, targetFlow, reasonCode))
    }
}
