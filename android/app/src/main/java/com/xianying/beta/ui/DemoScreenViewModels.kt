package com.xianying.beta.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel

/**
 * 轻量 ViewModel：仅保存轻量 UI 状态（projectId、选中镜头、展开状态），
 * 不持有 Context / AppContainer，项目数据仍由 Screen 从 container 拉取。
 * 无参构造，配合 androidx.lifecycle.viewmodel.compose.viewModel() 使用。
 */
class AnchorsViewModel : ViewModel() {
    var projectId: String by mutableStateOf("")
    var revision: Long by mutableStateOf(0L)
    var selectedShotOrder: Int by mutableStateOf(0)
}

class PreviewViewModel : ViewModel() {
    var projectId: String by mutableStateOf("")
    var selectedShotOrder: Int by mutableStateOf(0)
    var captionEvidenceExpanded: Boolean by mutableStateOf(true)
}
