package com.xianying.beta.ui

import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.xianying.beta.data.db.OutputEntity
import com.xianying.beta.data.db.ProjectEntity
import com.xianying.beta.domain.model.EditDecisionList
import com.xianying.beta.domain.state.ProjectState
import com.xianying.beta.usecase.ExportOutcome
import com.xianying.beta.usecase.RetryOutcome
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 预览页：轮询项目状态机与当前修订；存在未渲染的新修订时提供「生成新版本（仅重渲改动镜头）」主入口，
 * 并展示当前修订的镜头字幕证据栏。
 */
@Composable
fun PreviewScreen(
    container: AppContainer,
    projectId: String,
    onEdit: (String) -> Unit,
    vm: PreviewViewModel = viewModel(),
) {
    val project = remember { mutableStateOf<ProjectEntity?>(null) }
    val output = remember { mutableStateOf<OutputEntity?>(null) }
    val latestOutputRevision = remember { mutableStateOf<Long?>(null) }
    val edl = remember { mutableStateOf<EditDecisionList?>(null) }
    val edlRevision = remember { mutableStateOf(0L) }
    val message = remember { mutableStateOf<String?>(null) }
    val exportBusy = remember { mutableStateOf(false) }
    val indexProgress = remember { mutableStateOf<Pair<Int, Int>?>(null) }
    val coroutineScope = rememberCoroutineScope()
    vm.projectId = projectId

    LaunchedEffect(projectId) {
        while (true) {
            var p = container.query.project(projectId)
            if (p != null && p.flowType == "INDEX" &&
                (p.state == ProjectState.INDEXING.name || p.state == ProjectState.SCANNING.name)
            ) {
                val sync = container.query.syncStatus()
                indexProgress.value = sync.indexed to sync.total
                if (container.retryTask.reconcileIndexRetry(projectId, sync.state, sync.reasonCode)) {
                    p = container.query.project(projectId)
                }
            } else {
                indexProgress.value = null
            }
            project.value = p
            val outputs = container.query.outputs(projectId)
            latestOutputRevision.value = outputs.maxOfOrNull { it.revision }
            output.value = outputs.maxByOrNull { it.createdAtMs }
            val rev = if (p != null && p.currentRevision > 0) p.currentRevision else container.query.latestRevision(projectId)
            if (rev != edlRevision.value || edl.value == null) {
                edlRevision.value = rev
                edl.value = if (rev > 0) container.query.edl(projectId, rev) else null
            }
            delay(1000)
        }
    }

    fun triggerExport() {
        exportBusy.value = true
        coroutineScope.launch {
            when (val outcome = container.export.export(projectId)) {
                is ExportOutcome.Scheduled -> message.value = "渲染已排队（修订 ${outcome.revision}）"
                is ExportOutcome.Rejected -> message.value = "无法导出：${outcome.reasonCode}"
            }
            exportBusy.value = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
    ) {
        Text("成片预览", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(8.dp))
        val p = project.value
        val pendingRevision = p != null && hasPendingRevision(p.currentRevision, latestOutputRevision.value)
        val stateLabel = when {
            p == null -> "加载项目…"
            p.state == ProjectState.PLANNING.name && pendingRevision && latestOutputRevision.value != null ->
                "脚本已修改（修订 ${p.currentRevision}），等待重新渲染（当前已导出修订 ${latestOutputRevision.value}）"
            p.state == ProjectState.PLANNING.name ->
                "脚本就绪（修订 ${p.currentRevision}），等待渲染"
            p.state == ProjectState.RENDERING.name ->
                "正在生成修订 ${p.currentRevision}…未变更镜头命中分段缓存会直接复用"
            p.state == ProjectState.EXPORTED.name && pendingRevision ->
                "脚本已更新至修订 ${p.currentRevision}，尚未生成新成片"
            p.state == ProjectState.EXPORTED.name -> "已导出并登记到系统相册（修订 ${p.currentRevision}）"
            p.state == ProjectState.FAILED.name ->
                if (p.flowType == "INDEX") "索引失败：${p.reasonCode ?: "UNKNOWN"}（可重试索引）" else "渲染失败：${p.reasonCode ?: "UNKNOWN"}"
            p.state == ProjectState.INDEXING.name || p.state == ProjectState.SCANNING.name ->
                "正在索引相册素材" + (indexProgress.value?.let { "（已索引 ${it.first}/${it.second}）" } ?: "…")
            else -> "当前状态：${p.state}"
        }
        Text(stateLabel, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(16.dp))

        when (p?.state) {
            ProjectState.PLANNING.name, ProjectState.SEARCHABLE.name -> {
                Button(
                    onClick = { triggerExport() },
                    enabled = !exportBusy.value,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(renderButtonLabel(p.currentRevision, latestOutputRevision.value)) }
                // 修改脚本后若已有旧成片，明确提示当前播放的是旧修订
                val oldOut = output.value
                if (oldOut != null && pendingRevision) {
                    Spacer(Modifier.height(12.dp))
                    OutputPlayer(uriOf(oldOut))
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "当前播放的是旧修订 ${oldOut.revision}，新修订 ${p.currentRevision} 尚未生成；点击上方按钮仅重渲改动镜头。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            ProjectState.RENDERING.name, ProjectState.INDEXING.name, ProjectState.SCANNING.name -> {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                val oldOut = output.value
                if (oldOut != null && oldOut.revision < p.currentRevision) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "正在生成修订 ${p.currentRevision}（当前已导出旧修订 ${oldOut.revision}）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            ProjectState.EXPORTED.name -> {
                // 防御性兜底：即使状态仍为 EXPORTED 但 currentRevision 已超前，也必须给出重渲入口
                if (pendingRevision) {
                    Button(
                        onClick = { triggerExport() },
                        enabled = !exportBusy.value,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(renderButtonLabel(p.currentRevision, latestOutputRevision.value)) }
                    Spacer(Modifier.height(12.dp))
                }
                val out = output.value
                if (out != null) {
                    OutputPlayer(uriOf(out))
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (pendingRevision) {
                            "当前播放的是旧修订 ${out.revision}，正在等待生成修订 ${p.currentRevision}"
                        } else {
                            "修订 ${out.revision} · ${"%.1f".format(out.sizeBytes / 1048576.0)} MB"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (pendingRevision) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text("正在读取成片登记…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            ProjectState.FAILED.name -> {
                Button(
                    onClick = {
                        coroutineScope.launch {
                            when (val outcome = container.retryTask.retry(projectId)) {
                                is RetryOutcome.Scheduled -> message.value = "已重新调度：${outcome.action}"
                                is RetryOutcome.Rejected -> message.value = "无法重试：${outcome.reasonCode}"
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("重试") }
            }
        }

        Spacer(Modifier.height(16.dp))
        HorizontalDivider()
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text(
                "字幕证据（修订 ${edl.value?.revision ?: edlRevision.value}）",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { vm.captionEvidenceExpanded = !vm.captionEvidenceExpanded }) {
                Text(if (vm.captionEvidenceExpanded) "收起" else "展开")
            }
        }
        if (vm.captionEvidenceExpanded) {
            val captionRows = shotCaptionEvidenceRows(edl.value)
            if (captionRows.isEmpty()) {
                Text(
                    "当前修订暂无镜头字幕信息",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                captionRows.forEach { row ->
                    Text(row.displayLine, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(4.dp))
                }
            }
        }
        HorizontalDivider()
        Spacer(Modifier.height(12.dp))
        message.value?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(8.dp))
        }
        if (p?.state == ProjectState.EXPORTED.name || p?.state == ProjectState.FAILED.name ||
            p?.state == ProjectState.PLANNING.name
        ) {
            OutlinedButton(onClick = { onEdit(projectId) }, modifier = Modifier.fillMaxWidth()) {
                Text("重新编辑脚本")
            }
        }
        TextButton(onClick = { onEdit(projectId) }) { Text("返回编辑") }
    }
}

private fun uriOf(out: OutputEntity): String =
    out.mediaStoreUri ?: Uri.fromFile(File(out.filePath)).toString()

@OptIn(UnstableApi::class)
@Composable
private fun OutputPlayer(uri: String) {
    val context = LocalContext.current
    val player = remember(uri) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(uri))
            playWhenReady = true
            prepare()
        }
    }
    DisposableEffect(uri) { onDispose { player.release() } }
    AndroidView(
        factory = { ctx -> PlayerView(ctx).apply { this.player = player } },
        modifier = Modifier.fillMaxWidth().height(360.dp),
    )
}
