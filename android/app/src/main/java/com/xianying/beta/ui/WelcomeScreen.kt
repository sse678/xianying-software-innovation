package com.xianying.beta.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.xianying.beta.data.db.AccessScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 欢迎页：请求相册权限；拒绝后不循环弹窗，
 * 提供选择器兜底（IMPORTED）与系统设置入口；保留 G0 实验台入口。
 */
@Composable
fun WelcomeScreen(container: AppContainer, onReady: (AccessScope) -> Unit) {
    val context = LocalContext.current
    val scope = remember { mutableStateOf<AccessScope?>(null) }
    val asked = remember { mutableStateOf(false) }
    val importing = remember { mutableStateOf(false) }
    val importError = remember { mutableStateOf<String?>(null) }
    val coroutineScope = rememberCoroutineScope()

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        asked.value = true
        scope.value = scopeFromGrants(grants)
    }
    val pickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        uris.forEach { uri ->
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        importing.value = true
        importError.value = null
        coroutineScope.launch {
            val count = withContext(Dispatchers.IO) { container.importAssets.import(uris) }
            importing.value = false
            if (count > 0) onReady(AccessScope.IMPORTED) else importError.value = "IMPORT_EMPTY"
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.Start,
    ) {
        Text("显影", style = MaterialTheme.typography.displayMedium, color = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(8.dp))
        Text(
            "把相册里的真实照片，显影成一支 30 秒的片子。全程离线，素材不出手机。",
            style = MaterialTheme.typography.bodyLarge,
        )
        Spacer(Modifier.height(32.dp))
        when {
            scope.value != null -> {
                val label = if (scope.value == AccessScope.FULL) "已授权：完整相册" else "已授权：部分照片"
                Text(label, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(16.dp))
                Button(onClick = { onReady(scope.value!!) }, modifier = Modifier.fillMaxWidth()) {
                    Text("开始索引")
                }
            }
            else -> {
                Button(
                    onClick = { permissionLauncher.launch(requiredPermissions()) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("授权相册访问") }
                if (asked.value) {
                    Spacer(Modifier.height(16.dp))
                    Text(
                        "未获得相册权限。可以手动选择部分照片导入，或到系统设置中开启。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    OutlinedButton(
                        onClick = { pickerLauncher.launch(arrayOf("image/*")) },
                        enabled = !importing.value,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("选择部分照片") }
                    TextButton(onClick = {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null),
                            ),
                        )
                    }) { Text("打开系统设置") }
                    if (importing.value) CircularProgressIndicator()
                    importError.value?.let {
                        Text("导入失败：$it", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
        TextButton(onClick = {
            context.startActivity(Intent(context, com.xianying.g0.MainActivity::class.java))
        }) { Text("G0 实验台（模型与渲染基准）") }
    }
}
