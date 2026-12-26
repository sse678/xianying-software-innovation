package com.xianying.beta.data.task

import com.xianying.beta.data.cache.SegmentCacheVerifier
import com.xianying.beta.data.db.AccessScope
import com.xianying.beta.data.db.AssetEntity
import com.xianying.beta.data.db.RevisionSegmentRef
import com.xianying.beta.data.db.SegmentEntity
import com.xianying.beta.data.index.AssetEncodeBatchRunner
import com.xianying.beta.data.index.classifyWorkerFailure
import com.xianying.beta.data.render.RenderResumePlanner
import com.xianying.beta.data.scan.ScanReconciler
import com.xianying.beta.domain.state.FlowType
import com.xianying.beta.domain.state.ProjectState
import com.xianying.beta.domain.state.ProjectStateMachine
import com.xianying.beta.domain.state.TaskState
import com.xianying.beta.domain.state.TransitionResult
import com.xianying.beta.ui.scopeFromGrants
import com.xianying.g0.cache.SegmentCache
import com.xianying.g0.cache.SegmentCacheKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Q0-03 五类故障注入的离线纯逻辑判据矩阵（权限撤销 / 损坏素材与缓存 / 空间不足 /
 * 编码失败 / 进程被杀恢复无重复）。设备层补充见 FaultInjectionDeviceTest（D1/D2）。
 */
class FaultInjectionMatrixTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val sanitizedCode = Regex("[A-Z0-9_]+")

    private fun asset(
        id: String,
        modified: Long = 1000L,
        size: Long = 4096L,
        scope: String = AccessScope.FULL.name,
        state: String = "INDEXED",
        eventId: String? = "ev-1",
    ) = AssetEntity(
        id = id,
        sourceUri = "content://media/external/images/media/$id",
        dateModified = modified,
        sizeBytes = size,
        type = "PHOTO",
        dateMs = modified,
        latitude = null,
        longitude = null,
        qualityScore = 0.8f,
        durationMs = 0L,
        width = 4000,
        height = 3000,
        fingerprint = ScanReconciler.fingerprint("content://media/external/images/media/$id", modified, size),
        eventId = eventId,
        indexState = state,
        accessScope = scope,
    )

    @Test
    fun permissionRevocationIsTerminalSanitizedAndClearsLegacyScope() {
        for (attempt in listOf(1, 2, 3)) {
            val decision = TaskFailurePolicy.decide(FailureKind.PERMISSION, attempt)
            assertEquals(FailureAction.FAIL, decision.action)
            assertEquals("PERMISSION_REVOKED", decision.reasonCode)
            assertTrue(sanitizedCode.matches(decision.reasonCode))
            assertFalse(decision.reasonCode.contains('/'))
            assertFalse(decision.reasonCode.contains("Exception"))
        }

        // 带私有路径的 SecurityException 经 classify->policy 后绝不泄漏路径/堆栈。
        val denied = SecurityException("Permission Denial reading /storage/emulated/0/DCIM/private.jpg")
        val kind = classifyWorkerFailure(denied)
        assertEquals(FailureKind.PERMISSION, kind)
        val code = TaskFailurePolicy.decide(kind, 1).reasonCode
        assertEquals("PERMISSION_REVOKED", code)
        assertFalse(code.contains("DCIM"))

        // 状态机拒绝带路径的原因码，只接受脱敏大写下划线码。
        val bad = ProjectStateMachine.transition(
            TaskState(ProjectState.SCANNING, FlowType.INDEX),
            ProjectState.FAILED,
            "PERMISSION: /sdcard/secret",
        )
        assertTrue(bad is TransitionResult.Rejected)
        val ok = ProjectStateMachine.transition(
            TaskState(ProjectState.INDEXING, FlowType.INDEX),
            ProjectState.FAILED,
            code,
        )
        assertTrue(ok is TransitionResult.Accepted)
        assertEquals("PERMISSION_REVOKED", (ok as TransitionResult.Accepted).next.reasonCode)

        // 纯 JVM 权限范围映射：legacy 存储权限授予/撤销（API33/34 分支在 D1/D2 仪器测试断言）。
        val legacyPerm = "android.permission.READ_EXTERNAL_STORAGE"
        assertEquals(AccessScope.FULL, scopeFromGrants(mapOf(legacyPerm to true)))
        assertNull(scopeFromGrants(mapOf(legacyPerm to false)))
        assertNull(scopeFromGrants(emptyMap()))
    }

    @Test
    fun corruptedAssetAndCacheAreRejectedWithoutCrashAndAssetContinues() {
        val original = ByteArray(512) { (it % 251).toByte() }
        val file = File(folder.root, "clip.mp4").apply { writeBytes(original) }
        val sha = SegmentCacheVerifier.sha256(file)
        assertTrue(SegmentCacheVerifier.verify(file, original.size.toLong(), sha))

        // 1) 同长度内容篡改（sha 不符）
        val tampered = original.copyOf().apply { this[10] = (this[10] + 1).toByte() }
        file.writeBytes(tampered)
        assertFalse(SegmentCacheVerifier.verify(file, original.size.toLong(), sha))

        // 2) 截断导致长度不符
        file.writeBytes(original.copyOf(120))
        assertFalse(SegmentCacheVerifier.verify(file, original.size.toLong(), sha))

        // 3) 空文件（被清空）
        file.writeBytes(ByteArray(0))
        assertFalse(SegmentCacheVerifier.verify(file, original.size.toLong(), sha))

        // 4) 文件不存在
        file.delete()
        assertFalse(SegmentCacheVerifier.verify(file, original.size.toLong(), sha))

        // 5) G0 SegmentCache 被篡改后 verify 返回 null 并自动失效清理
        val cacheDir = folder.newFolder("g0cache")
        val key = SegmentCacheKey("r1", "fp-1", 0L, 1000L, "a".repeat(64), "b".repeat(64))
        val source = File(folder.root, "source.mp4").apply { writeBytes(original) }
        val entry = SegmentCache(cacheDir).put(key, source)
        assertTrue(entry.file.isFile)
        entry.file.writeBytes(original.copyOf(10))
        val cache = SegmentCache(cacheDir)
        assertNull(cache.verify(key))
        assertFalse(entry.file.exists())

        // 6) moveVerified 拒绝损坏临时文件且不覆盖目标
        val target = File(folder.root, "out/final.mp4")
        val badTemp = File(folder.root, "bad.tmp").apply { writeBytes(ByteArray(0)) }
        assertFalse(SegmentCacheVerifier.moveVerified(badTemp, target, original.size.toLong(), sha))
        assertFalse(target.exists())

        // 7) 损坏素材在编码层标 FAILED 且不阻塞同批健康素材
        kotlinx.coroutines.test.runTest {
            val rows = (1..3).map { asset("m$it", state = "PENDING", eventId = null) }
            val result = AssetEncodeBatchRunner().run(
                pending = rows,
                encodeOne = { row ->
                    if (row.id != "m2") return@run
                    throw IllegalArgumentException("corrupt image stream")
                },
                persistBatch = {},
            )
            assertEquals(2, result.report.encoded)
            assertEquals(1, result.report.failed)
            assertEquals("FAILED", result.outcomes.first { it.assetId == "m2" }.indexState)
        }
    }

    @Test
    fun storageFullIsTerminalAndMappedFromSqliteFullSignals() {
        val decision = TaskFailurePolicy.decide(FailureKind.STORAGE_FULL, 1)
        assertEquals(FailureAction.FAIL, decision.action)
        assertEquals("STORAGE_FULL", decision.reasonCode)
        assertTrue(sanitizedCode.matches(decision.reasonCode))

        val simulated = IllegalStateException("insert failed: SQLITE_FULL (code 13)")
        assertEquals(FailureKind.STORAGE_FULL, classifyWorkerFailure(simulated))
        val workerDecision = TaskFailurePolicy.decide(classifyWorkerFailure(simulated), 2)
        assertEquals(FailureAction.FAIL, workerDecision.action)
        assertEquals("STORAGE_FULL", workerDecision.reasonCode)
    }

    @Test
    fun encoderFailureRetriesAttemptOneAndTwoThenFailsAtThree() {
        val d1 = TaskFailurePolicy.decide(FailureKind.ENCODER, 1)
        val d2 = TaskFailurePolicy.decide(FailureKind.ENCODER, 2)
        val d3 = TaskFailurePolicy.decide(FailureKind.ENCODER, 3)
        assertEquals(FailureAction.RETRY, d1.action)
        assertEquals(FailureAction.RETRY, d2.action)
        assertEquals(FailureAction.FAIL, d3.action)
        assertEquals("ENCODER_FAILED", d1.reasonCode)
        assertEquals("ENCODER_FAILED", d2.reasonCode)
        assertEquals("ENCODER_FAILED", d3.reasonCode)
    }

    @Test
    fun processKillRenderResumeNeverRerendersVerifiedDoneSegments() {
        val refs = (0 until 6).map { RevisionSegmentRef("proj1", 2L, it, "k$it") }
        val segments = mutableMapOf(
            "k0" to SegmentEntity("k0", "/c/k0.mp4", 100, "h0", "DONE", 1L),
            "k1" to SegmentEntity("k1", "/c/k1.mp4", 100, "h1", "DONE", 1L),
            "k2" to SegmentEntity("k2", "/c/k2.mp4", 90, "corrupt", "DONE", 1L), // 落盘哈希不符
            "k3" to SegmentEntity("k3", "/c/k3.mp4", 0, "", "RENDERING", 1L), // 渲染中被杀
            "k4" to SegmentEntity("k4", "/c/k4.mp4", 0, "", "FAILED", 1L),
            // k5 进程被杀时尚未写入 DB
        )
        val verified = mutableSetOf("k0", "k1")

        val resume1 = RenderResumePlanner.plan(refs, segments, verified)
        assertEquals(listOf("k0", "k1"), resume1.reusable.map { it.cacheKey })
        assertEquals(listOf("k2", "k3", "k4", "k5"), resume1.toRender.map { it.cacheKey })

        // 模拟恢复执行完 toRender 后再次中断：已完成项全部可复用。
        for (ref in resume1.toRender) {
            segments[ref.cacheKey] = SegmentEntity(ref.cacheKey, "/c/${ref.cacheKey}.mp4", 100, "h", "DONE", 2L)
            verified.add(ref.cacheKey)
        }
        val resume2 = RenderResumePlanner.plan(refs, segments, verified)
        assertEquals(0, resume2.toRender.size)
        assertEquals((0 until 6).map { "k$it" }, resume2.reusable.map { it.cacheKey })
        // 再次重启幂等，无重复渲染项。
        assertEquals(resume2, RenderResumePlanner.plan(refs, segments, verified))
    }

    @Test
    fun processKillIncrementalAndFullReconcileAreIdempotentAndDoNotOverDelete() {
        val existing = listOf(
            asset("1"),
            asset("2"),
            asset("3", state = "PENDING", eventId = null),
            asset("s1", scope = AccessScope.SELECTED.name),
            asset("i1", scope = AccessScope.IMPORTED.name),
        )
        val db = existing.associateBy { it.id }.toMutableMap()

        // 增量扫描页只扫到 1、2：未扫到的资产绝不能被增量对账误删。
        val page = listOf(asset("1"), asset("2"))
        val inc1 = ScanReconciler.reconcile(page, db.values.toList(), fullReconcile = false)
        assertTrue(inc1.toDeleteIds.isEmpty())
        assertTrue(inc1.toUpsert.isEmpty()) // 已 INDEXED 未变更资产不重复 upsert、不重置状态
        assertEquals(2, inc1.unchangedCount)
        assertEquals("INDEXED", db["1"]!!.indexState)

        // 全量对账且 1、2、3 仍在相册：SELECTED/IMPORTED 与未删除 FULL 资产全部保留。
        val allScanned = listOf(asset("1"), asset("2"), asset("3", state = "PENDING", eventId = null))
        val full1 = ScanReconciler.reconcile(allScanned, db.values.toList(), fullReconcile = true)
        assertTrue(full1.toDeleteIds.isEmpty())
        for (row in full1.toUpsert) db[row.id] = row
        assertEquals(5, db.size)
        assertEquals("INDEXED", db["1"]!!.indexState)
        assertEquals("ev-1", db["1"]!!.eventId)

        // 幂等：相同扫描输入再对账一次 toUpsert 为空。
        val full2 = ScanReconciler.reconcile(allScanned, db.values.toList(), fullReconcile = true)
        assertTrue(full2.toUpsert.isEmpty())
        assertTrue(full2.toDeleteIds.isEmpty())
        assertEquals(3, full2.unchangedCount)

        // 真删除：相册移除 FULL 资产 2 后，全量对账删除 2，但保留 SELECTED/IMPORTED；二次执行幂等。
        val afterDeleteScan = listOf(asset("1"), asset("3", state = "PENDING", eventId = null))
        val del1 = ScanReconciler.reconcile(afterDeleteScan, db.values.toList(), fullReconcile = true)
        assertEquals(listOf("2"), del1.toDeleteIds)
        for (id in del1.toDeleteIds) db.remove(id)
        val del2 = ScanReconciler.reconcile(afterDeleteScan, db.values.toList(), fullReconcile = true)
        assertTrue(del2.toDeleteIds.isEmpty())
        assertTrue(db.keys.containsAll(listOf("s1", "i1")))
    }
}
