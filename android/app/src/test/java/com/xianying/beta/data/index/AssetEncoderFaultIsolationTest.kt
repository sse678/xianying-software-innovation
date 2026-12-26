package com.xianying.beta.data.index

import com.xianying.beta.data.db.AssetEntity
import com.xianying.beta.data.task.FailureAction
import com.xianying.beta.data.task.FailureKind
import com.xianying.beta.data.task.TaskFailurePolicy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.coroutines.cancellation.CancellationException

class AssetEncoderFaultIsolationTest {

    private class OrtException(message: String) : RuntimeException(message)

    private fun entity(id: String, type: String = "PHOTO", fingerprint: String = "fp-$id") = AssetEntity(
        id = id,
        sourceUri = "content://media/external/images/media/$id",
        dateModified = 1000L,
        sizeBytes = 2048L,
        type = type,
        dateMs = 1000L,
        latitude = null,
        longitude = null,
        qualityScore = 0.8f,
        durationMs = 0L,
        width = 4000,
        height = 3000,
        fingerprint = fingerprint,
        eventId = null,
        indexState = "PENDING",
        accessScope = "FULL",
    )

    private suspend fun expectFailure(block: suspend () -> Unit): Throwable {
        var failure: Throwable? = null
        try {
            block()
        } catch (t: Throwable) {
            failure = t
        }
        if (failure == null) fail("Expected failure to propagate")
        return failure!!
    }

    @Test
    fun runtimeExceptionOnSecondAssetMarksOnlyItFailedAndContinues() = runTest {
        val pending = (1..6).map { entity("a$it") }
        val persisted = mutableListOf<AssetEntity>()
        val batchCalls = mutableListOf<List<AssetEntity>>()

        val result = AssetEncodeBatchRunner().run(
            pending = pending,
            encodeOne = { asset ->
                if (asset.id == "a2") throw RuntimeException("onnx session failed")
            },
            persistBatch = { batch ->
                batchCalls.add(batch)
                persisted.addAll(batch)
            },
        )

        assertEquals(5, result.report.encoded)
        assertEquals(1, result.report.failed)
        assertEquals(0, result.report.skippedVideo)
        assertEquals(mapOf(AssetEncodeReasons.INTERNAL_ERROR to 1), result.report.failureReasons)
        assertEquals("INDEXED", result.outcomes.first { it.assetId == "a1" }.indexState)
        assertEquals("FAILED", result.outcomes.first { it.assetId == "a2" }.indexState)
        for (id in listOf("a3", "a4", "a5", "a6")) {
            assertEquals("INDEXED", result.outcomes.first { it.assetId == id }.indexState)
        }
        // 不足 10 条的尾批在循环结束后全部落库（含 FAILED 状态）。
        assertEquals(1, batchCalls.size)
        assertEquals(6, batchCalls[0].size)
        assertEquals("FAILED", persisted.first { it.id == "a2" }.indexState)
    }

    @Test
    fun securityExceptionMarksPermissionReasonAndContinues() = runTest {
        val pending = (1..4).map { entity("p$it") }
        val result = AssetEncodeBatchRunner().run(
            pending = pending,
            encodeOne = { asset ->
                when (asset.id) {
                    "p1" -> throw SecurityException("Permission denial reading image")
                    "p3" -> throw IllegalStateException("wrapper", SecurityException("nested"))
                }
            },
            persistBatch = {},
        )
        assertEquals(2, result.report.encoded)
        assertEquals(2, result.report.failed)
        assertEquals(mapOf("PERMISSION_REVOKED" to 2), result.report.failureReasons)
        for (id in listOf("p1", "p3")) {
            val outcome = result.outcomes.first { it.assetId == id }
            assertEquals("FAILED", outcome.indexState)
            assertEquals("PERMISSION_REVOKED", outcome.failureReasonCode)
        }
        for (id in listOf("p2", "p4")) {
            assertEquals("INDEXED", result.outcomes.first { it.assetId == id }.indexState)
        }
    }

    @Test
    fun corruptedAssetsAcrossThreeCheckpointsPersistTenTenFiveAndMatchDb() = runTest {
        val pending = (0 until 25).map { entity("c$it") }
        val dbState = mutableMapOf<String, String>()
        val persistSizes = mutableListOf<Int>()
        val corruptErrors = listOf(
            java.io.FileNotFoundException("ENOENT: open failed"),
            IllegalArgumentException("corrupt jpeg header"),
            IllegalStateException("decoder closed unexpectedly"),
        )

        val result = AssetEncodeBatchRunner().run(
            pending = pending,
            encodeOne = { asset ->
                val index = asset.id.removePrefix("c").toInt()
                if (index % 2 == 1) throw corruptErrors[index % 3]
            },
            persistBatch = { batch ->
                persistSizes.add(batch.size)
                for (row in batch) dbState[row.id] = row.indexState
            },
        )

        assertEquals(listOf(10, 10, 5), persistSizes)
        assertEquals(25, dbState.size)
        // 0..24 中奇数下标共 12 条全部标 FAILED，其余 13 条 INDEXED。
        assertEquals(12, result.report.failed)
        assertEquals(13, result.report.encoded)
        assertEquals(12, result.report.failureReasons.values.sum())
        for (outcome in result.outcomes) {
            assertEquals(outcome.indexState, dbState[outcome.assetId])
        }
        assertTrue(dbState.values.contains("FAILED"))
        assertTrue(result.report.failureReasons.keys.contains(AssetEncodeReasons.ASSET_MISSING))
        assertTrue(result.report.failureReasons.keys.contains(AssetEncodeReasons.DECODE_FAILED))
    }

    @Test
    fun persistBatchStorageFullPropagatesOriginalExceptionWithoutSwallowing() = runTest {
        val pending = (1..25).map { entity("s$it") }
        val persistedIds = mutableListOf<String>()
        var calls = 0
        val sqliteFull = RuntimeException("SQLiteFullException: SQLITE_FULL (database or disk is full)")

        val thrown = expectFailure {
            AssetEncodeBatchRunner().run(
                pending = pending,
                encodeOne = {},
                persistBatch = { batch ->
                    calls++
                    if (calls == 2) throw sqliteFull
                    persistedIds.addAll(batch.map { it.id })
                },
            )
        }

        assertSame(sqliteFull, thrown)
        assertEquals(2, calls)
        // 第 1 个检查点 10 条已落库未丢失；第 2 批失败向上抛，未标记为成功报告。
        assertEquals((1..10).map { "s$it" }, persistedIds)
        assertEquals(FailureKind.STORAGE_FULL, classifyWorkerFailure(thrown))
        val decision = TaskFailurePolicy.decide(classifyWorkerFailure(thrown), attempt = 1)
        assertEquals(FailureAction.FAIL, decision.action)
        assertEquals("STORAGE_FULL", decision.reasonCode)
    }

    @Test
    fun cancellationExceptionFromEncodeOrPersistPropagatesWithoutBeingMarkedFailed() = runTest {
        val pending = (1..12).map { entity("x$it") }
        val cancel = CancellationException("worker stopped")
        var encodedAttempts = 0
        var persistCalls = 0

        val thrown = expectFailure {
            AssetEncodeBatchRunner().run(
                pending = pending,
                encodeOne = { asset ->
                    encodedAttempts++
                    if (asset.id == "x3") throw cancel
                },
                persistBatch = {
                    persistCalls++
                },
            )
        }
        assertSame(cancel, thrown)
        assertEquals(3, encodedAttempts) // x4..x12 未继续处理
        assertEquals(0, persistCalls) // 未落库批次仍为 DB 原 PENDING 状态，可幂等重试

        val persistCancel = CancellationException("db cancelled")
        val persistThrown = expectFailure {
            AssetEncodeBatchRunner().run(
                pending = pending.take(3),
                encodeOne = {},
                persistBatch = { throw persistCancel },
            )
        }
        assertSame(persistCancel, persistThrown)
    }

    @Test
    fun errorIsNotCaughtAsPerAssetFailure() = runTest {
        val fatal = AssertionError("fatal vm error")
        val thrown = expectFailure {
            AssetEncodeBatchRunner().run(
                pending = (1..3).map { entity("e$it") },
                encodeOne = { if (it.id == "e2") throw fatal },
                persistBatch = {},
            )
        }
        assertSame(fatal, thrown)
    }

    @Test
    fun videoSkippedAndSameFingerprintNotEncodedTwice() = runTest {
        val existingVectors = mutableSetOf<String>()
        val embeddedFingerprints = mutableListOf<String>()
        val pending = listOf(
            entity("v1", type = "VIDEO"),
            entity("f1", fingerprint = "same-fp"),
            entity("f2", fingerprint = "same-fp"),
            entity("v2", type = "VIDEO"),
            entity("f3", fingerprint = "unique-fp"),
        )
        var daoReads = 0

        val result = AssetEncodeBatchRunner().run(
            pending = pending,
            encodeOne = { asset ->
                encodeIfMissing(
                    fingerprint = asset.fingerprint,
                    hasEmbedding = { fp -> daoReads++; existingVectors.contains(fp) },
                    embedAndStore = {
                        embeddedFingerprints.add(asset.fingerprint)
                        existingVectors.add(asset.fingerprint)
                    },
                )
            },
            persistBatch = {},
        )

        assertEquals(2, result.report.skippedVideo)
        assertEquals(0, result.report.failed)
        assertEquals(listOf("same-fp", "unique-fp"), embeddedFingerprints) // 同指纹只编码一次
        assertEquals(3, daoReads) // 三个 PHOTO 都先查重
        assertEquals(2, result.outcomes.count { it.skippedVideo })
        assertTrue(result.outcomes.filter { it.skippedVideo }.all { it.indexState == "INDEXED" })
        // 原有三参数构造与字段保持兼容。
        val legacy = EncodeReport(3, 1, 2)
        assertEquals(3, legacy.encoded)
        assertEquals(emptyMap<String, Int>(), legacy.failureReasons)
    }

    @Test
    fun ortExceptionBySimpleNameMapsToEncoderFailureWithoutClassDependency() = runTest {
        val result = AssetEncodeBatchRunner().run(
            pending = listOf(entity("o1"), entity("o2")),
            encodeOne = { asset -> if (asset.id == "o1") throw OrtException("OrtSession run failed") },
            persistBatch = {},
        )
        assertEquals(1, result.report.failed)
        assertEquals(mapOf("ENCODER_FAILED" to 1), result.report.failureReasons)
        assertEquals(FailureKind.ENCODER, classifyWorkerFailure(OrtException("OrtSession run failed")))
        assertFalse(result.report.failureReasons.containsKey("INTERNAL_ERROR"))
    }
}
