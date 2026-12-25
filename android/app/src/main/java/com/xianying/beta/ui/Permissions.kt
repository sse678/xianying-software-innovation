package com.xianying.beta.ui

import android.os.Build
import com.xianying.beta.data.db.AccessScope

private const val READ_IMAGES = "android.permission.READ_MEDIA_IMAGES"
private const val READ_VIDEO = "android.permission.READ_MEDIA_VIDEO"
private const val READ_SELECTED = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
private const val READ_LOCATION = "android.permission.ACCESS_MEDIA_LOCATION"
private const val READ_EXTERNAL = "android.permission.READ_EXTERNAL_STORAGE"

/** 按系统版本请求最小权限集；ACCESS_MEDIA_LOCATION 用于读取真实拍摄位置。 */
fun requiredPermissions(): Array<String> = when {
    Build.VERSION.SDK_INT >= 34 -> arrayOf(READ_IMAGES, READ_VIDEO, READ_SELECTED, READ_LOCATION)
    Build.VERSION.SDK_INT >= 33 -> arrayOf(READ_IMAGES, READ_VIDEO, READ_LOCATION)
    else -> arrayOf(READ_EXTERNAL, READ_LOCATION)
}

/** 授权结果映射访问范围：全量 FULL / 部分 SELECTED / 拒绝 null。 */
fun scopeFromGrants(grants: Map<String, Boolean>): AccessScope? {
    val legacy = grants[READ_EXTERNAL] == true
    val images = legacy || grants[READ_IMAGES] == true
    val video = legacy || grants[READ_VIDEO] == true
    return when {
        images && video -> AccessScope.FULL
        Build.VERSION.SDK_INT >= 34 && grants[READ_SELECTED] == true -> AccessScope.SELECTED
        else -> null
    }
}
