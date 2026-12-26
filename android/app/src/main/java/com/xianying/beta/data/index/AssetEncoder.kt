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

object IndexVersions {
    const val MODEL_VERSION = "mobileclip-s0-image-fp32"
    const val PREPROCESS_VERSION = "center-crop-256-v1"
    const val CHECKPOINT_BATCH = 10
}

data class EncodeReport(
    val encoded: Int,
    val failed: Int,
    val skippedVideo: Int,
    val failureReasons: Map<String, Int> = emptyMap(),
)

/**
 * 编码 PENDING 素材：照片走 EmbeddingProvider（g0 ONNX 实现），每 10 张为一个
 * 持久化检查点；视频在 G0-06 启用前只登记不建向量（检索层自动排除缺向量素材）。
 * 单张失败（权限撤销、损坏素材、OrtException 及其他 RuntimeException）标记 FAILED
 * 并继续，不破坏已完成缓存；CancellationException/Error 与批次落库异常向上抛出。
 */
class AssetEncoder(
    private val context: Context,
    private val provider: EmbeddingProvider,
    private val assetDao: AssetDao,
    private val embeddingDao: EmbeddingDao,
) {

    suspend fun encodePending(): EncodeReport {
        val pending = assetDao.byIndexState("PENDING")
        return AssetEncodeBatchRunner().run(
            pending = pending,
            encodeOne = ::encodePhoto,
            persistBatch = { batch -> assetDao.upsert(batch) },
        ).report
    }

    private suspend fun encodePhoto(asset: AssetEntity) {
        encodeIfMissing(
            fingerprint = asset.fingerprint,
            hasEmbedding = { fingerprint ->
                embeddingDao.find(
                    fingerprint,
                    IndexVersions.MODEL_VERSION,
                    IndexVersions.PREPROCESS_VERSION,
                ) != null
            },
            embedAndStore = {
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
            },
        )
    }
}
