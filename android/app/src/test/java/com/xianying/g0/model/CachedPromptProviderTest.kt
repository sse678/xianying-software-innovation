package com.xianying.g0.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import kotlin.math.sqrt

class CachedPromptProviderTest {
    @Test
    fun loadsNormalizedCachedVectorsAndReturnsDefensiveCopy() {
        val json = File("src/main/assets/mobileclip/prompt_vectors.json").readText()
        val provider = CachedPromptProvider.fromJson(json)
        val first = provider.lookup("travel")
        val second = provider.lookup("travel")

        assertEquals(512, first.size)
        val norm = sqrt(first.sumOf { (it * it).toDouble() })
        assertEquals(1.0, norm, 1e-4)
        assertNotSame(first, second)
        assertEquals("photos from a memorable trip", provider.prompt("travel"))
    }

    @Test
    fun unknownThemeFailsExplicitly() {
        val json = File("src/main/assets/mobileclip/prompt_vectors.json").readText()
        val provider = CachedPromptProvider.fromJson(json)
        assertThrows(IllegalArgumentException::class.java) {
            provider.lookup("not_a_supported_theme")
        }
    }

    @Test
    fun incompleteThemesOrUnsupportedSchemaAreRejected() {
        val json = File("src/main/assets/mobileclip/prompt_vectors.json").readText()
        val missingTheme = json.replaceFirst("\"graduation\":{", "\"renamed\":{")
        assertThrows(IllegalArgumentException::class.java) {
            CachedPromptProvider.fromJson(missingTheme)
        }
        val wrongSchema = json.replace("\"schemaVersion\":\"1.0.0\"", "\"schemaVersion\":\"9.9.9\"")
        assertThrows(IllegalArgumentException::class.java) {
            CachedPromptProvider.fromJson(wrongSchema)
        }
        val wrongModel = json.replace(
            "\"modelFile\":\"mobileclip_s0_text_int8.onnx\"",
            "\"modelFile\":\"unknown.onnx\"",
        )
        assertThrows(IllegalArgumentException::class.java) {
            CachedPromptProvider.fromJson(wrongModel)
        }
    }
}
