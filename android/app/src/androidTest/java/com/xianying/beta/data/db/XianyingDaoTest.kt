package com.xianying.beta.data.db

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xianying.beta.BetaFixtures
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Room DAO 语义（真机执行挂起）：幂等 upsert、insertIgnore 保旧向量、
 * 事件单事务重建、修订不可覆盖、同步断点持久化。v1 无迁移路径。
 */
@RunWith(AndroidJUnit4::class)
class XianyingDaoTest {

    private lateinit var db: XianyingDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            XianyingDatabase::class.java,
        ).build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun assetUpsertIsIdempotent() = runBlocking {
        val asset = BetaFixtures.assetEntity("a1", "content://media/external/images/media/1", 1000, 2048)
        db.assetDao().upsert(listOf(asset))
        db.assetDao().upsert(listOf(asset))
        assertEquals(1, db.assetDao().all().size)
        db.assetDao().upsert(listOf(asset.copy(indexState = "INDEXED")))
        assertEquals("INDEXED", db.assetDao().byIds(listOf("a1")).single().indexState)
    }

    @Test
    fun embeddingInsertIgnoreKeepsFirstVector() = runBlocking {
        val first = EmbeddingEntity("fp1", "m1", "p1", ByteArray(16) { it.toByte() }, 4)
        val second = first.copy(vector = ByteArray(16) { (it + 1).toByte() })
        db.embeddingDao().insertIgnore(listOf(first))
        db.embeddingDao().insertIgnore(listOf(second))
        assertEquals(1, db.embeddingDao().count())
        val stored = db.embeddingDao().find("fp1", "m1", "p1")!!
        assertTrue(first.vector.contentEquals(stored.vector))
    }

    @Test
    fun eventRebuildReplacesRemovedEventsAtomically() = runBlocking {
        val old = EventEntity("e-old", 0, 1000, null)
        db.eventDao().insertEvents(listOf(old))
        db.eventDao().insertRefs(listOf(EventAssetRef("e-old", "a1", 0)))
        val new = EventEntity("e-new", 2000, 3000, null)
        db.eventDao().rebuild(listOf(new), listOf(EventAssetRef("e-new", "a2", 0)), listOf("e-old"))
        assertEquals(listOf("e-new"), db.eventDao().allEvents().map { it.id })
        assertEquals(listOf("e-new"), db.eventDao().allRefs().map { it.eventId })
    }

    @Test
    fun edlRevisionCannotBeOverwritten() = runBlocking {
        val edl = EdlEntity("p1", 1, 30000, "LOCAL_TEMPLATE", "photo-silent-aac-v1")
        val shot = ShotEntity("p1", 1, 0, "a1", 0, 5000, "OPENING", 5000, null, "k0")
        db.edlDao().insertRevision(edl, listOf(shot), emptyList())
        assertEquals(1L, db.edlDao().latestRevision("p1"))
        try {
            db.edlDao().insertRevision(edl, listOf(shot), emptyList())
            fail("duplicate revision must abort")
        } catch (expected: SQLiteConstraintException) {
            assertEquals(1, db.edlDao().shots("p1", 1).size)
        }
    }

    @Test
    fun syncCheckpointAndGenerationPersist() = runBlocking {
        db.syncStateDao().upsert(
            SyncStateEntity(0, 1, 0, 0, 0, null, 0, "PENDING", null),
        )
        db.syncStateDao().bumpDesiredGeneration()
        db.syncStateDao().updateScanCheckpoint(5000, 42, "run-1")
        val state = db.syncStateDao().get()!!
        assertEquals(2L, state.desiredGeneration)
        assertEquals(42L, state.lastMediaStoreId)
        assertEquals("run-1", state.scanRunId)
        assertEquals(5000L, state.lastScanModifiedMs)
        db.syncStateDao().setCompletedGeneration(2)
        db.syncStateDao().updateScanCheckpoint(9000, 0, null)
        val done = db.syncStateDao().get()!!
        assertEquals(2L, done.completedGeneration)
        assertNull(done.scanRunId)
    }

    @Test
    fun segmentAndRevisionRefsRoundTrip() = runBlocking {
        val segment = SegmentEntity("k0", "/data/clips/k0.mp4", 100, "sha", "DONE", 1)
        db.segmentDao().upsert(segment)
        db.segmentDao().upsertRefs(listOf(RevisionSegmentRef("p1", 1, 0, "k0")))
        assertEquals(segment, db.segmentDao().byKey("k0"))
        assertEquals(listOf("k0"), db.segmentDao().refs("p1", 1).map { it.cacheKey })
        assertEquals(listOf(segment), db.segmentDao().byKeys(listOf("k0", "missing")))
    }
}
