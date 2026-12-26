package com.xianying.beta.data

import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteFullException
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
import com.xianying.beta.data.task.FailureAction
import com.xianying.beta.data.task.FailureKind
import com.xianying.beta.data.task.TaskFailurePolicy
import com.xianying.beta.ui.requiredPermissions
import com.xianying.beta.ui.scopeFromGrants
import com.xianying.g0.model.OnnxMobileClipProvider
import com.xianying.g0.render.BitmapSubtitleRenderer
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Q0-03 故障注入设备套件。本轮（无 D1/D2）只要求 compileDebugAndroidTestKotlin 通过；
 * 所有标注 RequiresD1D2 的用例须在 D1（API34 部分授权/撤销重点）与 D2 真机执行。
 * 不修改任何全局安全设置；shell 权限变更在 finally 与 @After 双重恢复原状态。
 */
@RunWith(AndroidJUnit4::class)
class FaultInjectionDeviceTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val targetPackage: String get() = context.packageName

    private val touchedPermissions = mutableMapOf<String, Boolean>()
    private val insertedMediaUris = mutableListOf<android.net.Uri>()
    private lateinit var workDir: File

    @After
    fun tearDown() = runBlocking {
        // 兜底恢复所有被改动过的权限，避免影响后续测试用例（如 PermissionMatrixTest）。
        for ((perm, originallyGranted) in touchedPermissions) {
            restoreShellPermission(perm, originallyGranted)
        }
        touchedPermissions.clear()
        insertedMediaUris.forEach { BetaFixtures.deleteQuietly(context, it) }
        insertedMediaUris.clear()
        XianyingDatabase.getInstance(context).clearAllTables()
        if (::workDir.isInitialized) workDir.deleteRecursively()
    }

    private fun runShell(command: String): String {
        val pfd: ParcelFileDescriptor = InstrumentationRegistry.getInstrumentation()
            .uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
            input.readBytes().toString(Charsets.UTF_8)
        }
    }

    private fun restoreShellPermission(permission: String, grant: Boolean) {
        val op = if (grant) "grant" else "revoke"
        runShell("pm $op $targetPackage $permission")
    }

    private fun isGranted(permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun mediaPermission(): String = when {
        Build.VERSION.SDK_INT >= 33 -> "android.permission.READ_MEDIA_IMAGES"
        else -> "android.permission.READ_EXTERNAL_STORAGE"
    }

    /**
     * Q0-03 权限撤销：pm revoke 目标包权限后 checkSelfPermission 变为 denied；
     * finally 恢复原授权状态。前置条件：D1/D2 测试设备，目标包未被设备策略禁止撤销权限。
     */
    @Test
    fun permissionRevokeViaShellMarksDeniedAndRestoresRequiresD1D2() {
        val perm = mediaPermission()
        val originalGranted = isGranted(perm)
        touchedPermissions[perm] = originalGranted

        try {
            runShell("pm revoke $targetPackage $perm")
            assertFalse("after pm revoke, $perm must be denied", isGranted(perm))
            // 撤销后权限范围映射不得仍为 FULL（按当前 API 的完整权限集判断）。
            val grantsAfter = requiredPermissions().associateWith { isGranted(it) }
            val scopeAfter = scopeFromGrants(grantsAfter)
            if (Build.VERSION.SDK_INT < 34 || !isGranted("android.permission.READ_MEDIA_VISUAL_USER_SELECTED")) {
                assertTrue(scopeAfter != AccessScope.FULL)
            }
        } finally {
            restoreShellPermission(perm, originalGranted)
        }
        assertEquals("original grant state must be restored in finally", originalGranted, isGranted(perm))
        touchedPermissions.remove(perm)
    }

    /**
     * 权限范围映射在当前设备真实 SDK 分支上的判据（API29-32 / 33 / 34 分支互斥验证）。
     */
    @Test
    fun permissionScopeMappingMatchesCurrentDeviceSdk() {
        val images = "android.permission.READ_MEDIA_IMAGES"
        val video = "android.permission.READ_MEDIA_VIDEO"
        val selected = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
        val legacy = "android.permission.READ_EXTERNAL_STORAGE"
        when {
            Build.VERSION.SDK_INT >= 34 -> {
                assertEquals(
                    AccessScope.FULL,
                    scopeFromGrants(mapOf(images to true, video to true, selected to false)),
                )
                assertEquals(
                    AccessScope.SELECTED,
                    scopeFromGrants(mapOf(images to true, video to false, selected to false)),
                )
                assertEquals(
                    AccessScope.SELECTED,
                    scopeFromGrants(mapOf(images to false, video to false, selected to true)),
                )
                assertNull(
                    scopeFromGrants(mapOf(images to false, video to false, selected to false)),
                )
            }
            Build.VERSION.SDK_INT >= 33 -> {
                assertEquals(
                    AccessScope.FULL,
                    scopeFromGrants(mapOf(images to true, video to true)),
                )
                assertNull(scopeFromGrants(mapOf(images to false, video to false)))
            }
            else -> {
                assertEquals(AccessScope.FULL, scopeFromGrants(mapOf(legacy to true)))
                assertNull(scopeFromGrants(mapOf(legacy to false)))
            }
        }
    }

    /**
     * Q0-03 损坏素材：截断 / 随机字节文件被 SegmentCacheVerifier 拒绝，
     * 随机垃圾字节被 Android BitmapFactory 解码器拒绝且不抛未捕获异常。
     */
    @Test
    fun corruptedAssetRejectedByVerifierAndDecoderRequiresD1D2() {
        workDir = File(context.cacheDir, "fault-corrupt-${System.nanoTime()}").apply { mkdirs() }
        try {
            val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            val validJpeg = java.io.ByteArrayOutputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                bmp.recycle()
                out.toByteArray()
            }
            assertNotNull(BitmapFactory.decodeByteArray(validJpeg, 0, validJpeg.size))
            val expectedSha = com.xianying.beta.data.cache.SegmentCacheVerifier.sha256(
                File(workDir, "valid-source.bin").apply { writeBytes(validJpeg) },
            )

            val truncated = File(workDir, "truncated.jpg").apply { writeBytes(validJpeg.copyOf(validJpeg.size / 3)) }
            assertFalse(
                com.xianying.beta.data.cache.SegmentCacheVerifier.verify(truncated, validJpeg.size.toLong(), expectedSha),
            )

            val randomBytes = ByteArray(4096) { ((it * 73) % 256).toByte() }
            val garbage = File(workDir, "garbage.jpg").apply { writeBytes(randomBytes) }
            assertFalse(
                com.xianying.beta.data.cache.SegmentCacheVerifier.verify(garbage, validJpeg.size.toLong(), expectedSha),
            )
            assertNull(BitmapFactory.decodeByteArray(randomBytes, 0, randomBytes.size))

            val empty = File(workDir, "empty.jpg").apply { writeBytes(ByteArray(0)) }
            assertFalse(
                com.xianying.beta.data.cache.SegmentCacheVerifier.verify(empty, validJpeg.size.toLong(), expectedSha),
            )
        } finally {
            workDir.deleteRecursively()
        }
    }

    /**
     * Q0-03 空间不足：用 SQLite PRAGMA max_page_count 在隔离内存库上制造真实 SQLITE_FULL，
     * 不填满设备磁盘、不修改全局存储设置。断言抛出 SQLiteFullException（含 cause 链）且策略为
     * FAIL / STORAGE_FULL。前置条件：D1/D2 设备 SQLite 支持 max_page_count 下调。
     */
    @Test
    fun storageFullSqliteInjectionThrowsRealSqliteFullAndMapsToPolicyRequiresD1D2() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, XianyingDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val sqliteDb = db.openHelper.writableDatabase
            val originalMax = sqliteDb.query("PRAGMA max_page_count").use { cursor ->
                cursor.moveToFirst(); cursor.getLong(0)
            }
            val pageCount = sqliteDb.query("PRAGMA page_count").use { cursor ->
                cursor.moveToFirst(); cursor.getLong(0)
            }
            val lowered = sqliteDb.query("PRAGMA max_page_count = $pageCount").use { cursor ->
                cursor.moveToFirst(); cursor.getLong(0)
            }
            // 若某 ROM 不支持下调 page limit，显式跳过而不伪造通过。
            assumeTrue("SQLite max_page_count pragma must be adjustable", lowered < originalMax)

            try {
                val payload = "x".repeat(8192)
                var caught: Exception? = null
                outer@ for (batchIndex in 0 until 200) {
                    val rows = (0 until 50).map { i ->
                        val n = batchIndex * 50 + i
                        AssetEntity(
                            id = "full-$n",
                            sourceUri = "content://fault/$n/$payload",
                            dateModified = n.toLong(),
                            sizeBytes = payload.length.toLong(),
                            type = "PHOTO",
                            dateMs = n.toLong(),
                            latitude = null,
                            longitude = null,
                            qualityScore = 0.5f,
                            durationMs = 0L,
                            width = 100,
                            height = 100,
                            fingerprint = "$n-$payload",
                            eventId = null,
                            indexState = "PENDING",
                            accessScope = "FULL",
                        )
                    }
                    try {
                        db.assetDao().upsert(rows)
                    } catch (error: Exception) {
                        caught = error
                        break@outer
                    }
                }
                assertNotNull("expected SQLiteFullException under lowered max_page_count", caught)
                var cursorThrowable: Throwable? = caught
                var sawFull = false
                while (cursorThrowable != null) {
                    if (cursorThrowable is SQLiteFullException ||
                        cursorThrowable.message?.contains("SQLITE_FULL") == true ||
                        cursorThrowable.javaClass.simpleName == "SQLiteFullException"
                    ) {
                        sawFull = true
                    }
                    cursorThrowable = cursorThrowable.cause.takeIf { it !== cursorThrowable }
                }
                assertTrue("exception chain must contain SQLiteFullException, got $caught", sawFull)
                val decision = TaskFailurePolicy.decide(FailureKind.STORAGE_FULL, attempt = 1)
                assertEquals(FailureAction.FAIL, decision.action)
                assertEquals("STORAGE_FULL", decision.reasonCode)
            } finally {
                sqliteDb.query("PRAGMA max_page_count = $originalMax").use { it.moveToFirst() }
            }
        } finally {
            db.close()
        }
    }

    /**
     * Q0-03 进程被杀恢复：预置 10 张已编码 INDEXED + 2 张 PENDING 的"被杀现场"，
     * 用 TestWorkerBuilder 以 runAttemptCount=1 重新拉起 MediaSyncWorker：
     * 断言恢复后 12 张全部 INDEXED、已有向量未被重复推理覆盖、轮次代次恰好推进一次。
     * 前置条件：D1/D2 真机（需 READ_MEDIA_IMAGES 权限以读取测试插入的 MediaStore 图片）。
     */
    @Test
    fun processKillCheckpointResumeDoesNotDuplicateWorkRequiresD1D2() = runBlocking {
        val perm = mediaPermission()
        val originalGranted = isGranted(perm)
        touchedPermissions[perm] = originalGranted
        workDir = File(context.cacheDir, "fault-resume-${System.nanoTime()}").apply { mkdirs() }
        val db = XianyingDatabase.getInstance(context)
        try {
            runShell("pm grant $targetPackage $perm")
            db.clearAllTables()
            val fixtureUris: List<android.net.Uri> = (0 until 12).map { index ->
                val uri = BetaFixtures.insertPhoto(context, BetaFixtures.createPhotoFile(workDir, index))
                insertedMediaUris.add(uri)
                uri
            }
            val fixtureIds = fixtureUris.map { "ms-${BetaFixtures.mediaStoreId(it)}" }.toSet()
            val now = System.currentTimeMillis()
            val assets = fixtureUris.mapIndexed { index, uri ->
                val id = "ms-${BetaFixtures.mediaStoreId(uri)}"
                AssetEntity(
                    id = id,
                    sourceUri = uri.toString(),
                    dateModified = now / 1000,
                    sizeBytes = File(workDir, "photo-$index.jpg").length().coerceAtLeast(1L),
                    type = "PHOTO",
                    dateMs = now,
                    latitude = null,
                    longitude = null,
                    qualityScore = 0.8f,
                    durationMs = 0L,
                    width = 1600,
                    height = 1200,
                    fingerprint = "resume-fp-$index",
                    eventId = null,
                    indexState = "PENDING",
                    accessScope = AccessScope.FULL.name,
                )
            }
            db.assetDao().upsert(assets)
            assumeTrue("all 12 fixture assets must exist in test DB", db.assetDao().byIds(assets.map { it.id }).size == 12)

            // 预编码前 10 张（CP2 被杀前已提交检查点）。
            val provider = OnnxMobileClipProvider.fromAssets(context)
            try {
                for (asset in assets.take(10)) {
                    val bitmap = BitmapSubtitleRenderer.decodePhoto(context, android.net.Uri.parse(asset.sourceUri))
                    val vector = try { provider.embedImage(bitmap) } finally { bitmap.recycle() }
                    val record = com.xianying.beta.domain.model.EmbeddingRecord(
                        asset.fingerprint,
                        IndexVersions.MODEL_VERSION,
                        IndexVersions.PREPROCESS_VERSION,
                        vector,
                    )
                    db.embeddingDao().insertIgnore(listOf(record.toEntity()))
                    db.assetDao().upsert(listOf(asset.copy(indexState = "INDEXED")))
                }
            } finally {
                provider.close()
            }
            val protectedFingerprint = assets.first().fingerprint
            val vectorBefore = db.embeddingDao()
                .find(protectedFingerprint, IndexVersions.MODEL_VERSION, IndexVersions.PREPROCESS_VERSION)!!
                .vector
            val nowMs = System.currentTimeMillis()
            db.syncStateDao().upsert(
                SyncStateEntity(
                    id = 0,
                    desiredGeneration = 1,
                    completedGeneration = 0,
                    lastScanModifiedMs = nowMs - 10_000,
                    lastFullReconcileMs = nowMs,
                    scanRunId = null,
                    lastMediaStoreId = 0,
                    state = "INDEXING",
                    reasonCode = null,
                ),
            )
            assertTrue(fixtureIds.size == 12)

            val worker = TestWorkerBuilder.from(context, com.xianying.beta.data.sync.MediaSyncWorker::class.java)
                .setInputData(
                    workDataOf(
                        com.xianying.beta.data.sync.MediaSyncWorker.KEY_ACCESS_SCOPE to AccessScope.FULL.name,
                        com.xianying.beta.data.sync.MediaSyncWorker.KEY_INCLUDE_VIDEO to false,
                    ),
                )
                .setRunAttemptCount(1)
                .build()
            val result = worker.doWork()
            assertEquals(ListenableWorker.Result.success(), result)

            val byId = db.assetDao().byIds(assets.map { it.id }).associateBy { it.id }
            for (asset in assets) {
                assertEquals("INDEXED", byId[asset.id]?.indexState)
                assertNotNull(
                    db.embeddingDao().find(asset.fingerprint, IndexVersions.MODEL_VERSION, IndexVersions.PREPROCESS_VERSION),
                )
            }
            val vectorAfter = db.embeddingDao()
                .find(protectedFingerprint, IndexVersions.MODEL_VERSION, IndexVersions.PREPROCESS_VERSION)!!.vector
            assertTrue("resumed worker must not recompute vectors completed before kill", vectorBefore.contentEquals(vectorAfter))
            val sync = db.syncStateDao().get()!!
            assertEquals("SEARCHABLE", sync.state)
            assertEquals(1L, sync.completedGeneration)
        } finally {
            restoreShellPermission(perm, originalGranted)
            touchedPermissions.remove(perm)
            db.clearAllTables()
        }
    }
}
