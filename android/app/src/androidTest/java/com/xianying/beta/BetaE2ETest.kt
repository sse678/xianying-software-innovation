package com.xianying.beta

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ListenableWorker
import androidx.work.testing.TestWorkerBuilder
import androidx.work.workDataOf
import com.xianying.beta.data.db.AccessScope
import com.xianying.beta.data.db.XianyingDatabase
import com.xianying.beta.data.render.RenderWorker
import com.xianying.beta.data.sync.MediaSyncWorker
import com.xianying.beta.domain.model.EvidenceStatus
import com.xianying.beta.usecase.CreatePlanUseCase
import com.xianying.beta.usecase.EditOutcome
import com.xianying.beta.usecase.EditPlanUseCase
import com.xianying.beta.usecase.ExportOutcome
import com.xianying.beta.usecase.ExportUseCase
import com.xianying.beta.usecase.PlanOutcome
import com.xianying.beta.usecase.QueryUseCase
import com.xianying.beta.usecase.StartScanUseCase
import com.xianying.beta.usecase.TaskScheduler
import com.xianying.beta.usecase.TextEmbedder
import com.xianying.g0.model.OnnxMobileClipProvider
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 端到端纵向真链（真机执行挂起；通过不构成 G0-05 验收）：
 * 真实 MediaStore 12 张 -> StartScanUseCase -> MediaSyncWorker（真实扫描/ONNX 编码）
 * -> CreatePlanUseCase -> ExportUseCase -> RenderWorker（真实渲染/相册登记）
 * -> EditPlanUseCase（有证据字幕，新修订）-> 再导出（旧成片保留）。
 * 仅经用例层驱动业务流程；Worker 用 TestWorkerBuilder 同步执行，代替 WorkManager 调度。
 * 设备前提：D1/D2 已授予相册权限；测试语料按 C1 受控（其他相册内容会影响检索排序）。
 */
@RunWith(AndroidJUnit4::class)
class BetaE2ETest {

    companion object {
        private const val TAG = "BetaE2ETest"
    }

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: XianyingDatabase
    private lateinit var workDir: File
    private val inserted = mutableListOf<Uri>()
    private var preexistingFiles: Map<String, Set<String>> = emptyMap()

    /** WorkManager 的同步替身：只记录调度请求，Worker 由测试显式同步执行。 */
    private class DirectScheduler : TaskScheduler {
        val syncRequests = mutableListOf<Pair<String, Boolean>>()
        val renderRequests = mutableListOf<Pair<String, Long>>()

        override fun scheduleSync(accessScope: String, includeVideo: Boolean) {
            syncRequests.add(accessScope to includeVideo)
        }

        override fun scheduleRender(projectId: String, revision: Long) {
            renderRequests.add(projectId to revision)
        }
    }

    private lateinit var scheduler: DirectScheduler
    private lateinit var startScan: StartScanUseCase
    private lateinit var createPlan: CreatePlanUseCase
    private lateinit var editPlan: EditPlanUseCase
    private lateinit var export: ExportUseCase
    private lateinit var query: QueryUseCase
    private var provider: OnnxMobileClipProvider? = null

    @Before
    fun setUp() = runBlocking {
        db = XianyingDatabase.getInstance(context)
        db.clearAllTables()
        workDir = File(context.cacheDir, "beta-e2e-test").apply { mkdirs() }
        preexistingFiles = snapshotDirFiles()
        // 12 张照片按 6 组分散在 2026-12 的不同日期，保证事件多样性（同事件 <=3）。
        val days = listOf(1, 2, 5, 6, 10, 11, 15, 16, 20, 21, 25, 26)
        days.forEachIndexed { index, day ->
            val dateMs = LocalDate.of(2026, 12, day).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            val file = BetaFixtures.createPhotoFile(workDir, index)
            inserted.add(BetaFixtures.insertPhoto(context, file, dateTakenMs = dateMs))
        }
        scheduler = DirectScheduler()
        startScan = StartScanUseCase(db.syncStateDao(), scheduler)
        query = QueryUseCase(
            db.assetDao(), db.eventDao(), db.projectDao(),
            db.edlDao(), db.outputDao(), db.syncStateDao(),
        )
        val clipProvider = OnnxMobileClipProvider.fromAssets(context).also { provider = it }
        val embedder = TextEmbedder { text ->
            withContext(Dispatchers.IO) { clipProvider.embedText(text) }
        }
        createPlan = CreatePlanUseCase(
            db.assetDao(), db.embeddingDao(), db.eventDao(),
            db.projectDao(), db.edlDao(), db.segmentDao(), embedder,
        )
        editPlan = EditPlanUseCase(db.assetDao(), db.projectDao(), db.edlDao(), db.segmentDao())
        export = ExportUseCase(db.projectDao(), db.edlDao(), db.segmentDao(), scheduler)
    }

    @After
    fun tearDown() = runBlocking {
        val cleanupFailed = inserted.count { !BetaFixtures.deleteQuietly(context, it) }
        provider?.close()
        provider = null
        db.clearAllTables()
        deleteFilesCreatedSince(preexistingFiles)
        workDir.deleteRecursively()
        assertEquals("MediaStore fixture cleanup failed", 0, cleanupFailed)
    }

    private fun snapshotDirFiles(): Map<String, Set<String>> {
        return listOf("clips", "exports").associateWith { dir ->
            File(context.filesDir, dir).listFiles().orEmpty().map { it.absolutePath }.toSet()
        }
    }

    /** 只删除本测试开始后新产生的文件，保留其他套件在本机落盘的产物。 */
    private fun deleteFilesCreatedSince(before: Map<String, Set<String>>) {
        before.forEach { (dir, preexisting) ->
            File(context.filesDir, dir).listFiles().orEmpty()
                .filterNot { it.absolutePath in preexisting }
                .forEach { it.delete() }
        }
    }

    private suspend fun runSyncWorker(): ListenableWorker.Result {
        val worker = TestWorkerBuilder.from(context, MediaSyncWorker::class.java)
            .setInputData(
                workDataOf(
                    MediaSyncWorker.KEY_ACCESS_SCOPE to AccessScope.FULL.name,
                    MediaSyncWorker.KEY_INCLUDE_VIDEO to false,
                ),
            )
            .build()
        return worker.doWork()
    }

    private suspend fun runRenderWorker(projectId: String, revision: Long): ListenableWorker.Result {
        val worker = TestWorkerBuilder.from(context, RenderWorker::class.java)
            .setInputData(
                workDataOf(RenderWorker.KEY_PROJECT_ID to projectId, RenderWorker.KEY_REVISION to revision),
            )
            .build()
        return worker.doWork()
    }

    @Test
    fun fullVerticalChainScanPlanRenderEditReexport() = runBlocking {
        // 1. 扫描索引：用例层只负责调度，状态机落库由 Worker 完成。
        startScan.start(AccessScope.FULL, includeVideo = false)
        assertEquals(listOf("FULL" to false), scheduler.syncRequests)
        assertTrue(runSyncWorker() is ListenableWorker.Result.Success)
        val status = query.syncStatus()
        assertEquals("SEARCHABLE", status.state)
        assertTrue("indexed=${status.indexed}", status.indexed >= 12)
        assertEquals(0, status.failed)
        Log.i(TAG, "sync indexed=${status.indexed} failed=${status.failed} total=${status.total}")

        // 2. 意图 -> 修订：真实检索/锚点/叙事/校验，字幕带 CONFIRMED 证据。
        val outcome = createPlan.create("2026年12月朋友旅行温暖回顾")
        assertTrue("outcome=$outcome", outcome is PlanOutcome.Created)
        val created = outcome as PlanOutcome.Created
        val projectId = created.projectId
        val shots = created.edl.shots
        Log.i(
            TAG,
            "plan shots=${shots.size} events=${query.events().size} " +
                "dates=[${db.assetDao().all().map { it.dateMs }.distinct().sorted().joinToString() }]",
        )
        assertTrue("shots=${shots.size}", shots.size in 6..12)
        assertTrue(shots.sumOf { it.durationMs } in 25_000L..35_000L)
        shots.forEach { shot ->
            assertNotNull(shot.caption)
            assertTrue(shot.caption!!.evidence.isNotEmpty())
            assertTrue(shot.caption!!.evidence.all { it.status == EvidenceStatus.CONFIRMED })
        }
        var project = query.project(projectId)!!
        assertEquals("PLANNING", project.state)
        assertEquals("RENDER", project.flowType)
        assertEquals(1L, project.currentRevision)

        // 3. 手动导出：RENDERING -> EXPORTED，成片登记且文件真实存在。
        val exportOutcome = export.export(projectId)
        assertTrue(exportOutcome is ExportOutcome.Scheduled)
        assertEquals(1L, (exportOutcome as ExportOutcome.Scheduled).revision)
        assertTrue(runRenderWorker(projectId, 1) is ListenableWorker.Result.Success)
        project = query.project(projectId)!!
        assertEquals("EXPORTED", project.state)
        val firstOutputs = query.outputs(projectId)
        assertEquals(1, firstOutputs.size)
        val firstOutput = firstOutputs.single()
        assertEquals(1L, firstOutput.revision)
        assertTrue(File(firstOutput.filePath).isFile)
        assertTrue(firstOutput.sizeBytes > 0)

        // 4. 编辑字幕（USER_INPUT 证据）：新修订 PLANNING，不覆盖旧成片。
        val edit = editPlan.editCaption(projectId, shots.first().order, "朋友旅行")
        assertTrue("edit=$edit", edit is EditOutcome.Saved)
        assertEquals(2L, (edit as EditOutcome.Saved).revision)
        assertEquals("朋友旅行", edit.edl.shots.first { it.order == shots.first().order }.caption?.text)
        project = query.project(projectId)!!
        assertEquals("PLANNING", project.state)
        assertEquals(2L, project.currentRevision)

        // 5. 再导出：修订 2 成片生成，修订 1 成片文件仍在（ABORT 防覆盖）。
        assertTrue(export.export(projectId) is ExportOutcome.Scheduled)
        assertTrue(runRenderWorker(projectId, 2) is ListenableWorker.Result.Success)
        assertEquals("EXPORTED", query.project(projectId)!!.state)
        val outputs = query.outputs(projectId)
        assertEquals(2, outputs.size)
        val secondOutput = outputs.single { it.revision == 2L }
        assertNotEquals(firstOutput.filePath, secondOutput.filePath)
        assertTrue(File(firstOutput.filePath).isFile)
        assertTrue(File(secondOutput.filePath).isFile)
    }

    @Test
    fun failurePathsExposeOnlyReasonCodes() = runBlocking {
        // 不支持的意图：停止且不建项目。
        val rejected = createPlan.create("随便说点什么无关内容")
        assertTrue(rejected is PlanOutcome.Rejected)
        assertEquals("INTENT_UNSUPPORTED", (rejected as PlanOutcome.Rejected).reasonCode)
        assertNull(rejected.projectId)
        // 缺失项目：拒绝原因码脱敏（无路径/模型地址/私人文本）。
        val missing = export.export("missing-project")
        assertTrue(missing is ExportOutcome.Rejected)
        val code = (missing as ExportOutcome.Rejected).reasonCode
        assertEquals("PROJECT_MISSING", code)
        assertTrue(code.matches(Regex("[A-Z_]+")))
    }
}