package com.xianying.g0

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ProjectPolicyTest {
    @Test
    fun applicationIdUsesAnonymousNamespace() {
        val buildConfig = Class.forName("com.xianying.beta.BuildConfig")
        assertTrue(buildConfig.name.startsWith("com.xianying.beta."))
    }

    @Test
    fun buildDoesNotIncludeCloudOrAnalyticsSdk() {
        val buildFile = File("build.gradle.kts").readText().lowercase()
        listOf(
            "firebase",
            "google-services",
            "amplitude",
            "appcenter",
            "segment",
            "sentry",
            "openai",
            "huggingface",
        ).forEach { dependency ->
            assertFalse("forbidden dependency marker: $dependency", buildFile.contains(dependency))
        }
    }

    @Test
    fun mainSourceContainsNoSchoolOrRealIdentityFields() {
        val sourceRoot = File("src/main")
        val text = sourceRoot.walkTopDown()
            .filter { it.isFile }
            .joinToString("\n") { it.readText() }
        listOf(
            "schoolName",
            "memberName",
            "teacherName",
            "universityName",
        ).forEach { forbidden ->
            assertFalse("forbidden identity field: $forbidden", text.contains(forbidden))
        }
    }

    @Test
    fun demoDisplaysActualRuntimeImageModelPrecision() {
        val source = File("src/main/java/com/xianying/g0/MainActivity.kt").readText()
        assertTrue(source.contains("图像塔：FP32 · 256×256"))
        assertFalse(source.contains("图像塔：INT8 · 256×256"))
    }
}
