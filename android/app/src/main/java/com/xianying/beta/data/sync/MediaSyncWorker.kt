package com.xianying.beta.data.sync

import android.content.Context
import android.database.sqlite.SQLiteFullException
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.xianying.beta.data.db.AccessScope
import com.xianying.beta.data.db.AssetEntity
import com.xianying.beta.data.db.SyncStateEntity
import com.xianying.beta.data.db.XianyingDatabase
import com.xianying.beta.data.db.buildEventClusters
import com.xianying.beta.data.db.toEmbeddingRecord
import com.xianying.beta.data.db.toEntity
import com.xianying.beta.data.db.toMediaAsset
import com.xianying.beta.data.db.toRefs
import com.xianying.beta.data.index.AssetEncoder
import com.xianying.beta.data.index.IndexVersions
import com.xianying.beta.data.scan.CoordinatorPolicy
import com.xianying.beta.data.scan.MediaStoreScanner
import com.xianying.beta.data.scan.ScanQueryBuilder
import com.xianying.beta.data.scan.ScanReconciler
import com.xianying.beta.data.scan.ScanWindow
import com.xianying.beta.data.task.FailureAction
import com.xianying.beta.data.task.FailureKind
import com.xianying.beta.data.task.TaskFailurePolicy
import com.xianying.beta.domain.event.EventBuilder
import com.xianying.g0.model.OnnxMobileClipProvider
import java.io.FileNotFoundException

/**
 * 唯一扫描协调器 media-sync-coordinator：新素材只 bump desiredGeneration，
 * 完成当前轮后比较代次决定是否继续。分页断点、编码检查点、事件提交均持久化，
 * 进程被杀后仅根据数据库断点恢复（BFD 8.4）。
 */
class MediaSyncWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val db = XianyingDatabase.getInstance(applicationContext)
        val syncDao = db.syncStateDao()
        if (syncDao.get() == null) {
            syncDao.upsert(
                SyncStateEntity(
                    desiredGeneration = 1,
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
        val scope = AccessScope.valueOf(inputData.getString(KEY_ACCESS_SCOPE) ?: AccessScope.FULL.name)
        val includeVideo = inputData.getBoolean(KEY_INCLUDE_VIDEO, true)
        return try {
            while (true) {
                val state = syncDao.get()!!
                if (!CoordinatorPolicy.shouldContinue(state.desiredGeneration, state.completedGeneration)) break
                val targetGeneration = state.desiredGeneration
                runRound(db, state, scope, includeVideo)
                syncDao.setCompletedGeneration(targetGeneration)
            }
            Result.success()
        } catch (error: Exception) {
            val decision = TaskFailurePolicy.decide(classify(error), runAttemptCount + 1)
            syncDao.updateState("FAILED", decision.reasonCode)
            if (decision.action == FailureAction.RETRY) Result.retry() else Result.failure()
        }
    }

    private suspend fun runRound(
        db: XianyingDatabase,
        state: SyncStateEntity,
        scope: AccessScope,
        includeVideo: Boolean,
    ) {
        val syncDao = db.syncStateDao()
        val assetDao = db.assetDao()
        val now = System.currentTimeMillis()
        val fullReconcile = scope == AccessScope.FULL &&
            ScanWindow.needsFullReconcile(state.lastFullReconcileMs, now)
        // 窗口在轮内固定：lastScanModifiedMs 只在轮结束推进，恢复时窗口不缩小。
        val windowLowerBound = ScanWindow.lowerBound(state.lastScanModifiedMs)
        val runId = state.scanRunId ?: ("scan-" + now)
        var lastId = if (state.scanRunId != null) state.lastMediaStoreId else 0L
        syncDao.updateState("SCANNING", null)
        val scanner = MediaStoreScanner(applicationContext)
        val scanned = mutableListOf<AssetEntity>()
        val changed = mutableListOf<AssetEntity>()
        var maxModifiedMs = state.lastScanModifiedMs
        while (true) {
            val query = ScanQueryBuilder.build(lastId, windowLowerBound, fullReconcile, includeVideo)
            val page = scanner.scanPage(query, scope)
            if (page.assets.isEmpty()) break
            val result = ScanReconciler.reconcile(page.assets, assetDao.all(), fullReconcile = false)
            if (result.toUpsert.isNotEmpty()) {
                assetDao.upsert(result.toUpsert)
                changed.addAll(result.toUpsert)
            }
            scanned.addAll(page.assets)
            lastId = page.lastMediaStoreId
            maxModifiedMs = maxOf(maxModifiedMs, page.maxModifiedMs)
            syncDao.updateScanCheckpoint(state.lastScanModifiedMs, lastId, runId)
            if (page.assets.size < query.pageSize) break
        }
        if (fullReconcile) {
            val final = ScanReconciler.reconcile(scanned, assetDao.all(), fullReconcile = true)
            if (final.toDeleteIds.isNotEmpty()) assetDao.deleteByIds(final.toDeleteIds)
            syncDao.updateFullReconcile(now)
        }
        syncDao.updateState("INDEXING", null)
        val provider = OnnxMobileClipProvider.fromAssets(applicationContext)
        try {
            AssetEncoder(applicationContext, provider, assetDao, db.embeddingDao()).encodePending()
        } finally {
            provider.close()
        }
        val hasUnassigned = assetDao.all().any { it.indexState == "INDEXED" && it.eventId == null }
        if (changed.isNotEmpty() || fullReconcile || hasUnassigned) rebuildEvents(db, changed)
        syncDao.updateScanCheckpoint(maxModifiedMs, 0, null)
        syncDao.updateState("SEARCHABLE", null)
    }

    private suspend fun rebuildEvents(db: XianyingDatabase, changed: List<AssetEntity>) {
        val assetDao = db.assetDao()
        val eventDao = db.eventDao()
        val allAssets = assetDao.all().filter { it.indexState == "INDEXED" }.map { it.toMediaAsset() }
        if (allAssets.isEmpty()) return
        val embeddings = db.embeddingDao()
            .byVersion(IndexVersions.MODEL_VERSION, IndexVersions.PREPROCESS_VERSION)
            .associateBy { it.assetFingerprint }
        val vectors = allAssets.mapNotNull { asset ->
            embeddings[asset.fingerprint]?.let { asset.id to it.toEmbeddingRecord().vector }
        }.toMap()
        val existing = buildEventClusters(eventDao.allEvents(), eventDao.allRefs())
        val builder = EventBuilder()
        val clusters = if (existing.isEmpty() || changed.isEmpty()) {
            builder.build(allAssets, vectors)
        } else {
            var current = existing
            for (date in changed.map { it.dateMs }.distinct().sorted()) {
                current = builder.rebuildNeighborhood(current, allAssets, vectors, date)
            }
            current
        }
        // 全量替换（单事务）：rebuildNeighborhood 已保留受影响窗口外的事件。
        eventDao.rebuild(
            clusters.map { it.toEntity() },
            clusters.flatMap { it.toRefs() },
            existing.map { it.id },
        )
        val covered = clusters.flatMap { it.assetIds }.toSet()
        for (cluster in clusters) assetDao.assignEvent(cluster.assetIds, cluster.id)
        val uncovered = allAssets.map { it.id }.filter { it !in covered }
        if (uncovered.isNotEmpty()) assetDao.assignEvent(uncovered, null)
    }

    private fun classify(error: Exception): FailureKind = when (error) {
        is SecurityException -> FailureKind.PERMISSION
        is FileNotFoundException -> FailureKind.ASSET_MISSING
        is SQLiteFullException -> FailureKind.STORAGE_FULL
        else -> FailureKind.INTERNAL
    }

    companion object {
        const val UNIQUE_NAME = "media-sync-coordinator"
        const val KEY_ACCESS_SCOPE = "accessScope"
        const val KEY_INCLUDE_VIDEO = "includeVideo"

        fun enqueue(context: Context, accessScope: AccessScope, includeVideo: Boolean) {
            val request = OneTimeWorkRequestBuilder<MediaSyncWorker>()
                .setInputData(
                    workDataOf(
                        KEY_ACCESS_SCOPE to accessScope.name,
                        KEY_INCLUDE_VIDEO to includeVideo,
                    ),
                )
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(UNIQUE_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }
    }
}
