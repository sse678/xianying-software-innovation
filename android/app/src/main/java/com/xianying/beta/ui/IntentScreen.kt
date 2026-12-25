package com.xianying.beta.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.xianying.beta.usecase.PlanOutcome
import kotlinx.coroutines.launch

/** 意图页：自然语言 -> 检索/锚点/叙事/校验 -> 修订持久化；拒绝原因脱敏展示。 */
@Composable
fun IntentScreen(container: AppContainer, onCreated: (String) -> Unit) {
    val text = remember { mutableStateOf("") }
    val busy = remember { mutableStateOf(false) }
    val message = remember { mutableStateOf<String?>(null) }
    val coroutineScope = rememberCoroutineScope()
    val samples = listOf(
        "2026年12月朋友旅行回顾",
        "2026年12月校园生活",
        "2026年12月第一次去海边",
    )

    Column(modifier = Modifier.fillMaxSize().padding(24.dp)) {
        Text("想成片讲什么？", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(8.dp))
        Text(
            "用一句话描述主题与时间，例如「2026年12月朋友旅行回顾」。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        OutlinedTextField(
            value = text.value,
            onValueChange = { text.value = it },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("输入你的创作意图") },
            minLines = 2,
        )
        Spacer(Modifier.height(12.dp))
        Row(modifier = Modifier.horizontalScroll(rememberScrollState())) {
            samples.forEach { sample ->
                AssistChip(onClick = { text.value = sample }, label = { Text(sample) })
                Spacer(Modifier.width(8.dp))
            }
        }
        Spacer(Modifier.height(24.dp))
        Button(
            onClick = {
                busy.value = true
                message.value = null
                coroutineScope.launch {
                    val outcome = try {
                        container.createPlan.create(text.value.trim())
                    } catch (e: Exception) {
                        null
                    }
                    busy.value = false
                    when (outcome) {
                        is PlanOutcome.Created -> onCreated(outcome.projectId)
                        is PlanOutcome.Rejected -> message.value = when (outcome.reasonCode) {
                            "INTENT_INCOMPLETE" -> "缺少主题：请包含旅行、朋友、校园、毕业、第一次或兴趣等主题词"
                            "INTENT_UNSUPPORTED" -> "暂不支持该意图，已停止创建"
                            else -> "创建失败：${outcome.reasonCode}"
                        }
                        null -> message.value = "创建失败：MODEL_UNAVAILABLE"
                    }
                }
            },
            enabled = !busy.value && text.value.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (busy.value) "正在检索与编排…" else "生成脚本") }
        Spacer(Modifier.height(16.dp))
        if (busy.value) CircularProgressIndicator()
        message.value?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
