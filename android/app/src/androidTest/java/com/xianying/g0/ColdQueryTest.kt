package com.xianying.g0

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xianying.g0.bench.AssetVector
import com.xianying.g0.bench.PerformanceIndex
import com.xianying.g0.bench.WeightedRetriever
import com.xianying.g0.model.CachedPromptProvider
import com.xianying.g0.model.OnnxMobileClipProvider
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.sqrt

@RunWith(AndroidJUnit4::class)
class ColdQueryTest {
    @Test
    fun coldCachedQueryIncludesModelAndIndexLoad() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("coldRun") == "true")
        val deviceSlot = requireArgument(arguments.getString("deviceSlot"))
        val buildSha = requireArgument(arguments.getString("buildSha"))
        val modelSha = requireArgument(arguments.getString("modelSha"))
        val corpusSha = requireArgument(arguments.getString("corpusSha"))
        val configSha = requireArgument(arguments.getString("configSha"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val output = context.getExternalFilesDir("evidence")
            ?: error("external evidence directory unavailable")
        val clock = AndroidMonotonicClock
        val recorder = EvidenceRecorder(
            outputDirectory = output.toPath(),
            runId = "cold-${System.currentTimeMillis()}",
            context = EvidenceContext(
                gate = "G0-03",
                deviceSlot = deviceSlot,
                buildSha = buildSha,
                appVersion = "0.1.0-g0",
                cacheState = "COLD",
                thermalState = "NORMAL",
                modelSha = modelSha,
                corpusSha = corpusSha,
                configSha = configSha,
                clockSource = "ANDROID_ELAPSED_REALTIME",
            ),
            clock = clock,
            wallClock = SystemWallClock,
        )
        val caseId = "cold-cached-query"
        recorder.start(caseId)

        val provider = OnnxMobileClipProvider.fromAssets(context)
        val promptFile = context.assets.open("mobileclip/prompt_vectors.json")
            .bufferedReader()
            .use { it.readText() }
        val cached = CachedPromptProvider.fromJson(promptFile)
        val index = PerformanceIndex.build(syntheticAssets())
        val results = WeightedRetriever.retrieve(
            queryVector = cached.lookup("campus_life"),
            index = index,
            topK = 12,
        )
        val evidencePath = recorder.stop(
            EvidenceResult(
                sampleIndex = 0,
                caseId = caseId,
                metric = "query.service.cold.latency",
                metricType = "latency",
                unit = "ms",
                value = null,
                success = true,
                errorCode = null,
            )
        )
        provider.close()

        assertEquals(12, results.size)
        assertEquals(true, evidencePath.toFile().isFile)
    }

    private fun syntheticAssets(): List<AssetVector> =
        List(520) { index ->
            val vector = floatArrayOf(1f, index / 520f, 0.25f, 0.1f)
            val norm = sqrt(vector.sumOf { (it * it).toDouble() }).toFloat()
            AssetVector(
                assetId = "asset-%04d".format(index + 1),
                vector = FloatArray(vector.size) { vector[it] / norm },
                timeScore = 1f,
                qualityScore = 0.8f,
            )
        }

    private fun requireArgument(value: String?): String =
        requireNotNull(value) { "required instrumentation argument missing" }
}
