package com.xianying.beta.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.xianying.beta.data.db.AccessScope
import com.xianying.beta.usecase.SyncStatusView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 扫描页：真实计数轮询（1s），状态与失败原因全部来自数据库。 */
@Composable
fun ScanScreen(container: AppContainer, scope: AccessScope, onSearchable: () -> Unit) {
    val status = remember { mutableStateOf<SyncStatusView?>(null) }
    val started = remember { mutableStateOf(scope == AccessScope.IMPORTED) }
    val navigated = remember { mutableStateOf(false) }
    val coroutineScope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        while (true) {
            status.value = container.query.syncStatus()
            delay(1000)
        }
    }
    LaunchedEffect(status.value?.state) {
        if (status.value?.state == "SEARCHABLE" && !navigated.value) {
            navigated.value = true
            onSearchable()
        }
    }

    val start: () -> Unit = {
        coroutineScope.launch {
            container.startScan.start(scope, includeVideo = scope == AccessScope.FULL)
            started.value = true
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(24.dp)) {
        Text("素材索引", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(16.dp))
        val s = status.value
        val stateLabel = when (s?.state) {
            "SCANNING" -> "正在扫描相册…"
            "INDEXING" -> "正在编码与建事件…"
            "SEARCHABLE" -> "索引完成，素材可检索"
            "FAILED" -> "索引失败：${s.reasonCode ?: "UNKNOWN"}"
            else -> "等待开始"
        }
        Text(stateLabel, style = MaterialTheme.typography.titleMedium)
        if (s != null) {
            Spacer(Modifier.height(12.dp))
            Text("素材总数 ${s.total} · 已索引 ${s.indexed} · 待处理 ${s.pending} · 失败 ${s.failed}")
        }
        if (s?.state == "SCANNING" || s?.state == "INDEXING") {
            Spacer(Modifier.height(16.dp))
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Spacer(Modifier.height(24.dp))
        when {
            s?.state == "SEARCHABLE" -> Button(onClick = onSearchable, modifier = Modifier.fillMaxWidth()) {
                Text("进入创作")
            }
            s?.state == "FAILED" -> Button(onClick = start, modifier = Modifier.fillMaxWidth()) {
                Text("重试")
            }
            !started.value -> Button(onClick = start, modifier = Modifier.fillMaxWidth()) {
                Text("开始扫描")
            }
        }
        Spacer(Modifier.height(16.dp))
        Text(
            "索引在后台执行，进度已持久化；强杀应用后重新进入会从断点恢复。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
