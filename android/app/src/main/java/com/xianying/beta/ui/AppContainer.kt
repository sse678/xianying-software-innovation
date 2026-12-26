package com.xianying.beta.ui

import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.xianying.beta.data.db.AccessScope
import com.xianying.beta.data.db.XianyingDatabase
import com.xianying.beta.data.render.RenderWorker
import com.xianying.beta.data.sync.MediaSyncWorker
import com.xianying.beta.usecase.CreatePlanUseCase
import com.xianying.beta.usecase.EditPlanUseCase
import com.xianying.beta.usecase.ExportUseCase
import com.xianying.beta.usecase.ImportAssetsUseCase
import com.xianying.beta.usecase.QueryUseCase
import com.xianying.beta.usecase.RetryTaskUseCase
import com.xianying.beta.usecase.StartScanUseCase
import com.xianying.beta.usecase.TaskScheduler
import com.xianying.beta.usecase.TextEmbedder
import com.xianying.g0.model.OnnxMobileClipProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class XianyingApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}

/**
 * 依赖容器：UI 只依赖用例层。模型加载懒初始化，
 * 文本向量在 IO 线程执行，WorkManager 调度经 TaskScheduler 适配。
 */
class AppContainer(private val context: Context) {
    private val db = XianyingDatabase.getInstance(context)

    private val scheduler = object : TaskScheduler {
        override fun scheduleSync(accessScope: String, includeVideo: Boolean) {
            MediaSyncWorker.enqueue(context, AccessScope.valueOf(accessScope), includeVideo)
        }

        override fun scheduleRender(projectId: String, revision: Long) {
            RenderWorker.enqueue(context, projectId, revision)
        }
    }

    private val provider by lazy { OnnxMobileClipProvider.fromAssets(context) }

    private val embedder = TextEmbedder { text ->
        withContext(Dispatchers.IO) { provider.embedText(text) }
    }

    val startScan = StartScanUseCase(db.syncStateDao(), scheduler)
    val createPlan = CreatePlanUseCase(
        db.assetDao(), db.embeddingDao(), db.eventDao(),
        db.projectDao(), db.edlDao(), db.segmentDao(), embedder,
    )
    val editPlan = EditPlanUseCase(db.assetDao(), db.projectDao(), db.edlDao(), db.segmentDao())
    val retryTask = RetryTaskUseCase(
        db.projectDao(), startScan, scheduler,
        accessScopeProvider = { currentScanScope(context) },
    )
    val export = ExportUseCase(db.projectDao(), db.edlDao(), db.segmentDao(), scheduler)
    val query = QueryUseCase(
        db.assetDao(), db.eventDao(), db.projectDao(),
        db.edlDao(), db.outputDao(), db.syncStateDao(),
    )
    val importAssets = ImportAssetsUseCase(context, db.assetDao(), startScan)
}

/** 按当前系统实时授权推导扫描范围；无授权返回 null（与 ScanScreen 一致：非 FULL 仅扫图片）。 */
private fun currentScanScope(context: Context): Pair<AccessScope, Boolean>? {
    fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    val grants = mapOf(
        "android.permission.READ_EXTERNAL_STORAGE" to granted("android.permission.READ_EXTERNAL_STORAGE"),
        "android.permission.READ_MEDIA_IMAGES" to granted("android.permission.READ_MEDIA_IMAGES"),
        "android.permission.READ_MEDIA_VIDEO" to granted("android.permission.READ_MEDIA_VIDEO"),
        "android.permission.READ_MEDIA_VISUAL_USER_SELECTED" to
            granted("android.permission.READ_MEDIA_VISUAL_USER_SELECTED"),
    )
    val scope = scopeFromGrants(grants) ?: return null
    return scope to (scope == AccessScope.FULL)
}
