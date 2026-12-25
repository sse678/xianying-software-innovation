package com.xianying.beta.usecase

import com.xianying.beta.data.db.AccessScope
import com.xianying.beta.data.db.SyncStateDao
import com.xianying.beta.data.db.SyncStateEntity
import com.xianying.beta.domain.caption.CaptionService
import com.xianying.beta.domain.model.Caption
import com.xianying.beta.domain.model.CaptionEvidence
import com.xianying.beta.domain.model.EvidenceSourceType
import com.xianying.beta.domain.model.EvidenceStatus
import com.xianying.beta.domain.model.MediaAsset
import java.time.Instant
import java.time.ZoneOffset

/**
 * 用例层是 UI 唯一入口。WorkManager 调度经 TaskScheduler 抽象，
 * 文本向量经 TextEmbedder 抽象（适配层绑定 g0 ONNX 实现），用例层可在 JVM 单测。
 */
interface TaskScheduler {
    fun scheduleSync(accessScope: String, includeVideo: Boolean)
    fun scheduleRender(projectId: String, revision: Long)
}

fun interface TextEmbedder {
    suspend fun embed(text: String): FloatArray
}

/** 字幕事实仅来自本地元数据（拍摄年月），CONFIRMED 后才可入片。 */
internal fun dateCaption(asset: MediaAsset): Caption? {
    val date = Instant.ofEpochMilli(asset.dateMs).atZone(ZoneOffset.UTC).toLocalDate()
    val fact = CaptionEvidence(
        sourceType = EvidenceSourceType.LOCAL_METADATA,
        sourceId = asset.id,
        factText = "${date.year}年${date.monthValue}月",
        status = EvidenceStatus.CONFIRMED,
    )
    return CaptionService().buildCaption(listOf(fact))
}

class StartScanUseCase(
    private val syncDao: SyncStateDao,
    private val scheduler: TaskScheduler,
) {
    suspend fun start(accessScope: AccessScope, includeVideo: Boolean) {
        if (syncDao.get() == null) {
            syncDao.upsert(
                SyncStateEntity(
                    id = 0,
                    desiredGeneration = 0,
                    completedGeneration = 0,
                    lastScanModifiedMs = 0,
                    lastFullReconcileMs = 0,
                    scanRunId = null,
                    lastMediaStoreId = 0,
                    state = "PENDING",
                    reasonCode = null,
                ),
            )
        }
        syncDao.bumpDesiredGeneration()
        scheduler.scheduleSync(accessScope.name, includeVideo)
    }
}
