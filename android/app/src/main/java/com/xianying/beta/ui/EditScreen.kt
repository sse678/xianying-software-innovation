package com.xianying.beta.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.xianying.beta.data.db.AssetEntity
import com.xianying.beta.domain.model.Shot
import com.xianying.beta.usecase.EditOutcome
import com.xianying.beta.usecase.ReplacementOrigin
import com.xianying.beta.usecase.replacementOrigin
import kotlinx.coroutines.launch

/**
 * 编辑页：单镜头替换（同事件 INDEXED 照片优先 + 相关照片兜底）与有证据字幕修改；
 * 每次保存生成新修订（ABORT 防覆盖），拒绝原因脱敏展示。
 */
@Composable
fun EditScreen(
    container: AppContainer,
    projectId: String,
    onDone: (Long) -> Unit,
    onBack: () -> Unit,
) {
    val shots = remember { mutableStateOf<List<Shot>>(emptyList()) }
    val revision = remember { mutableStateOf(0L) }
    val selected = remember { mutableStateOf(0) }
    val captionText = remember { mutableStateOf("") }
    val candidates = remember { mutableStateOf<List<AssetEntity>>(emptyList()) }
    val currentAsset = remember { mutableStateOf<AssetEntity?>(null) }
    val message = remember { mutableStateOf<String?>(null) }
    val busy = remember { mutableStateOf(false) }
    val coroutineScope = rememberCoroutineScope()

    suspend fun reload() {
        val rev = container.query.latestRevision(projectId)
        revision.value = rev
        shots.value = container.query.edl(projectId, rev)?.shots ?: emptyList()
    }

    LaunchedEffect(projectId) { reload() }

    val current = shots.value.firstOrNull { it.order == selected.value }
    LaunchedEffect(current?.assetId, current?.caption?.text, current?.order, revision.value) {
        captionText.value = current?.caption?.text ?: ""
        val asset = current?.let { container.query.asset(it.assetId) }
        currentAsset.value = asset
        // 排除当前 EDL 其它镜头已用素材，避免 DUPLICATE_ASSET 校验拒绝
        val excludedIds = shots.value.filter { it.order != current?.order }.map { it.assetId }.toSet()
        candidates.value = container.query.replacementCandidatesForShot(
            projectId = projectId,
            currentAsset = asset,
            excludedAssetIds = excludedIds,
        )
    }

    fun handle(outcome: EditOutcome, action: String) {
        when (outcome) {
            is EditOutcome.Saved -> {
                message.value = "$action 已保存，新修订 ${outcome.revision}"
                coroutineScope.launch { reload() }
            }
            is EditOutcome.Rejected -> message.value = "$action 被拒绝：${outcome.reasonCode}"
        }
        busy.value = false
    }

    Column(modifier = Modifier.fillMaxSize().padding(24.dp)) {
        Text("编辑脚本 · 修订 ${revision.value}", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(12.dp))
        Row(modifier = Modifier.horizontalScroll(rememberScrollState())) {
            shots.value.forEach { shot ->
                FilterChip(
                    selected = shot.order == selected.value,
                    onClick = { selected.value = shot.order },
                    label = { Text("镜头 ${shot.order + 1}") },
                )
                Spacer(Modifier.width(8.dp))
            }
        }
        Spacer(Modifier.height(16.dp))
        if (current != null) {
            Text(
                "${roleLabel(current.role)} · ${current.durationMs / 1000.0}s",
                style = MaterialTheme.typography.titleSmall,
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = captionText.value,
                onValueChange = { captionText.value = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("字幕（${captionText.value.length}/24）") },
                singleLine = true,
            )
            Spacer(Modifier.height(8.dp))
            Row {
                Button(
                    onClick = {
                        busy.value = true
                        coroutineScope.launch {
                            handle(
                                container.editPlan.editCaption(projectId, selected.value, captionText.value.trim()),
                                "字幕",
                            )
                        }
                    },
                    enabled = !busy.value && captionText.value.isNotBlank() && captionText.value.length <= 24,
                ) { Text("保存字幕") }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(
                    onClick = {
                        busy.value = true
                        coroutineScope.launch {
                            handle(container.editPlan.editCaption(projectId, selected.value, null), "删除字幕")
                        }
                    },
                    enabled = !busy.value && current.caption != null,
                ) { Text("删除字幕") }
            }
            Spacer(Modifier.height(16.dp))
            Text("替换镜头照片（同事件优先，相关照片兜底）", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(8.dp))
            if (candidates.value.isEmpty()) {
                Text(
                    "当前库内没有其他可替换的已索引照片，请先扩大扫描范围",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Row(modifier = Modifier.horizontalScroll(rememberScrollState())) {
                    candidates.value.forEach { asset ->
                        val origin = replacementOrigin(asset, currentAsset.value)
                        Column(
                            horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
                            modifier = Modifier.padding(end = 8.dp),
                        ) {
                            Text(
                                when (origin) {
                                    ReplacementOrigin.SAME_EVENT -> "同事件"
                                    ReplacementOrigin.FALLBACK -> "相关照片"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            AsyncImage(
                                model = asset.sourceUri,
                                contentDescription = null,
                                modifier = Modifier
                                    .size(88.dp)
                                    .padding(4.dp),
                                contentScale = ContentScale.Crop,
                            )
                            TextButton(
                                onClick = {
                                    busy.value = true
                                    coroutineScope.launch {
                                        handle(container.editPlan.replaceShot(projectId, selected.value, asset.id), "替换")
                                    }
                                },
                                enabled = !busy.value,
                            ) { Text("替换") }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        message.value?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
        }
        Spacer(Modifier.weight(1f))
        Button(
            onClick = { onDone(revision.value) },
            enabled = shots.value.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("完成，回到预览") }
        TextButton(onClick = onBack) { Text("返回") }
    }
}
