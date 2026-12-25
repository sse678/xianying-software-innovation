package com.xianying.beta.ui

import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.xianying.beta.data.db.OutputEntity
import com.xianying.beta.data.db.ProjectEntity
import com.xianying.beta.domain.state.ProjectState
import com.xianying.beta.usecase.ExportOutcome
import com.xianying.beta.usecase.RetryOutcome
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 预览页：轮询项目状态机；EXPORTED 后播放真实成片文件，失败可重试。 */
@Composable
fun PreviewScreen(container: AppContainer, projectId: String, onEdit: (String) -> Unit) {
    val project = remember { mutableStateOf<ProjectEntity?>(null) }
    val output = remember { mutableStateOf<OutputEntity?>(null) }
    val message = remember { mutableStateOf<String?>(null) }
    val coroutineScope = rememberCoroutineScope()

    LaunchedEffect(projectId) {
        while (true) {
            val p = container.query.project(projectId)
            project.value = p
            if (p?.state == ProjectState.EXPORTED.name) {
                output.value = container.query.outputs(projectId).maxByOrNull { it.createdAtMs }
            }
            delay(1000)
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(24.dp)) {
        Text("成片预览", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(8.dp))
        val p = project.value
        val stateLabel = when (p?.state) {
            ProjectState.PLANNING.name -> "脚本就绪（修订 ${p.currentRevision}），等待渲染"
            ProjectState.RENDERING.name -> "正在渲染…未变更镜头命中分段缓存会直接复用"
            ProjectState.EXPORTED.name -> "已导出并登记到系统相册"
            ProjectState.FAILED.name -> "渲染失败：${p.reasonCode ?: "UNKNOWN"}"
            null -> "加载项目…"
            else -> "当前状态：${p.state}"
        }
        Text(stateLabel, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(16.dp))
        when (p?.state) {
            ProjectState.PLANNING.name, ProjectState.SEARCHABLE.name -> {
                Button(
                    onClick = {
                        coroutineScope.launch {
                            when (val outcome = container.export.export(projectId)) {
                                is ExportOutcome.Scheduled -> message.value = "渲染已排队（修订 ${outcome.revision}）"
                                is ExportOutcome.Rejected -> message.value = "无法导出：${outcome.reasonCode}"
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("渲染并导出") }
            }
            ProjectState.RENDERING.name -> {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            ProjectState.EXPORTED.name -> {
                val out = output.value
                if (out != null) {
                    val uri = out.mediaStoreUri ?: Uri.fromFile(File(out.filePath)).toString()
                    OutputPlayer(uri)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "修订 ${out.revision} · ${"%.1f".format(out.sizeBytes / 1048576.0)} MB",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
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
        Spacer(Modifier.height(12.dp))
        message.value?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
        }
        Spacer(Modifier.height(8.dp))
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
