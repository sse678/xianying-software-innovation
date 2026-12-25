package com.xianying.beta.data.sync

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ListenableWorker
import androidx.work.testing.TestWorkerBuilder
import androidx.work.workDataOf
import com.xianying.beta.BetaFixtures
import com.xianying.beta.data.db.AccessScope
import com.xianying.beta.data.db.AssetEntity
import com.xianying.beta.data.db.SyncStateEntity
import com.xianying.beta.data.db.XianyingDatabase
import com.xianying.beta.data.db.toEntity
import com.xianying.beta.data.index.IndexVersions
import com.xianying.beta.data.scan.MediaStoreScanner
import com.xianying.beta.data.scan.ScanQueryBuilder
import com.xianying.beta.data.scan.ScanWindow
import com.xianying.beta.domain.model.EmbeddingRecord
import com.xianying.g0.model.OnnxMobileClipProvider
import com.xianying.g0.render.BitmapSubtitleRenderer
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * BFD 8.4 强杀恢复（索引流三个检查点，各 3 次；真机执行挂起）。
 * 恢复只依赖数据库断点，因此用"检查点时刻的持久化状态"精确重建被杀现场：
 * CP1 扫描分页后 / CP2 编码 10 张后 / CP3 事件提交后。
 * 渲染流两个检查点见 RenderWorkerRecoveryTest。
 */
@RunWith(AndroidJUnit4::class)
class MediaSyncRecoveryTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: XianyingDatabase
    private lateinit var workDir: File
    private val inserted = mutableListOf<Uri>()
    private lateinit var fixtureIds: List<Long>
    private var windowBase = 0L

    @Before
    fun setUp() = runBlocking {
        db = XianyingDatabase.getInstance(context)
        db.clearAllTables()
        workDir = File(context.cacheDir, "sync-recovery-test").apply { mkdirs() }
        windowBase = System.currentTimeMillis() - 5000
        fixtureIds = (0 until 12).map { index ->
            val uri = BetaFixtures.insertPhoto(context, BetaFixtures.createPhotoFile(workDir, index))
            inserted.add(uri)
            BetaFixtures.mediaStoreId(uri)
        }.sorted()
    }

    @After
    fun tearDown() = runBlocking {
        inserted.forEach { BetaFixtures.deleteQuietly(context, it) }
        db.clearAllTables()
        workDir.deleteRecursively()
    }

    private suspend fun runWorker(): ListenableWorker.Result {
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

    private fun seedSync(state: String, runId: String?, lastId: Long) = SyncStateEntity(
        id = 0,
        desiredGeneration = 1,
        completedGeneration = 0,
        lastScanModifiedMs = windowBase,
        lastFullReconcileMs = System.currentTimeMillis(),
        scanRunId = runId,
        lastMediaStoreId = lastId,
        state = state,
        reasonCode = null,
    )

    private suspend fun scanFixtures(pageSize: Int, lastId: Long): List<AssetEntity> {
        val scanner = MediaStoreScanner(context)
        val query = ScanQueryBuilder.build(
            lastId, ScanWindow.lowerBound(windowBase), fullReconcile = false, includeVideo = false, pageSize = pageSize,
        )
        return scanner.scanPage(query, AccessScope.FULL).assets
    }

    private suspend fun assertAllFixturesIndexed() {
        val byId = db.assetDao().byIds(fixtureIds.map { "ms-$it" }).associateBy { it.id }
        for (id in fixtureIds) {
            val asset = byId["ms-$id"]
            assertNotNull("asset ms-$id missing", asset)
            assertEquals("INDEXED", asset!!.indexState)
            assertNotNull(
                db.embeddingDao().find(asset.fingerprint, IndexVersions.MODEL_VERSION, IndexVersions.PREPROCESS_VERSION),
            )
        }
    }

    @Test
    fun checkpoint1ResumeAfterScanPage() = runBlocking {
        repeat(3) {
            db.clearAllTables()
            val firstPage = scanFixtures(pageSize = 5, lastId = fixtureIds.first() - 1)
            db.assetDao().upsert(firstPage)
            val checkpointId = firstPage.last().id.removePrefix("ms-").toLong()
            db.syncStateDao().upsert(seedSync("SCANNING", "scan-cp1", checkpointId))
            assertEquals(ListenableWorker.Result.success(), runWorker())
            assertAllFixturesIndexed()
            val sync = db.syncStateDao().get()!!
            assertEquals("SEARCHABLE", sync.state)
            assertNull(sync.scanRunId)
            assertEquals(1L, sync.completedGeneration)
            assertTrue(db.eventDao().allEvents().isNotEmpty())
        }
    }

    @Test
    fun checkpoint2ResumeAfterTenEncodedKeepsExistingVectors() = runBlocking {
        repeat(3) {
            db.clearAllTables()
            val all = scanFixtures(pageSize = 1000, lastId = fixtureIds.first() - 1)
            db.assetDao().upsert(all)
            val fixtures = fixtureIds.mapNotNull { id -> all.firstOrNull { it.id == "ms-$id" } }
            assertEquals(12, fixtures.size)
            val provider = OnnxMobileClipProvider.fromAssets(context)
            try {
                for (asset in fixtures.take(10)) {
                    val bitmap = BitmapSubtitleRenderer.decodePhoto(context, Uri.parse(asset.sourceUri))
                    val vector = try { provider.embedImage(bitmap) } finally { bitmap.recycle() }
                    db.embeddingDao().insertIgnore(
                        listOf(EmbeddingRecord(asset.fingerprint, IndexVersions.MODEL_VERSION, IndexVersions.PREPROCESS_VERSION, vector).toEntity()),
                    )
                    db.assetDao().upsert(listOf(asset.copy(indexState = "INDEXED")))
                }
            } finally {
                provider.close()
            }
            val firstFingerprint = fixtures.first().fingerprint
            val vectorBefore = db.embeddingDao()
                .find(firstFingerprint, IndexVersions.MODEL_VERSION, IndexVersions.PREPROCESS_VERSION)!!.vector
            db.syncStateDao().upsert(seedSync("INDEXING", "scan-cp2", fixtureIds.last()))
            assertEquals(ListenableWorker.Result.success(), runWorker())
            assertAllFixturesIndexed()
            val vectorAfter = db.embeddingDao()
                .find(firstFingerprint, IndexVersions.MODEL_VERSION, IndexVersions.PREPROCESS_VERSION)!!.vector
            assertTrue("existing vector must not be recomputed", vectorBefore.contentEquals(vectorAfter))
            assertEquals("SEARCHABLE", db.syncStateDao().get()!!.state)
        }
    }

    @Test
    fun checkpoint3ResumeAfterEventCommitDoesNotRebuildEvents() = runBlocking {
        repeat(3) {
            db.clearAllTables()
            db.syncStateDao().upsert(seedSync("PENDING", null, 0))
            assertEquals(ListenableWorker.Result.success(), runWorker())
            val eventsBefore = db.eventDao().allEvents()
            val refsBefore = db.eventDao().allRefs()
            assertTrue(eventsBefore.isNotEmpty())
            // 模拟事件提交后、SEARCHABLE 落库前被杀。
            db.syncStateDao().updateState("INDEXING", null)
            db.syncStateDao().updateScanCheckpoint(windowBase, fixtureIds.last(), "scan-cp3")
            assertEquals(ListenableWorker.Result.success(), runWorker())
            assertEquals(eventsBefore, db.eventDao().allEvents())
            assertEquals(refsBefore, db.eventDao().allRefs())
            assertEquals("SEARCHABLE", db.syncStateDao().get()!!.state)
        }
    }
}
