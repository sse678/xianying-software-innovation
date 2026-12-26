package com.xianying.g0

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xianying.g0.bench.PerformanceIndex
import com.xianying.g0.bench.WeightedRetriever
import com.xianying.g0.model.CachedPromptProvider
import com.xianying.g0.model.OnnxMobileClipProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ColdQueryTest {
    @Test
    fun coldCachedQueryIncludesModelAndIndexLoad() {
        val arguments = InstrumentationRegistry.getArguments()
        require(arguments.getString("coldRun") == "true") {
            "required instrumentation argument 'coldRun' missing"
        }
        val deviceSlot = requireArgument(arguments.getString("deviceSlot"))
        val buildSha = requireArgument(arguments.getString("buildSha"))
        val modelSha = requireArgument(arguments.getString("modelSha"))
        val corpusSha = requireArgument(arguments.getString("corpusSha"))
        val configSha = requireArgument(arguments.getString("configSha"))
        val runId = G0BenchmarkAssets.resolveRunId(arguments, "cold")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val output = context.getExternalFilesDir("evidence")
            ?: error("external evidence directory unavailable")
        val clock = AndroidMonotonicClock
        val recorder = EvidenceRecorder(
            outputDirectory = output.toPath(),
            runId = runId,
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
        val corpusDir = G0BenchmarkAssets.requireCorpusDir(arguments)
        val indexCache = G0BenchmarkAssets.ensureIndexCache(
            context,
            corpusDir,
            corpusSha,
            modelSha,
            configSha,
        )
        val caseId = "cold-cached-query"
        recorder.start(caseId)

        val provider = OnnxMobileClipProvider.fromAssets(context)
        var resultCount = 0
        val evidencePath = try {
            val promptFile = context.assets.open("mobileclip/prompt_vectors.json")
                .bufferedReader()
                .use { it.readText() }
            val cached = CachedPromptProvider.fromJson(promptFile)
            val index = PerformanceIndex.build(
                G0BenchmarkAssets.loadCachedVectors(indexCache, corpusSha, modelSha, configSha),
            )
            val results = WeightedRetriever.retrieve(
                queryVector = cached.lookup("campus_life"),
                index = index,
                topK = 12,
            )
            resultCount = results.size
            recorder.stop(
                EvidenceResult(
                    sampleIndex = 0,
                    caseId = caseId,
                    metric = "query.service.cold.latency",
                    metricType = "latency",
                    unit = "ms",
                    value = null,
                    success = true,
                    errorCode = null,
                ),
            )
        } finally {
            provider.close()
        }

        assertEquals(12, resultCount)
        assertEquals(true, evidencePath.toFile().isFile)
    }

    private fun requireArgument(value: String?): String =
        requireNotNull(value) { "required instrumentation argument missing" }
}
