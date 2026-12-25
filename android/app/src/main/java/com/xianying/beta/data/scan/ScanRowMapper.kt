package com.xianying.beta.data.scan

import com.xianying.beta.data.db.AccessScope
import com.xianying.beta.data.db.AssetEntity

/** 纯行映射：MediaStore 列值 -> AssetEntity，与 Cursor 读取解耦以便 JVM 单测。 */
object ScanRowMapper {

    private const val MEDIA_TYPE_IMAGE = 1
    private const val MEDIA_TYPE_VIDEO = 3

    fun map(
        mediaStoreId: Long,
        mediaType: Int,
        dateModifiedSec: Long,
        sizeBytes: Long,
        dateTakenMs: Long,
        width: Int,
        height: Int,
        durationMs: Long,
        latitude: Double?,
        longitude: Double?,
        accessScope: AccessScope,
    ): AssetEntity {
        require(mediaType == MEDIA_TYPE_IMAGE || mediaType == MEDIA_TYPE_VIDEO) { "unsupported media type" }
        val isVideo = mediaType == MEDIA_TYPE_VIDEO
        val collection = if (isVideo) "video" else "images"
        val sourceUri = "content://media/external/$collection/media/$mediaStoreId"
        val dateModifiedMs = dateModifiedSec * 1000
        return AssetEntity(
            id = "ms-$mediaStoreId",
            sourceUri = sourceUri,
            dateModified = dateModifiedMs,
            sizeBytes = sizeBytes,
            type = if (isVideo) "VIDEO" else "PHOTO",
            dateMs = if (dateTakenMs > 0) dateTakenMs else dateModifiedMs,
            latitude = latitude,
            longitude = longitude,
            qualityScore = QualityScorer.score(width, height),
            durationMs = durationMs,
            width = width,
            height = height,
            fingerprint = ScanReconciler.fingerprint(sourceUri, dateModifiedMs, sizeBytes),
            eventId = null,
            indexState = "PENDING",
            accessScope = accessScope.name,
        )
    }
}
