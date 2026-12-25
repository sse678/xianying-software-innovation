package com.xianying.beta.data.index

import android.content.Context
import android.net.Uri
import com.xianying.beta.data.db.AssetDao
import com.xianying.beta.data.db.AssetEntity
import com.xianying.beta.data.db.EmbeddingDao
import com.xianying.beta.data.db.toEntity
import com.xianying.beta.domain.model.EmbeddingRecord
import com.xianying.g0.model.EmbeddingProvider
import com.xianying.g0.render.BitmapSubtitleRenderer
import java.io.FileNotFoundException

object IndexVersions {
    const val MODEL_VERSION = "mobileclip-s0-image-fp32"
    const val PREPROCESS_VERSION = "center-crop-256-v1"
    const val CHECKPOINT_BATCH = 10
}

data class EncodeReport(val encoded: Int, val failed: Int, val skippedVideo: Int)

/**
 * 编码 PENDING 素材：照片走 EmbeddingProvider（g0 ONNX 实现），每 10 张为一个
 * 持久化检查点；视频在 G0-06 启用前只登记不建向量（检索层自动排除缺向量素材）。
 * 单张失败标记 FAILED 并继续，不破坏已完成缓存。
 */
class AssetEncoder(
    private val context: Context,
    private val provider: EmbeddingProvider,
    private val assetDao: AssetDao,
    private val embeddingDao: EmbeddingDao,
) {

    suspend fun encodePending(): EncodeReport {
        val pending = assetDao.byIndexState("PENDING")
        var encoded = 0
        var failed = 0
        var skippedVideo = 0
        var batch = mutableListOf<AssetEntity>()
        for (asset in pending) {
            val updated = try {
                if (asset.type == "VIDEO") {
                    skippedVideo++
                    asset.copy(indexState = "INDEXED")
                } else {
                    encodePhoto(asset)
                    encoded++
                    asset.copy(indexState = "INDEXED")
                }
            } catch (missing: FileNotFoundException) {
                failed++
                asset.copy(indexState = "FAILED")
            } catch (decode: IllegalArgumentException) {
                failed++
                asset.copy(indexState = "FAILED")
            } catch (decode: IllegalStateException) {
                failed++
                asset.copy(indexState = "FAILED")
            }
            batch.add(updated)
            if (batch.size >= IndexVersions.CHECKPOINT_BATCH) {
                assetDao.upsert(batch)
                batch = mutableListOf()
            }
        }
        if (batch.isNotEmpty()) assetDao.upsert(batch)
        return EncodeReport(encoded, failed, skippedVideo)
    }

    private suspend fun encodePhoto(asset: AssetEntity) {
        val existing = embeddingDao.find(
            asset.fingerprint,
            IndexVersions.MODEL_VERSION,
            IndexVersions.PREPROCESS_VERSION,
        )
        if (existing != null) return
        val bitmap = BitmapSubtitleRenderer.decodePhoto(context, Uri.parse(asset.sourceUri))
        val vector = try {
            provider.embedImage(bitmap)
        } finally {
            bitmap.recycle()
        }
        val record = EmbeddingRecord(
            asset.fingerprint,
            IndexVersions.MODEL_VERSION,
            IndexVersions.PREPROCESS_VERSION,
            vector,
        )
        embeddingDao.insertIgnore(listOf(record.toEntity()))
    }
}
