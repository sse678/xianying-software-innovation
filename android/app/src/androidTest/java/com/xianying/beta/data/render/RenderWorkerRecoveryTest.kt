package com.xianying.beta.data.render

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ListenableWorker
import androidx.work.testing.TestWorkerBuilder
import androidx.work.workDataOf
import com.xianying.beta.BetaFixtures
import com.xianying.beta.data.cache.SegmentCacheVerifier
import com.xianying.beta.data.db.CaptionEvidenceEntity
import com.xianying.beta.data.db.EdlEntity
import com.xianying.beta.data.db.ProjectEntity
import com.xianying.beta.data.db.RevisionSegmentRef
import com.xianying.beta.data.db.SegmentEntity
import com.xianying.beta.data.db.ShotEntity
import com.xianying.beta.data.db.XianyingDatabase
import com.xianying.g0.render.PhotoSegmentRenderer
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * BFD 8.4 强杀恢复（渲染流两个检查点，各 3 次；真机执行挂起）：
 * CP4 首段渲染后 / CP5 拼接前。恢复只依赖数据库断点：
 * DONE+校验通过的分段必须复用（以固定 mtime 检测是否被重渲）。
 * 另覆盖 10.3 局部重渲与失败脱敏。G0-05 验收不因本套件通过而解除阻断。
 */
@RunWith(AndroidJUnit4::class)
class RenderWorkerRecoveryTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: XianyingDatabase
    private lateinit var workDir: File
    private lateinit var clipsDir: File
    private lateinit var photos: List<File>
    private val fixedMtime = 1_000_000_000_000L

    @Before
    fun setUp() = runBlocking {
        db = XianyingDatabase.getInstance(context)
        db.clearAllTables()
        workDir = File(context.cacheDir, "render-recovery-test").apply { mkdirs() }
        clipsDir = File(context.filesDir, "clips").apply { mkdirs() }
        clipsDir.listFiles()?.forEach { it.delete() }
        photos = (0 until 2).map { BetaFixtures.createPhotoFile(workDir, it) }
    }

    @After
    fun tearDown() = runBlocking {
        db.clearAllTables()
        clipsDir.listFiles()?.forEach { it.delete() }
        File(context.filesDir, "exports").listFiles()?.forEach { it.delete() }
        workDir.deleteRecursively()
    }

    private suspend fun seedBase() {
        val assets = photos.mapIndexed { index, file ->
            BetaFixtures.assetEntity("a$index", Uri.fromFile(file).toString(), file.lastModified(), file.length())
        }
        db.assetDao().upsert(assets)
        db.projectDao().upsert(ProjectEntity("p1", System.currentTimeMillis(), "测试意图", "PLANNING", "RENDER", null, 1))
        db.edlDao().insertRevision(
            EdlEntity("p1", 1, 10000, "LOCAL_TEMPLATE", "photo-silent-aac-v1"),
            listOf(
                ShotEntity("p1", 1, 0, "a0", 0, 5000, "OPENING", 5000, null, "rk-a"),
                ShotEntity("p1", 1, 1, "a1", 0, 5000, "CLOSING", 5000, null, "rk-b"),
            ),
            emptyList(),
        )
        db.segmentDao().upsertRefs(
            listOf(RevisionSegmentRef("p1", 1, 0, "rk-a"), RevisionSegmentRef("p1", 1, 1, "rk-b")),
        )
    }

    private suspend fun prerenderSegment(index: Int, cacheKey: String) {
        val target = File(clipsDir, "$cacheKey.mp4")
        PhotoSegmentRenderer(context).renderSegment(
            PhotoSegmentRenderer.SegmentRequest(Uri.fromFile(photos[index]), 5000, null, cacheKey),
            target,
        )
        target.setLastModified(fixedMtime)
        db.segmentDao().upsert(
            SegmentEntity(cacheKey, target.absolutePath, target.length(), SegmentCacheVerifier.sha256(target), "DONE", System.currentTimeMillis()),
        )
    }

    private suspend fun runWorker(revision: Long): ListenableWorker.Result {
        val worker = TestWorkerBuilder.from(context, RenderWorker::class.java)
            .setInputData(workDataOf(RenderWorker.KEY_PROJECT_ID to "p1", RenderWorker.KEY_REVISION to revision))
            .build()
        return worker.doWork()
    }

    private fun assertFilmDuration(file: File, expectedMs: Long) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            val actual = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
            assertTrue("duration $actual vs $expectedMs", abs(actual - expectedMs) <= 200)
        } finally {
            retriever.release()
        }
    }

    @Test
    fun checkpoint4ResumeAfterFirstSegmentReusesDoneSegment() = runBlocking {
        repeat(3) {
            db.clearAllTables()
            clipsDir.listFiles()?.forEach { it.delete() }
            seedBase()
            prerenderSegment(0, "rk-a")
            val result = runWorker(1)
            assertTrue(result is ListenableWorker.Result.Success)
            assertEquals(fixedMtime, File(clipsDir, "rk-a.mp4").lastModified())
            assertTrue(File(clipsDir, "rk-b.mp4").exists())
            assertEquals("EXPORTED", db.projectDao().byId("p1")!!.state)
            val output = db.outputDao().byProject("p1").single()
            assertEquals(1L, output.revision)
            assertFilmDuration(File(output.filePath), 10000)
        }
    }

    @Test
    fun checkpoint5ResumeBeforeConcatReusesAllSegments() = runBlocking {
        repeat(3) {
            db.clearAllTables()
            clipsDir.listFiles()?.forEach { it.delete() }
            seedBase()
            prerenderSegment(0, "rk-a")
            prerenderSegment(1, "rk-b")
            val result = runWorker(1)
            assertTrue(result is ListenableWorker.Result.Success)
            assertEquals(fixedMtime, File(clipsDir, "rk-a.mp4").lastModified())
            assertEquals(fixedMtime, File(clipsDir, "rk-b.mp4").lastModified())
            assertEquals("EXPORTED", db.projectDao().byId("p1")!!.state)
            assertFilmDuration(File(db.outputDao().byProject("p1").single().filePath), 10000)
        }
    }

    @Test
    fun editedRevisionOnlyRerendersChangedSegment() = runBlocking {
        seedBase()
        assertTrue(runWorker(1) is ListenableWorker.Result.Success)
        val reused = File(clipsDir, "rk-a.mp4")
        reused.setLastModified(fixedMtime)
        db.edlDao().insertRevision(
            EdlEntity("p1", 2, 10000, "LOCAL_TEMPLATE", "photo-silent-aac-v1"),
            listOf(
                ShotEntity("p1", 2, 0, "a0", 0, 5000, "OPENING", 5000, null, "rk-a"),
                ShotEntity("p1", 2, 1, "a1", 0, 5000, "CLOSING", 5000, "新字幕", "rk-c"),
            ),
            listOf(CaptionEvidenceEntity("p1", 2, 1, 0, "USER_INPUT", "u1", "新字幕", "CONFIRMED")),
        )
        db.segmentDao().upsertRefs(
            listOf(RevisionSegmentRef("p1", 2, 0, "rk-a"), RevisionSegmentRef("p1", 2, 1, "rk-c")),
        )
        db.projectDao().updateRevision("p1", 2)
        val result = runWorker(2)
        assertTrue(result is ListenableWorker.Result.Success)
        assertEquals(fixedMtime, reused.lastModified())
        assertTrue(File(clipsDir, "rk-c.mp4").exists())
        val outputs = db.outputDao().byProject("p1")
        assertEquals(2, outputs.size)
        assertEquals(setOf(1L, 2L), outputs.map { it.revision }.toSet())
    }

    @Test
    fun missingAssetFailsWithSanitizedReasonAndCleansTemp() = runBlocking {
        seedBase()
        db.assetDao().deleteByIds(listOf("a0"))
        val result = runWorker(1)
        assertTrue(result is ListenableWorker.Result.Failure)
        assertEquals("ASSET_MISSING", (result as ListenableWorker.Result.Failure).outputData.getString(RenderWorker.KEY_REASON))
        val project = db.projectDao().byId("p1")!!
        assertEquals("FAILED", project.state)
        assertEquals("ASSET_MISSING", project.reasonCode)
        assertTrue(project.reasonCode!!.matches(Regex("[A-Z0-9_]+")))
        assertTrue(clipsDir.listFiles { file -> file.name.endsWith(".tmp.mp4") }.isNullOrEmpty())
    }
}
