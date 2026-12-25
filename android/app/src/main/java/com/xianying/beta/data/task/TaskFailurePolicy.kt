package com.xianying.beta.data.task

enum class FailureKind { PERMISSION, ASSET_MISSING, STORAGE_FULL, ENCODER, INTERNAL }

enum class FailureAction { RETRY, FAIL }

data class FailureDecision(val action: FailureAction, val reasonCode: String)

/**
 * 重试与原因码判定（纯函数）。Worker 负责把平台异常映射为 FailureKind；
 * 原因码全部脱敏，不含路径、模型地址或私人文本。
 */
object TaskFailurePolicy {

    const val MAX_ATTEMPTS = 3

    fun decide(kind: FailureKind, attempt: Int): FailureDecision {
        require(attempt >= 1) { "attempt must be positive" }
        val reasonCode = when (kind) {
            FailureKind.PERMISSION -> "PERMISSION_REVOKED"
            FailureKind.ASSET_MISSING -> "ASSET_MISSING"
            FailureKind.STORAGE_FULL -> "STORAGE_FULL"
            FailureKind.ENCODER -> "ENCODER_FAILED"
            FailureKind.INTERNAL -> "INTERNAL_ERROR"
        }
        val retryable = kind == FailureKind.ENCODER || kind == FailureKind.INTERNAL
        return if (retryable && attempt < MAX_ATTEMPTS) {
            FailureDecision(FailureAction.RETRY, reasonCode)
        } else {
            FailureDecision(FailureAction.FAIL, reasonCode)
        }
    }
}
