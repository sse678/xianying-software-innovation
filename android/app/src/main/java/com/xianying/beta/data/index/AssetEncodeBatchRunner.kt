package com.xianying.beta.data.index

import com.xianying.beta.data.db.AssetEntity
import com.xianying.beta.data.task.FailureKind
import com.xianying.beta.data.task.TaskFailurePolicy
import java.io.FileNotFoundException
import kotlin.coroutines.cancellation.CancellationException

/** 单资产处理结果（纯 Kotlin，便于离线核对持久化前后的状态）。 */
internal data class AssetEncodeOutcome(
    val assetId: String,
    val indexState: String,
    val skippedVideo: Boolean,
    val failureReasonCode: String?,
)

internal data class BatchEncodeResult(
    val report: EncodeReport,
    val outcomes: List<AssetEncodeOutcome>,
)

internal object AssetEncodeReasons {
    const val DECODE_FAILED = "DECODE_FAILED"

    val PERMISSION_REVOKED: String
        get() = TaskFailurePolicy.decide(FailureKind.PERMISSION, 1).reasonCode
    val ASSET_MISSING: String
        get() = TaskFailurePolicy.decide(FailureKind.ASSET_MISSING, 1).reasonCode
    val STORAGE_FULL: String
        get() = TaskFailurePolicy.decide(FailureKind.STORAGE_FULL, 1).reasonCode
    val ENCODER_FAILED: String
        get() = TaskFailurePolicy.decide(FailureKind.ENCODER, 1).reasonCode
    val INTERNAL_ERROR: String
        get() = TaskFailurePolicy.decide(FailureKind.INTERNAL, 1).reasonCode
}

private fun Throwable.causeChain(): Sequence<Throwable> =
    generateSequence(this) { current -> current.cause.takeIf { it !== current } }

private fun Throwable.isSqliteFull(): Boolean =
    javaClass.simpleName == "SQLiteFullException" ||
        message?.contains("SQLITE_FULL", ignoreCase = true) == true

private fun Throwable.isOrtException(): Boolean =
    javaClass.simpleName == "OrtException" || javaClass.name == "ai.onnxruntime.OrtException"

/**
 * 单资产失败原因码映射：权限、缺文件、空间不足复用 TaskFailurePolicy 的脱敏常量；
 * 所有 reasonCode 只含 [A-Z0-9_]，不含路径或异常消息。
 */
internal fun classifyAssetEncodeFailure(error: Exception): String {
    val chain = error.causeChain().toList()
    return when {
        chain.any { it is SecurityException } -> AssetEncodeReasons.PERMISSION_REVOKED
        chain.any { it.isSqliteFull() } -> AssetEncodeReasons.STORAGE_FULL
        chain.any { it is FileNotFoundException } -> AssetEncodeReasons.ASSET_MISSING
        chain.any { it.isOrtException() } -> AssetEncodeReasons.ENCODER_FAILED
        error is IllegalArgumentException || error is IllegalStateException ->
            AssetEncodeReasons.DECODE_FAILED
        else -> AssetEncodeReasons.INTERNAL_ERROR
    }
}

/**
 * Worker 级异常分类（纯函数）：供 MediaSyncWorker 将 AssetEncoder / 扫描 / 落库异常
 * 映射为 FailureKind，再交由 TaskFailurePolicy 决定 RETRY/FAIL 与脱敏 reasonCode。
 */
internal fun classifyWorkerFailure(error: Throwable): FailureKind {
    val chain = error.causeChain().toList()
    return when {
        chain.any { it is SecurityException } -> FailureKind.PERMISSION
        chain.any { it.isSqliteFull() } -> FailureKind.STORAGE_FULL
        chain.any { it is FileNotFoundException } -> FailureKind.ASSET_MISSING
        chain.any { it.isOrtException() } -> FailureKind.ENCODER
        else -> FailureKind.INTERNAL
    }
}

/**
 * 幂等查重：相同 fingerprint + 模型版本 + 预处理版本已有向量时跳过编码。
 * 返回 true 表示命中已有向量（跳过推理），false 表示执行了编码入库。
 */
internal suspend fun encodeIfMissing(
    fingerprint: String,
    hasEmbedding: suspend (String) -> Boolean,
    embedAndStore: suspend () -> Unit,
): Boolean {
    if (hasEmbedding(fingerprint)) return true
    embedAndStore()
    return false
}

/**
 * 纯 Kotlin 批量编码状态机（不依赖 Context / DAO / ONNX）：
 * - 视频跳过并标 INDEXED，不调用 encodeOne；
 * - 单张失败捕获 Exception（CancellationException 与 Error 直接向上抛出），
 *   标记 FAILED 并记录脱敏 failureReasonCode，不阻塞后续素材；
 * - 每 checkpointSize 条调用一次 persistBatch，循环结束后强制 flush 剩余批次；
 * - persistBatch 异常（如 SQLiteFullException）不在单张 catch 内吞掉：
 *   已提交批次保持落库，当前未提交批次在 DB 中仍为 PENDING（幂等可重试），异常原样上抛。
 */
internal class AssetEncodeBatchRunner(
    private val checkpointSize: Int = IndexVersions.CHECKPOINT_BATCH,
) {
    suspend fun run(
        pending: List<AssetEntity>,
        encodeOne: suspend (AssetEntity) -> Unit,
        persistBatch: suspend (List<AssetEntity>) -> Unit,
    ): BatchEncodeResult {
        require(checkpointSize > 0) { "checkpointSize must be positive" }
        var encoded = 0
        var failed = 0
        var skippedVideo = 0
        val failureReasons = linkedMapOf<String, Int>()
        val outcomes = ArrayList<AssetEncodeOutcome>(pending.size)
        var batch = ArrayList<AssetEntity>(checkpointSize)

        for (asset in pending) {
            val updated: AssetEntity = if (asset.type == "VIDEO") {
                skippedVideo++
                outcomes.add(AssetEncodeOutcome(asset.id, "INDEXED", skippedVideo = true, failureReasonCode = null))
                asset.copy(indexState = "INDEXED")
            } else {
                try {
                    encodeOne(asset)
                    encoded++
                    outcomes.add(AssetEncodeOutcome(asset.id, "INDEXED", skippedVideo = false, failureReasonCode = null))
                    asset.copy(indexState = "INDEXED")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failed++
                    val reason = classifyAssetEncodeFailure(error)
                    failureReasons[reason] = (failureReasons[reason] ?: 0) + 1
                    outcomes.add(AssetEncodeOutcome(asset.id, "FAILED", skippedVideo = false, failureReasonCode = reason))
                    asset.copy(indexState = "FAILED")
                }
            }
            batch.add(updated)
            if (batch.size >= checkpointSize) {
                persistBatch(batch)
                batch = ArrayList(checkpointSize)
            }
        }
        if (batch.isNotEmpty()) persistBatch(batch)
        return BatchEncodeResult(
            report = EncodeReport(encoded, failed, skippedVideo, failureReasons),
            outcomes = outcomes,
        )
    }
}
