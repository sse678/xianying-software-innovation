package com.xianying.beta.usecase

import com.xianying.beta.data.db.AccessScope
import com.xianying.beta.data.db.ProjectEntity
import com.xianying.beta.data.sync.REASON_EVENT_REBUILD_FAILED
import com.xianying.beta.data.sync.runEventRebuildIsolated
import com.xianying.beta.domain.intent.IntentParser
import com.xianying.beta.domain.model.ParseStatus
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DemoIntentAndRetryRecoveryTest {
    private val nowMs = Instant.parse("2026-12-25T00:00:00Z").toEpochMilli()
    private val parser = IntentParser()

    private fun intentBranchStatus(text: String): ParseStatus = parser.parse(text, nowMs).status

    @Test
    fun intentParserCoversLifestyleAndUnsupportedBranches() {
        assertEquals(ParseStatus.PARTIAL, intentBranchStatus("海边日落"))
        assertEquals(ParseStatus.PARTIAL, intentBranchStatus("猫"))
        assertEquals(ParseStatus.FULL, intentBranchStatus("旅行 海边日落"))
        assertEquals(ParseStatus.UNSUPPORTED, intentBranchStatus(""))
        assertEquals(ParseStatus.UNSUPPORTED, intentBranchStatus("   "))
        assertEquals(ParseStatus.UNSUPPORTED, intentBranchStatus("随便来一个"))
        assertEquals(ParseStatus.PARTIAL, intentBranchStatus("去年3月"))
        assertTrue(parser.parse("去年3月", nowMs).prompts.isEmpty())
        assertTrue(parser.parse("猫", nowMs).prompts.any { "cat" in it })
    }

    private class RetryFixture(
        val projects: FakeProjectDao = FakeProjectDao(),
        val sync: FakeSyncStateDao = FakeSyncStateDao(),
        val scheduler: FakeScheduler = FakeScheduler(),
    ) {
        val startScan = StartScanUseCase(sync, scheduler)
    }

    @Test
    fun indexRetryUsesProvidedSelectedScopeAndLeavesFailedState() = runBlocking {
        val fixture = RetryFixture()
        fixture.projects.upsert(ProjectEntity("p1", nowMs, "猫", "FAILED", "INDEX", "INSUFFICIENT_ASSETS", 0))

        val outcome = RetryTaskUseCase(
            fixture.projects, fixture.startScan, fixture.scheduler,
            accessScopeProvider = { AccessScope.SELECTED to false },
        ).retry("p1")

        assertEquals(RetryOutcome.Scheduled("SYNC"), outcome)
        assertEquals(listOf("SELECTED" to false), fixture.scheduler.syncCalls)
        val updated = fixture.projects.byId("p1")!!
        assertEquals("INDEXING", updated.state)
        assertFalse(updated.state == "FAILED")
        assertNull(updated.reasonCode)
        assertEquals(1L, fixture.sync.get()!!.desiredGeneration)
    }

    @Test
    fun indexRetryWithoutPermissionRejectsWithoutSchedulingOrEscalatingScope() = runBlocking {
        val fixture = RetryFixture()
        fixture.projects.upsert(ProjectEntity("p1", nowMs, "猫", "FAILED", "INDEX", "FAILED", 0))

        val outcome = RetryTaskUseCase(
            fixture.projects, fixture.startScan, fixture.scheduler,
            accessScopeProvider = { null },
        ).retry("p1")

        assertEquals(RetryOutcome.Rejected("PERMISSION_REVOKED"), outcome)
        assertTrue(fixture.scheduler.syncCalls.isEmpty())
        assertEquals("FAILED", fixture.projects.byId("p1")!!.state)
    }

    @Test
    fun defaultScopeProviderRemainsBackwardCompatibleAndRecoversState() = runBlocking {
        val fixture = RetryFixture()
        fixture.projects.upsert(ProjectEntity("p1", nowMs, "旅行", "FAILED", "INDEX", "ERROR", 0))

        val outcome = RetryTaskUseCase(fixture.projects, fixture.startScan, fixture.scheduler).retry("p1")

        assertEquals(RetryOutcome.Scheduled("SYNC"), outcome)
        assertEquals(listOf("FULL" to true), fixture.scheduler.syncCalls)
        assertEquals("INDEXING", fixture.projects.byId("p1")!!.state)
    }

    @Test
    fun reconcileIndexRetryAdvancesToSearchableWhenSyncCompletes() = runBlocking {
        val fixture = RetryFixture()
        fixture.projects.upsert(ProjectEntity("p1", nowMs, "猫", "INDEXING", "INDEX", null, 0))
        val useCase = RetryTaskUseCase(fixture.projects, fixture.startScan, fixture.scheduler)

        assertFalse(useCase.reconcileIndexRetry("p1", "INDEXING", null))
        assertTrue(useCase.reconcileIndexRetry("p1", "SEARCHABLE", null))
        val updated = fixture.projects.byId("p1")!!
        assertEquals("SEARCHABLE", updated.state)
        assertEquals("INDEX", updated.flowType)
        assertNull(updated.reasonCode)
        // Idempotent: once SEARCHABLE, repeated polls are no-ops.
        assertFalse(useCase.reconcileIndexRetry("p1", "SEARCHABLE", null))
    }

    @Test
    fun reconcileIndexRetryReturnsFailedWithSanitizedReasonWhenSyncFails() = runBlocking {
        val fixture = RetryFixture()
        fixture.projects.upsert(ProjectEntity("p1", nowMs, "猫", "SCANNING", "INDEX", null, 0))
        val useCase = RetryTaskUseCase(fixture.projects, fixture.startScan, fixture.scheduler)

        assertTrue(useCase.reconcileIndexRetry("p1", "FAILED", "sqlite full / path=/data/user/0/x"))
        val failed = fixture.projects.byId("p1")!!
        assertEquals("FAILED", failed.state)
        assertEquals("INDEX_RETRY_FAILED", failed.reasonCode)

        assertTrue(useCase.reconcileIndexRetry("p1", "FAILED", "SQLITE_FULL") == false) // already FAILED
    }

    @Test
    fun nonFailedAndMissingProjectsAreRejected() = runBlocking {
        val fixture = RetryFixture()
        fixture.projects.upsert(ProjectEntity("p2", nowMs, "猫", "SEARCHABLE", "INDEX", null, 0))
        val retry = RetryTaskUseCase(
            fixture.projects, fixture.startScan, fixture.scheduler,
            accessScopeProvider = { AccessScope.SELECTED to false },
        )

        assertEquals(RetryOutcome.Rejected("NOT_FAILED"), retry.retry("p2"))
        assertEquals(RetryOutcome.Rejected("PROJECT_MISSING"), retry.retry("missing"))
        assertEquals("SEARCHABLE", fixture.projects.byId("p2")!!.state)
        assertTrue(fixture.scheduler.syncCalls.isEmpty())
    }

    @Test
    fun renderRetryBranchKeepsOriginalBehavior() = runBlocking {
        val fixture = RetryFixture()
        fixture.projects.upsert(ProjectEntity("r0", nowMs, "猫", "FAILED", "RENDER", "ENCODER_FAILED", 0))
        fixture.projects.upsert(ProjectEntity("r2", nowMs, "猫", "FAILED", "RENDER", "ENCODER_FAILED", 2))
        val retry = RetryTaskUseCase(
            fixture.projects, fixture.startScan, fixture.scheduler,
            accessScopeProvider = { AccessScope.SELECTED to false },
        )

        assertEquals(RetryOutcome.Rejected("REVISION_MISSING"), retry.retry("r0"))
        assertEquals(RetryOutcome.Scheduled("RENDER"), retry.retry("r2"))
        assertEquals(listOf("r2" to 2L), fixture.scheduler.renderCalls)
        assertTrue(fixture.scheduler.syncCalls.isEmpty())
        assertEquals("FAILED", fixture.projects.byId("r0")!!.state)
        assertEquals("FAILED", fixture.projects.byId("r2")!!.state)
    }

    @Test
    fun eventRebuildIsolationReturnsDegradedReasonWithoutThrowing() = runBlocking {
        var called = false
        val degradedReason = runEventRebuildIsolated {
            called = true
            throw RuntimeException("event db corrupt")
        }
        assertTrue(called)
        assertEquals(REASON_EVENT_REBUILD_FAILED, degradedReason)
        assertEquals("EVENT_REBUILD_FAILED", degradedReason)
        assertNotNull(degradedReason)
    }

    @Test
    fun eventRebuildIsolationClearsReasonOnSuccess() = runBlocking {
        var called = false
        val reason = runEventRebuildIsolated { called = true }
        assertTrue(called)
        assertNull(reason)
    }

    @Test
    fun eventRebuildIsolationRethrowsCancellation() = runBlocking {
        try {
            runEventRebuildIsolated { throw CancellationException("worker stopped") }
            fail("CancellationException must be rethrown")
        } catch (expected: CancellationException) {
            assertEquals("worker stopped", expected.message)
        }
    }
}
