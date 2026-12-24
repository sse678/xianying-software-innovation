package com.xianying.g0

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xianying.g0.bench.ImageEncodingBenchmark
import com.xianying.g0.model.OnnxMobileClipProvider
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ImageEncodingBenchmarkTest {
    @Test
    fun collectsOneHundredWarmImageEncodingSamples() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("imageRun") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val provider = OnnxMobileClipProvider.fromAssets(context)
        val output = context.getExternalFilesDir("evidence")
            ?: error("external evidence directory unavailable")
        val recorder = EvidenceRecorder(
            outputDirectory = output.toPath(),
            runId = "image-${System.currentTimeMillis()}",
            context = EvidenceContext(
                gate = "G0-03",
                deviceSlot = requireArgument(args.getString("deviceSlot")),
                buildSha = requireArgument(args.getString("buildSha")),
                appVersion = "0.1.0-g0",
                cacheState = "WARM",
                thermalState = "NORMAL",
                modelSha = requireArgument(args.getString("modelSha")),
                corpusSha = requireArgument(args.getString("corpusSha")),
                configSha = requireArgument(args.getString("configSha")),
                clockSource = "ANDROID_ELAPSED_REALTIME",
            ),
            clock = AndroidMonotonicClock,
            wallClock = SystemWallClock,
        )
        val benchmark = ImageEncodingBenchmark(provider, recorder)

        val warmup = bitmap(0)
        provider.embedImage(warmup)
        warmup.recycle()
        repeat(100) { sampleIndex ->
            val outcome = benchmark.measure(
                sampleIndex = sampleIndex,
                caseId = "image-$sampleIndex",
                bitmapLoader = { bitmap(sampleIndex) },
            )
            assertEquals(512, outcome.embedding.size)
        }
        provider.close()
    }

    private fun bitmap(seed: Int): Bitmap =
        Bitmap.createBitmap(320, 480, Bitmap.Config.ARGB_8888).apply {
            eraseColor(
                Color.rgb(
                    (40 + seed * 37) % 255,
                    (80 + seed * 53) % 255,
                    (120 + seed * 71) % 255,
                )
            )
        }

    private fun requireArgument(value: String?): String =
        requireNotNull(value) { "required instrumentation argument missing" }
}
