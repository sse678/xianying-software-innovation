package com.xianying.beta.usecase

import com.xianying.beta.data.db.AccessScope
import com.xianying.beta.data.db.AssetEntity
import com.xianying.beta.data.db.EventAssetRef
import com.xianying.beta.data.db.EventEntity
import com.xianying.beta.data.db.ProjectEntity
import com.xianying.beta.data.db.RevisionSegmentRef
import com.xianying.beta.data.db.EdlEntity
import com.xianying.beta.data.db.ShotEntity
import com.xianying.beta.data.db.toEmbeddingRecord
import com.xianying.beta.data.db.toEntity
import com.xianying.beta.data.index.IndexVersions
import com.xianying.beta.domain.model.EditDecisionList
import com.xianying.beta.domain.model.EmbeddingRecord
import com.xianying.beta.domain.model.EvidenceStatus
import com.xianying.beta.domain.model.ParseStatus
import com.xianying.beta.domain.narrative.ShotCacheKey
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UseCasesTest {

    private val nowMs = LocalDate.of(2026, 12, 25).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    private val intentText = "2026年12月朋友旅行温暖回顾"

    private class Fixture {
        val assets = FakeAssetDao()
        val embeddings = FakeEmbeddingDao()
        val events = FakeEventDao()
        val projects = FakeProjectDao()
        val edls = FakeEdlDao()
        val segments = FakeSegmentDao()
        val sync = FakeSyncStateDao()
        val scheduler = FakeScheduler()
        val embedder = TextEmbedder { floatArrayOf(1f, 0f, 0f, 0f) }

        fun createPlan(nowMs: Long) = CreatePlanUseCase(
            assets, embeddings, events, projects, edls, segments, embedder,
            nowMs = { nowMs }, newProjectId = { "p-test" },
        )
    }

    private fun assetEntity(id: String, dayOfMonth: Int, eventId: String, type: String = "PHOTO"): AssetEntity {
        val dateMs = LocalDate.of(2026, 12, dayOfMonth).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        return AssetEntity(
            id = id, sourceUri = "content://media/$id", dateModified = dateMs, sizeBytes = 1000,
            type = type, dateMs = dateMs, latitude = null, longitude = null, qualityScore = 0.8f,
            durationMs = 0, width = 4000, height = 3000, fingerprint = "fp-$id",
            eventId = eventId, indexState = "INDEXED", accessScope = "FULL",
        )
    }

    private suspend fun seedLibrary(fixture: Fixture) {
        val e1 = (0 until 4).map { assetEntity("a$it", 1 + it, "e1") }
        val e2 = (4 until 8).map { assetEntity("a$it", 10 + (it - 4), "e2") }
        fixture.assets.upsert(e1 + e2)
        fixture.embeddings.insertIgnore(
            (e1 + e2).map {
                EmbeddingRecord(it.fingerprint, IndexVersions.MODEL_VERSION, IndexVersions.PREPROCESS_VERSION, floatArrayOf(1f, 0f, 0f, 0f)).toEntity()
            },
        )
        fixture.events.insertEvents(
            listOf(
                EventEntity("e1", e1.first().dateMs, e1.last().dateMs, null),
                EventEntity("e2", e2.first().dateMs, e2.last().dateMs, null),
            ),
        )
        fixture.events.insertRefs(
            (e1.mapIndexed { i, a -> EventAssetRef("e1", a.id, i) } + e2.mapIndexed { i, a -> EventAssetRef("e2", a.id, i) }),
        )
    }

    // ---- StartScanUseCase ----

    @Test
    fun startScanInitializesStateBumpsGenerationAndSchedules() = runBlocking {
        val fixture = Fixture()
        val useCase = StartScanUseCase(fixture.sync, fixture.scheduler)
        useCase.start(AccessScope.FULL, includeVideo = true)
        assertEquals(1L, fixture.sync.get()!!.desiredGeneration)
        assertEquals(listOf("FULL" to true), fixture.scheduler.syncCalls)
        useCase.start(AccessScope.SELECTED, includeVideo = false)
        assertEquals(2L, fixture.sync.get()!!.desiredGeneration)
        assertEquals("SELECTED" to false, fixture.scheduler.syncCalls.last())
    }

    // ---- CreatePlanUseCase ----

    @Test
    fun fullIntentCreatesRevisionWithEvidenceBackedCaptions() = runBlocking {
        val fixture = Fixture()
        seedLibrary(fixture)
        val outcome = fixture.createPlan(nowMs).create(intentText)
        assertTrue(outcome is PlanOutcome.Created)
        val created = outcome as PlanOutcome.Created
        assertEquals("p-test", created.projectId)
        assertEquals(1L, created.revision)
        assertEquals(ParseStatus.FULL, created.intent.status)
        val project = fixture.projects.byId("p-test")!!
        assertEquals("PLANNING", project.state)
        assertEquals("RENDER", project.flowType)
        assertEquals(1L, project.currentRevision)
        val shots = created.edl.shots
        assertEquals(6, shots.size)
        assertEquals(30000L, shots.sumOf { it.durationMs })
        val refs = fixture.segments.refs("p-test", 1)
        assertEquals(shots.map { it.cacheKey }, refs.map { it.cacheKey })
        val assetById = fixture.assets.all().associateBy { it.id }
        for (shot in shots) {
            val caption = shot.caption
            assertNotNull(caption)
            assertTrue(caption!!.evidence.isNotEmpty())
            assertTrue(caption.evidence.all { it.status == EvidenceStatus.CONFIRMED })
            assertTrue(caption.text.length <= 24)
            assertEquals(
                ShotCacheKey.compute(assetById[shot.assetId]!!.fingerprint, shot.inMs, shot.outMs, caption.text),
                shot.cacheKey,
            )
        }
        assertNotNull(fixture.edls.edl("p-test", 1))
    }

    @Test
    fun unsupportedIntentStopsWithoutCreatingProject() = runBlocking {
        val fixture = Fixture()
        seedLibrary(fixture)
        val outcome = fixture.createPlan(nowMs).create("随便说点什么无关内容")
        assertTrue(outcome is PlanOutcome.Rejected)
        assertEquals("INTENT_UNSUPPORTED", (outcome as PlanOutcome.Rejected).reasonCode)
        assertTrue(fixture.projects.rows.isEmpty())
    }

    @Test
    fun partialIntentRequestsThemeCompletion() = runBlocking {
        val fixture = Fixture()
        seedLibrary(fixture)
        val outcome = fixture.createPlan(nowMs).create("2026年12月")
        assertTrue(outcome is PlanOutcome.Rejected)
        val rejected = outcome as PlanOutcome.Rejected
        assertEquals("INTENT_INCOMPLETE", rejected.reasonCode)
        assertEquals(listOf("theme"), rejected.intent.missingFields)
        assertTrue(fixture.projects.rows.isEmpty())
    }

    @Test
    fun insufficientAssetsMarksProjectFailedWithReason() = runBlocking {
        val fixture = Fixture()
        seedLibrary(fixture)
        fixture.assets.deleteByIds(listOf("a2", "a3", "a4", "a5", "a6", "a7"))
        val outcome = fixture.createPlan(nowMs).create(intentText)
        assertTrue(outcome is PlanOutcome.Rejected)
        assertEquals("INSUFFICIENT_ASSETS", (outcome as PlanOutcome.Rejected).reasonCode)
        val project = fixture.projects.byId("p-test")!!
        assertEquals("FAILED", project.state)
        assertEquals("INSUFFICIENT_ASSETS", project.reasonCode)
        assertNull(fixture.edls.edl("p-test", 1))
    }

    @Test
    fun assetsWithoutVectorsAreExcludedFromPlanning() = runBlocking {
        val fixture = Fixture()
        seedLibrary(fixture)
        fixture.embeddings.rows.clear()
        val outcome = fixture.createPlan(nowMs).create(intentText)
        assertTrue(outcome is PlanOutcome.Rejected)
        assertEquals("INSUFFICIENT_ASSETS", (outcome as PlanOutcome.Rejected).reasonCode)
    }

    // ---- EditPlanUseCase ----

    private suspend fun createdPlan(fixture: Fixture): PlanOutcome.Created {
        seedLibrary(fixture)
        return fixture.createPlan(nowMs).create(intentText) as PlanOutcome.Created
    }

    private fun editUseCase(fixture: Fixture) = EditPlanUseCase(fixture.assets, fixture.projects, fixture.edls, fixture.segments)

    @Test
    fun replaceShotWithinSameEventCreatesNewRevision() = runBlocking {
        val fixture = Fixture()
        val created = createdPlan(fixture)
        val e1Ids = (0 until 4).map { "a$it" }
        val usedE1 = created.edl.shots.map { it.assetId }.filter { it in e1Ids }
        val unusedE1 = e1Ids.first { it !in usedE1 }
        val outcome = editUseCase(fixture).replaceShot("p-test", 0, unusedE1)
        assertTrue(outcome is EditOutcome.Saved)
        val saved = outcome as EditOutcome.Saved
        assertEquals(2L, saved.revision)
        assertEquals(unusedE1, saved.edl.shots.first { it.order == 0 }.assetId)
        assertEquals(created.edl.shots.sumOf { it.durationMs }, saved.edl.shots.sumOf { it.durationMs })
        // 旧修订保留，未受影响镜头 cacheKey 不变。
        assertNotNull(fixture.edls.edl("p-test", 1))
        val oldByOrder = created.edl.shots.associateBy { it.order }
        for (shot in saved.edl.shots) {
            if (shot.order != 0) assertEquals(oldByOrder[shot.order]!!.cacheKey, shot.cacheKey)
        }
        assertTrue(saved.edl.shots.first { it.order == 0 }.cacheKey != oldByOrder[0]!!.cacheKey)
        assertEquals(2L, fixture.projects.byId("p-test")!!.currentRevision)
        assertEquals(saved.edl.shots.map { it.cacheKey }, fixture.segments.refs("p-test", 2).map { it.cacheKey })
    }

    @Test
    fun replaceShotBeyondPerEventLimitIsRejected() = runBlocking {
        val fixture = Fixture()
        val created = createdPlan(fixture)
        val e2Ids = (4 until 8).map { "a$it" }
        val usedE2 = created.edl.shots.map { it.assetId }.filter { it in e2Ids }
        val unusedE2 = e2Ids.first { it !in usedE2 }
        val outcome = editUseCase(fixture).replaceShot("p-test", 0, unusedE2)
        assertTrue(outcome is EditOutcome.Rejected)
        assertEquals("EDL_INVALID", (outcome as EditOutcome.Rejected).reasonCode)
        assertEquals(1L, fixture.edls.latestRevision("p-test"))
    }

    @Test
    fun replaceWithMissingOrVideoAssetIsRejected() = runBlocking {
        val fixture = Fixture()
        createdPlan(fixture)
        val missing = editUseCase(fixture).replaceShot("p-test", 0, "no-such")
        assertEquals("ASSET_MISSING", (missing as EditOutcome.Rejected).reasonCode)
        fixture.assets.upsert(listOf(assetEntity("v1", 12, "e2", type = "VIDEO")))
        val video = editUseCase(fixture).replaceShot("p-test", 0, "v1")
        assertEquals("ASSET_TYPE_INVALID", (video as EditOutcome.Rejected).reasonCode)
        assertEquals(1L, fixture.edls.latestRevision("p-test"))
    }

    @Test
    fun editCaptionStoresUserEvidenceAndChangesOnlyThatCacheKey() = runBlocking {
        val fixture = Fixture()
        val created = createdPlan(fixture)
        val outcome = editUseCase(fixture).editCaption("p-test", 0, "我们的十二月")
        assertTrue(outcome is EditOutcome.Saved)
        val saved = outcome as EditOutcome.Saved
        val shot = saved.edl.shots.first { it.order == 0 }
        assertEquals("我们的十二月", shot.caption!!.text)
        assertEquals(EvidenceStatus.CONFIRMED, shot.caption!!.evidence.single().status)
        val oldByOrder = created.edl.shots.associateBy { it.order }
        assertTrue(shot.cacheKey != oldByOrder[0]!!.cacheKey)
        for (other in saved.edl.shots.filter { it.order != 0 }) {
            assertEquals(oldByOrder[other.order]!!.cacheKey, other.cacheKey)
        }
        val evidence = fixture.edls.evidence("p-test", saved.revision).filter { it.shotOrder == 0 }
        assertEquals("USER_INPUT", evidence.single().sourceType)
    }

    @Test
    fun overlongCaptionIsRejectedWithoutNewRevision() = runBlocking {
        val fixture = Fixture()
        createdPlan(fixture)
        val outcome = editUseCase(fixture).editCaption("p-test", 0, "字".repeat(25))
        assertEquals("CAPTION_INVALID", (outcome as EditOutcome.Rejected).reasonCode)
        assertEquals(1L, fixture.edls.latestRevision("p-test"))
    }

    @Test
    fun removeCaptionClearsTextAndRecomputesKey() = runBlocking {
        val fixture = Fixture()
        val created = createdPlan(fixture)
        val outcome = editUseCase(fixture).editCaption("p-test", 0, null)
        assertTrue(outcome is EditOutcome.Saved)
        val shot = (outcome as EditOutcome.Saved).edl.shots.first { it.order == 0 }
        assertNull(shot.caption)
        val asset = fixture.assets.byIds(listOf(shot.assetId)).single()
        assertEquals(ShotCacheKey.compute(asset.fingerprint, shot.inMs, shot.outMs, null), shot.cacheKey)
    }

    // ---- RetryTaskUseCase ----

    private fun retryUseCase(fixture: Fixture) =
        RetryTaskUseCase(fixture.projects, StartScanUseCase(fixture.sync, fixture.scheduler), fixture.scheduler)

    @Test
    fun failedRenderProjectSchedulesRenderWithoutStateChange() = runBlocking {
        val fixture = Fixture()
        fixture.projects.upsert(ProjectEntity("p1", nowMs, intentText, "FAILED", "RENDER", "ENCODER_FAILED", 2))
        val outcome = retryUseCase(fixture).retry("p1")
        assertTrue(outcome is RetryOutcome.Scheduled)
        assertEquals(listOf("p1" to 2L), fixture.scheduler.renderCalls)
        assertEquals("FAILED", fixture.projects.byId("p1")!!.state)
    }

    @Test
    fun failedIndexProjectSchedulesRescan() = runBlocking {
        val fixture = Fixture()
        fixture.projects.upsert(ProjectEntity("p1", nowMs, intentText, "FAILED", "INDEX", "INSUFFICIENT_ASSETS", 0))
        val outcome = retryUseCase(fixture).retry("p1")
        assertTrue(outcome is RetryOutcome.Scheduled)
        assertEquals(1, fixture.scheduler.syncCalls.size)
        assertEquals(1L, fixture.sync.get()!!.desiredGeneration)
    }

    @Test
    fun retryRejectsMissingOrNonFailedProjects() = runBlocking {
        val fixture = Fixture()
        assertEquals("PROJECT_MISSING", (retryUseCase(fixture).retry("p1") as RetryOutcome.Rejected).reasonCode)
        fixture.projects.upsert(ProjectEntity("p2", nowMs, intentText, "PLANNING", "RENDER", null, 1))
        assertEquals("NOT_FAILED", (retryUseCase(fixture).retry("p2") as RetryOutcome.Rejected).reasonCode)
    }

    // ---- ExportUseCase ----

    private fun exportUseCase(fixture: Fixture) = ExportUseCase(fixture.projects, fixture.edls, fixture.segments, fixture.scheduler)

    private suspend fun seedRenderableProject(fixture: Fixture, state: String) {
        fixture.projects.upsert(ProjectEntity("p1", nowMs, intentText, state, "RENDER", null, 1))
        fixture.edls.insertRevision(
            EdlEntity("p1", 1, 30000, "LOCAL_TEMPLATE", "photo-silent-aac-v1"),
            listOf(ShotEntity("p1", 1, 0, "a0", 0, 5000, "OPENING", 5000, null, "k0")),
            emptyList(),
        )
        fixture.segments.upsertRefs(listOf(RevisionSegmentRef("p1", 1, 0, "k0")))
    }

    @Test
    fun exportSchedulesRenderForPlanningAndExportedProjects() = runBlocking {
        val fixture = Fixture()
        seedRenderableProject(fixture, "PLANNING")
        val outcome = exportUseCase(fixture).export("p1")
        assertTrue(outcome is ExportOutcome.Scheduled)
        assertEquals(listOf("p1" to 1L), fixture.scheduler.renderCalls)
        // 状态迁移由 RenderWorker 持久化，用例层只校验。
        assertEquals("PLANNING", fixture.projects.byId("p1")!!.state)
        fixture.projects.updateState("p1", "EXPORTED", "RENDER", null)
        assertTrue(exportUseCase(fixture).export("p1") is ExportOutcome.Scheduled)
    }

    @Test
    fun exportRejectsIllegalStateAndMissingEdl() = runBlocking {
        val fixture = Fixture()
        fixture.projects.upsert(ProjectEntity("p1", nowMs, intentText, "SCANNING", "INDEX", null, 0))
        assertTrue(exportUseCase(fixture).export("p1") is ExportOutcome.Rejected)
        fixture.projects.upsert(ProjectEntity("p2", nowMs, intentText, "PLANNING", "RENDER", null, 1))
        assertEquals("EDL_MISSING", (exportUseCase(fixture).export("p2") as ExportOutcome.Rejected).reasonCode)
        assertEquals("PROJECT_MISSING", (exportUseCase(fixture).export("p3") as ExportOutcome.Rejected).reasonCode)
    }
}
