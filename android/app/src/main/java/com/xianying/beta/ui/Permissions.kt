package com.xianying.beta.ui

import android.os.Build
import com.xianying.beta.data.db.AccessScope

private const val READ_IMAGES = "android.permission.READ_MEDIA_IMAGES"
private const val READ_VIDEO = "android.permission.READ_MEDIA_VIDEO"
private const val READ_SELECTED = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
private const val READ_EXTERNAL = "android.permission.READ_EXTERNAL_STORAGE"

/** 按系统版本请求最小权限集（BFD 表9-1；不申请 ACCESS_MEDIA_LOCATION，不采集位置）。 */
fun requiredPermissions(): Array<String> = when {
    Build.VERSION.SDK_INT >= 34 -> arrayOf(READ_IMAGES, READ_VIDEO, READ_SELECTED)
    Build.VERSION.SDK_INT >= 33 -> arrayOf(READ_IMAGES, READ_VIDEO)
    else -> arrayOf(READ_EXTERNAL)
}

/**
 * 授权结果映射访问范围：
 * - 旧版存储权限，或 API33+ 图片与视频均授予 -> FULL；
 * - API34 用户部分选择（READ_SELECTED）-> SELECTED；
 * - API33+ 仅授予图片 -> SELECTED（图片范围：ScanScreen 对 SELECTED 传 includeVideo=false，
 *   扫描仅覆盖图片并隐藏视频入口，满足 BFD 9.3）。
 * - 其余 -> null。
 */
fun scopeFromGrants(grants: Map<String, Boolean>): AccessScope? {
    val legacy = grants[READ_EXTERNAL] == true
    val images = legacy || grants[READ_IMAGES] == true
    val video = legacy || grants[READ_VIDEO] == true
    return when {
        legacy || (images && video) -> AccessScope.FULL
        Build.VERSION.SDK_INT >= 34 && grants[READ_SELECTED] == true -> AccessScope.SELECTED
        Build.VERSION.SDK_INT >= 33 && images -> AccessScope.SELECTED
        else -> null
    }
}
