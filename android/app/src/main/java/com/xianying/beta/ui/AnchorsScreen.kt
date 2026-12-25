package com.xianying.beta.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.xianying.beta.data.db.AssetEntity
import com.xianying.beta.domain.model.Shot
import com.xianying.beta.domain.model.ShotRole

internal fun roleLabel(role: ShotRole): String = when (role) {
    ShotRole.OPENING -> "开场"
    ShotRole.SETUP -> "铺垫"
    ShotRole.DEVELOPMENT -> "发展"
    ShotRole.CLIMAX -> "高潮"
    ShotRole.CLOSING -> "收尾"
}

internal data class ShotRow(val shot: Shot, val asset: AssetEntity?)

/** 锚点页：展示真实 EDL 修订（缩略图 + 角色 + 时长 + 有证据字幕）。 */
@Composable
fun AnchorsScreen(
    container: AppContainer,
    projectId: String,
    onConfirm: (String) -> Unit,
    onEdit: (String) -> Unit,
) {
    val rows = remember { mutableStateOf<List<ShotRow>>(emptyList()) }
    val revision = remember { mutableStateOf(0L) }

    LaunchedEffect(projectId) {
        val rev = container.query.latestRevision(projectId)
        revision.value = rev
        val edl = container.query.edl(projectId, rev)
        rows.value = edl?.shots?.map { ShotRow(it, container.query.asset(it.assetId)) } ?: emptyList()
    }

    Column(modifier = Modifier.fillMaxSize().padding(24.dp)) {
        Text("脚本 · 修订 ${revision.value}", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(4.dp))
        Text(
            "共 ${rows.value.size} 个镜头，目标 30 秒。确认后手动触发渲染导出。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        LazyColumn(modifier = Modifier.weight(1f)) {
            items(rows.value, key = { it.shot.order }) { row ->
                Card(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AsyncImage(
                            model = row.asset?.sourceUri,
                            contentDescription = null,
                            modifier = Modifier.size(72.dp),
                            contentScale = ContentScale.Crop,
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "镜头 ${row.shot.order + 1} · ${roleLabel(row.shot.role)}",
                                style = MaterialTheme.typography.titleSmall,
                            )
                            Text(
                                "${row.shot.durationMs / 1000.0}s",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                row.shot.caption?.text ?: "无字幕",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        TextButton(onClick = { onEdit(projectId) }) { Text("编辑") }
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Button(
            onClick = { onConfirm(projectId) },
            enabled = rows.value.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("确认脚本，进入预览") }
    }
}
