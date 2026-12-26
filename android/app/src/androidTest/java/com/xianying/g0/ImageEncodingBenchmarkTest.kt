package com.xianying.g0

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xianying.g0.bench.ImageEncodingBenchmark
import com.xianying.g0.model.OnnxMobileClipProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * G0-03 image encoding benchmark over at least 100 real C1 authorized photos
 * (synthetic bitmaps are no longer accepted as gate evidence).
 */
@RunWith(AndroidJUnit4::class)
class ImageEncodingBenchmarkTest {
    @Test
    fun collectsOneHundredWarmImageEncodingSamples() {
        val args = InstrumentationRegistry.getArguments()
        require(args.getString("imageRun") == "true") {
            "required instrumentation argument 'imageRun' missing"
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val runId = G0BenchmarkAssets.resolveRunId(args, "image")
        val photos = G0BenchmarkAssets.imageFiles(G0BenchmarkAssets.requireCorpusDir(args), 100)
        val output = context.getExternalFilesDir("evidence")
            ?: error("external evidence directory unavailable")
        val recorder = EvidenceRecorder(
            outputDirectory = output.toPath(),
            runId = runId,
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

        OnnxMobileClipProvider.fromAssets(context).use { provider ->
            val benchmark = ImageEncodingBenchmark(provider, recorder)

            // One uncounted warmup on a real corpus photo warms the ONNX session.
            val warmup = G0BenchmarkAssets.decodeBitmap(photos.first())
            try {
                provider.embedImage(warmup)
            } finally {
                warmup.recycle()
            }
            repeat(100) { sampleIndex ->
                val outcome = benchmark.measure(
                    sampleIndex = sampleIndex,
                    caseId = "image-$sampleIndex",
                    bitmapLoader = { G0BenchmarkAssets.decodeBitmap(photos[sampleIndex]) },
                )
                assertEquals(512, outcome.embedding.size)
            }
        }
    }

    private fun requireArgument(value: String?): String =
        requireNotNull(value) { "required instrumentation argument missing" }
}
