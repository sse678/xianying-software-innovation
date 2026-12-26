package com.xianying.beta.data.export

import com.xianying.beta.data.db.OutputEntity
import com.xianying.beta.data.db.SegmentEntity

/**
 * Pure decisions for export integrity, output idempotency and segment DONE persistence.
 * Kept free of Android framework types so it can be verified in local JVM tests.
 */
object ExportIntegrityPolicy {

    const val EXPORT_PUBLISH_FAILED = "EXPORT_PUBLISH_FAILED"
    const val EXPORT_READBACK_MISMATCH = "EXPORT_READBACK_MISMATCH"

    fun isPublishSuccessful(updatedRows: Int): Boolean = updatedRows == 1

    fun isReadBackMatching(
        expectedSizeBytes: Long,
        expectedSha256: String,
        actualSizeBytes: Long,
        actualSha256: String,
    ): Boolean =
        expectedSizeBytes > 0 &&
            actualSizeBytes == expectedSizeBytes &&
            actualSha256.equals(expectedSha256, ignoreCase = true)

    fun canReuseOutput(
        existing: OutputEntity?,
        projectId: String,
        revision: Long,
        fileExists: Boolean,
        actualSizeBytes: Long,
    ): Boolean =
        existing != null &&
            existing.projectId == projectId &&
            existing.revision == revision &&
            !existing.mediaStoreUri.isNullOrBlank() &&
            fileExists &&
            existing.sizeBytes > 0L &&
            existing.sizeBytes == actualSizeBytes

    fun segmentsToPersist(
        renderedSegments: List<SegmentEntity>,
        filmCompleted: Boolean,
        usedCompositionFallback: Boolean,
    ): List<SegmentEntity> =
        if (filmCompleted && !usedCompositionFallback) renderedSegments.toList() else emptyList()
}
