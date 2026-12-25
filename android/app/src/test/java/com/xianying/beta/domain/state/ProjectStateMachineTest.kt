package com.xianying.beta.domain.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectStateMachineTest {

    private fun accept(current: TaskState, target: ProjectState, reason: String? = null): TaskState {
        val result = ProjectStateMachine.transition(current, target, reason)
        assertTrue("expected Accepted but was $result", result is TransitionResult.Accepted)
        return (result as TransitionResult.Accepted).next
    }

    private fun rejectCode(current: TaskState, target: ProjectState, reason: String? = null): String {
        val result = ProjectStateMachine.transition(current, target, reason)
        assertTrue("expected Rejected but was $result", result is TransitionResult.Rejected)
        return (result as TransitionResult.Rejected).code
    }

    @Test
    fun indexChainFollowsTable() {
        var s = accept(TaskState(ProjectState.PENDING, FlowType.INDEX), ProjectState.SCANNING)
        assertEquals(FlowType.INDEX, s.flowType)
        s = accept(s, ProjectState.INDEXING)
        s = accept(s, ProjectState.SEARCHABLE)
        assertEquals(ProjectState.SEARCHABLE, s.state)
    }

    @Test
    fun renderChainFollowsTable() {
        var s = accept(TaskState(ProjectState.SEARCHABLE, FlowType.INDEX), ProjectState.PLANNING)
        assertEquals(FlowType.RENDER, s.flowType)
        s = accept(s, ProjectState.RENDERING)
        s = accept(s, ProjectState.EXPORTED)
        assertEquals(ProjectState.EXPORTED, s.state)
    }

    @Test
    fun pendingRenderFlowGoesToRendering() {
        accept(TaskState(ProjectState.PENDING, FlowType.RENDER), ProjectState.RENDERING)
        assertEquals(
            "FLOW_MISMATCH",
            rejectCode(TaskState(ProjectState.PENDING, FlowType.RENDER), ProjectState.SCANNING),
        )
        assertEquals(
            "FLOW_MISMATCH",
            rejectCode(TaskState(ProjectState.PENDING, FlowType.INDEX), ProjectState.RENDERING),
        )
    }

    @Test
    fun illegalJumpsRejected() {
        assertEquals(
            "ILLEGAL_TRANSITION",
            rejectCode(TaskState(ProjectState.PENDING, FlowType.INDEX), ProjectState.EXPORTED),
        )
        assertEquals(
            "ILLEGAL_TRANSITION",
            rejectCode(TaskState(ProjectState.SCANNING, FlowType.INDEX), ProjectState.PLANNING),
        )
    }

    @Test
    fun failedRequiresSanitizedReasonCode() {
        val current = TaskState(ProjectState.INDEXING, FlowType.INDEX)
        assertEquals("REASON_REQUIRED", rejectCode(current, ProjectState.FAILED, null))
        assertEquals("REASON_REQUIRED", rejectCode(current, ProjectState.FAILED, " "))
        assertEquals("REASON_FORMAT", rejectCode(current, ProjectState.FAILED, "C:\\private\\path"))
        val next = accept(current, ProjectState.FAILED, "RETRY_EXHAUSTED")
        assertEquals("RETRY_EXHAUSTED", next.reasonCode)
    }

    @Test
    fun partialReadyResumeRespectsFlow() {
        val indexPartial = accept(
            TaskState(ProjectState.INDEXING, FlowType.INDEX), ProjectState.PARTIAL_READY, "PARTIAL_GRANT",
        )
        accept(indexPartial, ProjectState.INDEXING)
        accept(indexPartial, ProjectState.SEARCHABLE)
        assertEquals("FLOW_MISMATCH", rejectCode(indexPartial, ProjectState.RENDERING))
        val renderPartial = accept(
            TaskState(ProjectState.RENDERING, FlowType.RENDER), ProjectState.PARTIAL_READY, "INTERRUPTED",
        )
        accept(renderPartial, ProjectState.RENDERING)
        assertEquals("FLOW_MISMATCH", rejectCode(renderPartial, ProjectState.INDEXING))
    }

    @Test
    fun failedReentersCorrespondingStage() {
        accept(TaskState(ProjectState.FAILED, FlowType.INDEX, "RETRY_EXHAUSTED"), ProjectState.INDEXING)
        accept(TaskState(ProjectState.FAILED, FlowType.RENDER, "RETRY_EXHAUSTED"), ProjectState.RENDERING)
        assertEquals(
            "ILLEGAL_TRANSITION",
            rejectCode(TaskState(ProjectState.FAILED, FlowType.RENDER, "RETRY_EXHAUSTED"), ProjectState.EXPORTED),
        )
    }

    @Test
    fun exportedStartsNewRevisionOrCreation() {
        val exported = TaskState(ProjectState.EXPORTED, FlowType.RENDER)
        accept(exported, ProjectState.RENDERING)
        accept(exported, ProjectState.PLANNING)
    }

    @Test
    fun unsupportedIntentReturnsToSearchable() {
        val next = accept(TaskState(ProjectState.PLANNING, FlowType.RENDER), ProjectState.SEARCHABLE)
        assertEquals(FlowType.INDEX, next.flowType)
    }

    @Test
    fun interruptionSelfResumeAllowed() {
        accept(TaskState(ProjectState.SCANNING, FlowType.INDEX), ProjectState.SCANNING)
        accept(TaskState(ProjectState.INDEXING, FlowType.INDEX), ProjectState.INDEXING)
    }

    @Test
    fun retryExhaustionReachesFailedFromActiveStages() {
        accept(TaskState(ProjectState.PENDING, FlowType.INDEX), ProjectState.FAILED, "INVALID_PARAMS")
        accept(TaskState(ProjectState.SCANNING, FlowType.INDEX), ProjectState.FAILED, "IO_ERROR")
        accept(TaskState(ProjectState.PLANNING, FlowType.RENDER), ProjectState.FAILED, "TEMPLATE_FAILED")
        accept(TaskState(ProjectState.RENDERING, FlowType.RENDER), ProjectState.FAILED, "RETRY_EXHAUSTED")
    }
}
