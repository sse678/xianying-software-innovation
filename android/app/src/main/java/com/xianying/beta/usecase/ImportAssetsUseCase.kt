package com.xianying.beta.usecase

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.xianying.beta.data.db.AccessScope
import com.xianying.beta.data.db.AssetDao
import com.xianying.beta.data.db.AssetEntity
import com.xianying.beta.data.scan.QualityScorer
import com.xianying.beta.data.scan.ScanReconciler
import java.security.MessageDigest

/**
 * 权限被拒后的选择器兜底：ACTION_OPEN_DOCUMENT 持久化 URI 授权，
 * 读取真实元数据登记为 IMPORTED 素材，再走统一扫描协调器编码建事件。
 * 全量核对只删除 FULL 资产，IMPORTED 不受影响。
 */
class ImportAssetsUseCase(
    private val context: Context,
    private val assetDao: AssetDao,
    private val startScan: StartScanUseCase,
) {

    suspend fun import(uris: List<Uri>): Int {
        var imported = 0
        for (uri in uris) {
            val entity = readAsset(uri) ?: continue
            assetDao.upsert(listOf(entity))
            imported++
        }
        if (imported > 0) startScan.start(AccessScope.IMPORTED, includeVideo = false)
        return imported
    }

    private fun readAsset(uri: Uri): AssetEntity? {
        val resolver = context.contentResolver
        val mime = resolver.getType(uri) ?: return null
        if (!mime.startsWith("image/")) return null
        var size = 0L
        var modifiedMs = 0L
        resolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
                val modifiedIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                if (modifiedIndex >= 0 && !cursor.isNull(modifiedIndex)) modifiedMs = cursor.getLong(modifiedIndex)
            }
        }
        if (modifiedMs <= 0) modifiedMs = System.currentTimeMillis()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val id = "imp-" + MessageDigest.getInstance("SHA-256")
            .digest(uri.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(16)
        return AssetEntity(
            id = id,
            sourceUri = uri.toString(),
            dateModified = modifiedMs,
            sizeBytes = size,
            type = "PHOTO",
            dateMs = modifiedMs,
            latitude = null,
            longitude = null,
            qualityScore = QualityScorer.score(bounds.outWidth, bounds.outHeight),
            durationMs = 0,
            width = bounds.outWidth,
            height = bounds.outHeight,
            fingerprint = ScanReconciler.fingerprint(uri.toString(), modifiedMs, size),
            eventId = null,
            indexState = "PENDING",
            accessScope = AccessScope.IMPORTED.name,
        )
    }
}
