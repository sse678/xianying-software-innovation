package com.xianying.beta.data.task

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TaskFailurePolicyTest {

    @Test
    fun permissionFailureIsTerminalWithSanitizedCode() {
        val decision = TaskFailurePolicy.decide(FailureKind.PERMISSION, attempt = 1)
        assertEquals(FailureAction.FAIL, decision.action)
        assertEquals("PERMISSION_REVOKED", decision.reasonCode)
    }

    @Test
    fun missingAssetIsTerminal() {
        val decision = TaskFailurePolicy.decide(FailureKind.ASSET_MISSING, attempt = 1)
        assertEquals(FailureAction.FAIL, decision.action)
        assertEquals("ASSET_MISSING", decision.reasonCode)
    }

    @Test
    fun storageFullIsTerminal() {
        val decision = TaskFailurePolicy.decide(FailureKind.STORAGE_FULL, attempt = 1)
        assertEquals(FailureAction.FAIL, decision.action)
        assertEquals("STORAGE_FULL", decision.reasonCode)
    }

    @Test
    fun encoderFailureRetriesUntilExhausted() {
        assertEquals(FailureAction.RETRY, TaskFailurePolicy.decide(FailureKind.ENCODER, attempt = 1).action)
        assertEquals(FailureAction.RETRY, TaskFailurePolicy.decide(FailureKind.ENCODER, attempt = 2).action)
        val exhausted = TaskFailurePolicy.decide(FailureKind.ENCODER, attempt = 3)
        assertEquals(FailureAction.FAIL, exhausted.action)
        assertEquals("ENCODER_FAILED", exhausted.reasonCode)
    }

    @Test
    fun internalFailureRetriesThenFails() {
        assertEquals(FailureAction.RETRY, TaskFailurePolicy.decide(FailureKind.INTERNAL, attempt = 2).action)
        val exhausted = TaskFailurePolicy.decide(FailureKind.INTERNAL, attempt = 3)
        assertEquals(FailureAction.FAIL, exhausted.action)
        assertEquals("INTERNAL_ERROR", exhausted.reasonCode)
    }

    @Test
    fun attemptMustBePositive() {
        assertThrows(IllegalArgumentException::class.java) {
            TaskFailurePolicy.decide(FailureKind.INTERNAL, attempt = 0)
        }
    }
}
