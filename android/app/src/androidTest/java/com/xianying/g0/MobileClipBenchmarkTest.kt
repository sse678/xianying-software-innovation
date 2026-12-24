package com.xianying.g0

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xianying.g0.model.OnnxMobileClipProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.sqrt

@RunWith(AndroidJUnit4::class)
class MobileClipBenchmarkTest {
    @Test
    fun officialTextAndImageInputsProduceNormalized512DimensionEmbeddings() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        OnnxMobileClipProvider.fromAssets(context).use { provider ->
            val text = provider.embedText("a photo of a sunset")
            assertEquals(512, text.size)
            assertEquals(1.0, norm(text), 1e-4)

            val bitmap = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.rgb(30, 120, 220))
            val image = provider.embedImage(bitmap)
            bitmap.recycle()
            assertEquals(512, image.size)
            assertEquals(1.0, norm(image), 1e-4)
            assertTrue(image.all { it.isFinite() })
        }
    }

    @Test
    fun closingOneProviderDoesNotCloseSharedOrtEnvironment() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        OnnxMobileClipProvider.fromAssets(context).close()

        OnnxMobileClipProvider.fromAssets(context).use { second ->
            val embedding = second.embedText("a photo of a student")
            assertEquals(512, embedding.size)
        }
    }

    private fun norm(vector: FloatArray): Double =
        sqrt(vector.sumOf { (it * it).toDouble() })
}
