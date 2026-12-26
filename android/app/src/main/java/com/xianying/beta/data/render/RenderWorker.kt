package com.xianying.beta.data.render

import android.content.Context
import android.database.sqlite.SQLiteFullException
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.ExportException
import com.xianying.beta.data.db.OutputEntity
import com.xianying.beta.data.db.SegmentEntity
import com.xianying.beta.data.db.XianyingDatabase
import com.xianying.beta.data.db.buildEdl
import com.xianying.beta.data.cache.SegmentCacheVerifier
import com.xianying.beta.data.export.ExportIntegrityPolicy
import com.xianying.beta.data.export.ExportRegistrar
import com.xianying.beta.data.task.FailureAction
import com.xianying.beta.data.task.FailureKind
import com.xianying.beta.data.task.TaskFailurePolicy
import com.xianying.beta.domain.state.FlowType
import com.xianying.beta.domain.state.ProjectState
import com.xianying.beta.domain.state.ProjectStateMachine
import com.xianying.beta.domain.state.TaskState
import com.xianying.beta.domain.state.TransitionResult
import com.xianying.g0.render.PhotoSegmentRenderer
import com.xianying.g0.render.SegmentConcatenator
import com.xianying.g0.render.SegmentSpec
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import kotlin.math.abs

/**
 * 唯一渲染任务 render-{projectId}-{revision}：手动触发，不要求网络。
 * 只根据数据库断点恢复：DONE+校验通过的分段复用，其余重渲；
 * 拼接失败由渲染引擎回退整片重渲；成片校验后原子登记相册。
 */
class RenderWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val projectId = inputData.getString(KEY_PROJECT_ID)
            ?: return Result.failure(workDataOf(KEY_REASON to "PROJECT_MISSING"))
        val revision = inputData.getLong(KEY_REVISION, -1)
        if (revision < 1) return Result.failure(workDataOf(KEY_REASON to "REVISION_MISSING"))
        val db = XianyingDatabase.getInstance(applicationContext)
        val projectDao = db.projectDao()
        val project = projectDao.byId(projectId)
            ?: return Result.failure(workDataOf(KEY_REASON to "PROJECT_MISSING"))
        val current = TaskState(
            ProjectState.valueOf(project.state),
            FlowType.valueOf(project.flowType),
            project.reasonCode,
        )
        val rendering = ProjectStateMachine.transition(current, ProjectState.RENDERING)
        if (rendering is TransitionResult.Rejected) {
            return Result.failure(workDataOf(KEY_REASON to rendering.code))
        }
        rendering as TransitionResult.Accepted
        projectDao.updateState(projectId, ProjectState.RENDERING.name, rendering.next.flowType.name, null)
        return try {
            val outcome = renderAndExport(db, projectId, revision)
            projectDao.updateState(projectId, ProjectState.EXPORTED.name, FlowType.RENDER.name, null)
            Result.success(
                workDataOf(
                    KEY_OUTPUT_URI to outcome.mediaStoreUri.toString(),
                    KEY_USED_FALLBACK to outcome.usedFallback,
                ),
            )
        } catch (error: Exception) {
            cleanupTempFiles()
            val decision = TaskFailurePolicy.decide(classify(error), runAttemptCount + 1)
            if (decision.action == FailureAction.RETRY) return Result.retry()
            val failed = ProjectStateMachine.transition(
                TaskState(ProjectState.RENDERING, FlowType.RENDER),
                ProjectState.FAILED,
                decision.reasonCode,
            )
            if (failed is TransitionResult.Accepted) {
                projectDao.updateState(projectId, ProjectState.FAILED.name, failed.next.flowType.name, decision.reasonCode)
            }
            Result.failure(workDataOf(KEY_REASON to decision.reasonCode))
        }
    }

    private data class Outcome(val mediaStoreUri: Uri, val usedFallback: Boolean)

    private suspend fun renderAndExport(db: XianyingDatabase, projectId: String, revision: Long): Outcome {
        val edlEntity = db.edlDao().edl(projectId, revision)
            ?: throw IllegalStateException("EDL_MISSING")
        val edl = buildEdl(
            edlEntity,
            db.edlDao().shots(projectId, revision),
            db.edlDao().evidence(projectId, revision),
        )
        val hash = sha256Text(projectId + "|" + revision)
        val finalFile = File(applicationContext.filesDir, "exports/" + hash + ".mp4")
        val existingOutput = db.outputDao().byHash(hash)
        if (ExportIntegrityPolicy.canReuseOutput(existingOutput, projectId, revision, finalFile.isFile, finalFile.length())) {
            return Outcome(Uri.parse(existingOutput!!.mediaStoreUri), usedFallback = false)
        }
        val refs = db.segmentDao().refs(projectId, revision)
        if (refs.isEmpty()) throw IllegalStateException("EDL_MISSING")
        val segments = db.segmentDao().byKeys(refs.map { it.cacheKey }).associateBy { it.cacheKey }
        val verifiedKeys = segments.values
            .filter { SegmentCacheVerifier.verify(File(it.filePath), it.sizeBytes, it.sha256) }
            .map { it.cacheKey }
            .toSet()
        val plan = RenderResumePlanner.plan(refs, segments, verifiedKeys)
        val shotsByOrder = edl.shots.associateBy { it.order }
        val assets = db.assetDao().byIds(edl.shots.map { it.assetId }).associateBy { it.id }
        val cacheDir = File(applicationContext.filesDir, "clips").apply { mkdirs() }
        val renderer = PhotoSegmentRenderer(applicationContext)
        val renderedSegments = mutableListOf<SegmentEntity>()
        for (ref in plan.toRender) {
            val shot = shotsByOrder[ref.orderIndex] ?: throw IllegalStateException("EDL_MISSING")
            val asset = assets[shot.assetId] ?: throw FileNotFoundException("asset")
            val request = PhotoSegmentRenderer.SegmentRequest(
                photoUri = Uri.parse(asset.sourceUri),
                durationMs = shot.durationMs,
                caption = shot.caption?.text,
                cacheKey = shot.cacheKey,
            )
            val temp = File(cacheDir, shot.cacheKey + ".tmp.mp4")
            renderer.renderSegment(request, temp)
            val size = temp.length()
            val sha = SegmentCacheVerifier.sha256(temp)
            val target = File(cacheDir, shot.cacheKey + ".mp4")
            if (!SegmentCacheVerifier.moveVerified(temp, target, size, sha)) {
                temp.delete()
                throw IllegalStateException("CACHE_VERIFY_FAILED")
            }
            renderedSegments.add(SegmentEntity(shot.cacheKey, target.absolutePath, size, sha, "DONE", System.currentTimeMillis()))
        }
        val requests = refs.sortedBy { it.orderIndex }.map { ref ->
            val shot = shotsByOrder[ref.orderIndex] ?: throw IllegalStateException("EDL_MISSING")
            val asset = assets[shot.assetId] ?: throw FileNotFoundException("asset")
            PhotoSegmentRenderer.SegmentRequest(Uri.parse(asset.sourceUri), shot.durationMs, shot.caption?.text, shot.cacheKey)
        }
        val filmTemp = File(cacheDir, "film-" + projectId + "-" + revision + ".tmp.mp4")
        val film = renderer.renderFilm(requests, cacheDir, filmTemp, verifiedKeys + plan.toRender.map { it.cacheKey })
        for (segment in ExportIntegrityPolicy.segmentsToPersist(renderedSegments, filmCompleted = true, usedCompositionFallback = film.usedCompositionFallback)) {
            db.segmentDao().upsert(segment)
        }
        verifyDuration(filmTemp, edl.shots.map { it.durationMs })
        finalFile.parentFile?.mkdirs()
        val filmSize = filmTemp.length()
        val filmSha = SegmentCacheVerifier.sha256(filmTemp)
        if (!SegmentCacheVerifier.moveVerified(filmTemp, finalFile, filmSize, filmSha)) {
            throw IllegalStateException("OUTPUT_VERIFY_FAILED")
        }
        val uri = ExportRegistrar.registerVerified(
            applicationContext,
            finalFile,
            "xianying-" + projectId + "-r" + revision + ".mp4",
        )
        db.outputDao().upsert(
            OutputEntity(
                projectRevisionHash = hash,
                projectId = projectId,
                revision = revision,
                filePath = finalFile.absolutePath,
                sizeBytes = finalFile.length(),
                sha256 = SegmentCacheVerifier.sha256(finalFile),
                mediaStoreUri = uri.toString(),
                createdAtMs = System.currentTimeMillis(),
            ),
        )
        return Outcome(uri, film.usedCompositionFallback)
    }

    private fun verifyDuration(file: File, shotDurationsMs: List<Long>) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            val actualMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                ?: throw IllegalStateException("OUTPUT_UNREADABLE")
            val totalFrames = shotDurationsMs.sumOf { Math.round(it * SegmentSpec.FPS / 1000.0) }
            val expectedMs = totalFrames * 1000L / SegmentSpec.FPS
            if (abs(actualMs - expectedMs) * 1000L > SegmentSpec.FRAME_TOLERANCE_US) {
                throw IllegalStateException("DURATION_MISMATCH")
            }
        } finally {
            retriever.release()
        }
    }

    private fun cleanupTempFiles() {
        val cacheDir = File(applicationContext.filesDir, "clips")
        cacheDir.listFiles { file -> file.name.endsWith(".tmp.mp4") }?.forEach { it.delete() }
    }

    @OptIn(UnstableApi::class)
    private fun classify(error: Exception): FailureKind = when (error) {
        is SecurityException -> FailureKind.PERMISSION
        is FileNotFoundException -> FailureKind.ASSET_MISSING
        is SQLiteFullException -> FailureKind.STORAGE_FULL
        is ExportException -> FailureKind.ENCODER
        else -> FailureKind.INTERNAL
    }

    private fun sha256Text(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    companion object {
        const val KEY_PROJECT_ID = "projectId"
        const val KEY_REVISION = "revision"
        const val KEY_REASON = "reasonCode"
        const val KEY_OUTPUT_URI = "outputUri"
        const val KEY_USED_FALLBACK = "usedFallback"

        fun uniqueName(projectId: String, revision: Long): String = "render-" + projectId + "-" + revision

        fun enqueue(context: Context, projectId: String, revision: Long) {
            val request = OneTimeWorkRequestBuilder<RenderWorker>()
                .setInputData(workDataOf(KEY_PROJECT_ID to projectId, KEY_REVISION to revision))
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(uniqueName(projectId, revision), ExistingWorkPolicy.KEEP, request)
        }
    }
}

