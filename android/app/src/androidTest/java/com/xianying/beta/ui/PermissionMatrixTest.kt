package com.xianying.beta.ui

import android.content.Context
import android.os.Build
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xianying.beta.data.db.AccessScope
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 权限矩阵（BFD 最小权限集）。真机执行挂起；本套件通过不构成真机验收。
 * 覆盖：API 29/33/34 最小权限集映射（按当前设备版本分支断言）、
 * 授权结果 FULL/SELECTED/拒绝映射、拒绝后无自动重弹（首组合仅手动入口）。
 * 说明：系统权限对话框的真实拒绝/允许交互与选择器持久化授权需 UIAutomator
 * 或人工在 D1/D2 上执行，本套件只覆盖可确定的契约部分，不伪造系统交互。
 */
@RunWith(AndroidJUnit4::class)
class PermissionMatrixTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun permission(name: String) = "android.permission.$name"

    @Test
    fun requiredPermissionsMatchesMinimalSetForCurrentApi() {
        val expected = when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(
                permission("READ_MEDIA_IMAGES"),
                permission("READ_MEDIA_VIDEO"),
                permission("READ_MEDIA_VISUAL_USER_SELECTED"),
            )
            Build.VERSION.SDK_INT >= 33 -> arrayOf(
                permission("READ_MEDIA_IMAGES"),
                permission("READ_MEDIA_VIDEO"),
            )
            else -> arrayOf(
                permission("READ_EXTERNAL_STORAGE"),
            )
        }
        assertArrayEquals(expected, requiredPermissions())
    }

    @Test
    fun fullGrantsMapToFullScope() {
        val grants = requiredPermissions().associateWith { true }
        assertEquals(AccessScope.FULL, scopeFromGrants(grants))
    }

    @Test
    fun legacyStorageGrantMapsToFullScope() {
        val grants = mapOf(permission("READ_EXTERNAL_STORAGE") to true)
        assertEquals(AccessScope.FULL, scopeFromGrants(grants))
    }

    @Test
    fun selectedGrantMapsToSelectedScopeOnlyOnApi34() {
        val grants = mapOf(permission("READ_MEDIA_VISUAL_USER_SELECTED") to true)
        val expected = if (Build.VERSION.SDK_INT >= 34) AccessScope.SELECTED else null
        assertEquals(expected, scopeFromGrants(grants))
    }

    @Test
    fun imagesWithoutVideoMapsToImageOnlyScopeOnApi33Plus() {
        val grants = mapOf(
            permission("READ_MEDIA_IMAGES") to true,
            permission("READ_MEDIA_VIDEO") to false,
        )
        val expected = if (Build.VERSION.SDK_INT >= 33) AccessScope.SELECTED else null
        assertEquals(expected, scopeFromGrants(grants))
    }

    @Test
    fun videoOnlyGrantIsNotGrantedPhotoScope() {
        val grants = mapOf(
            permission("READ_MEDIA_IMAGES") to false,
            permission("READ_MEDIA_VIDEO") to true,
        )
        assertNull(scopeFromGrants(grants))
    }

    @Test
    fun denialMapsToNullScope() {
        val grants = requiredPermissions().associateWith { false }
        assertNull(scopeFromGrants(grants))
        assertNull(scopeFromGrants(emptyMap()))
    }

    @Test
    fun initialCompositionHasSingleManualEntryAndNoDenialLoop() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val container = AppContainer(context)
        composeRule.setContent {
            XianyingTheme { WelcomeScreen(container, onReady = { }) }
        }
        // 首次组合只提供手动授权入口，不自动发起权限请求，也不显示拒绝后的引导。
        composeRule.onNodeWithText("授权相册访问").assertIsDisplayed()
        composeRule.onNodeWithText("选择部分照片").assertDoesNotExist()
        composeRule.onNodeWithText("打开系统设置").assertDoesNotExist()
        composeRule.onNodeWithText("开始索引").assertDoesNotExist()
    }
}