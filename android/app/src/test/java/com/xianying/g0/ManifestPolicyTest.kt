package com.xianying.g0

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Static audit of the source manifest against BFD 表 9-1 permission/privacy rules. */
class ManifestPolicyTest {
    private val manifest = File("src/main/AndroidManifest.xml").readText()

    @Test
    fun manifestRequestsOnlyApprovedPermissionsAndNoInternet() {
        val permissions = Regex("""<uses-permission[^>]*android:name="([^"]+)"""")
            .findAll(manifest)
            .map { it.groupValues[1] }
            .toSet()
        assertFalse("INTERNET must not be requested", "android.permission.INTERNET" in permissions)
        assertFalse(
            "ACCESS_MEDIA_LOCATION must not be requested",
            "android.permission.ACCESS_MEDIA_LOCATION" in permissions,
        )
        assertEquals(
            setOf(
                "android.permission.READ_EXTERNAL_STORAGE",
                "android.permission.READ_MEDIA_IMAGES",
                "android.permission.READ_MEDIA_VIDEO",
                "android.permission.READ_MEDIA_VISUAL_USER_SELECTED",
                "android.permission.FOREGROUND_SERVICE",
            ),
            permissions,
        )
        assertTrue(
            "WorkManager FOREGROUND_SERVICE must be explicitly removed",
            manifest.contains(
                "android:name=\"android.permission.FOREGROUND_SERVICE\" tools:node=\"remove\"",
            ),
        )
    }

    @Test
    fun g0LabActivityIsNotExported() {
        val g0Block = Regex(
            """<activity\s+android:name="com\.xianying\.g0\.MainActivity"[^>]*>""",
        ).find(manifest)?.value
        assertTrue("g0 activity declaration missing", g0Block != null)
        assertTrue("g0 lab activity must not be exported", g0Block!!.contains("android:exported=\"false\""))
    }
}
