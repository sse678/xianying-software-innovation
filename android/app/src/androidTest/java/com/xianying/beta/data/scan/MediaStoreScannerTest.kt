package com.xianying.beta.data.scan

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xianying.beta.BetaFixtures
import com.xianying.beta.data.db.AccessScope
import com.xianying.beta.data.db.AssetEntity
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 真实 MediaStore 插入 -> 分页扫描 -> 行映射（真机执行挂起）。
 * 夹具行测试后删除；断言只针对夹具 id，避免受设备既有媒体影响。
 */
@RunWith(AndroidJUnit4::class)
class MediaStoreScannerTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val inserted = mutableListOf<Uri>()
    private lateinit var workDir: File

    @Before
    fun setUp() {
        workDir = File(context.cacheDir, "scanner-test").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        inserted.forEach { BetaFixtures.deleteQuietly(context, it) }
        workDir.deleteRecursively()
    }

    @Test
    fun paginatesByIdAscendingAndMapsFixtureRows() {
        val windowBase = System.currentTimeMillis() - 5000
        val ids = (0 until 3).map { index ->
            val uri = BetaFixtures.insertPhoto(context, BetaFixtures.createPhotoFile(workDir, index))
            inserted.add(uri)
            BetaFixtures.mediaStoreId(uri)
        }.sorted()
        val scanner = MediaStoreScanner(context)
        val collected = mutableListOf<AssetEntity>()
        var lastId = ids.first() - 1
        var previousLast = lastId
        repeat(10) {
            val page = scanner.scanPage(
                ScanQueryBuilder.build(lastId, windowBase, fullReconcile = false, includeVideo = false, pageSize = 2),
                AccessScope.FULL,
            )
            if (page.assets.isEmpty()) return@repeat
            val numericIds = page.assets.map { it.id.removePrefix("ms-").toLong() }
            assertEquals(numericIds.sorted(), numericIds)
            assertTrue(numericIds.all { it > lastId })
            assertTrue(page.assets.size <= 2)
            collected.addAll(page.assets)
            previousLast = lastId
            lastId = page.lastMediaStoreId
            assertTrue(lastId > previousLast)
            if (collected.map { it.id.removePrefix("ms-").toLong() }.containsAll(ids)) return@repeat
        }
        val scannedIds = collected.map { it.id.removePrefix("ms-").toLong() }
        assertTrue("fixtures missing from scan: " + ids, scannedIds.containsAll(ids))
        val fixture = collected.first { it.id == "ms-" + ids.first() }
        assertEquals("content://media/external/images/media/" + ids.first(), fixture.sourceUri)
        assertEquals("PHOTO", fixture.type)
        assertEquals("PENDING", fixture.indexState)
        assertEquals(
            ScanReconciler.fingerprint(fixture.sourceUri, fixture.dateModified, fixture.sizeBytes),
            fixture.fingerprint,
        )
        assertTrue(fixture.dateMs > 0)
        assertTrue(fixture.sizeBytes > 0)
    }
}
