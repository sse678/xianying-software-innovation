package com.xianying.g0

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xianying.g0.bench.PerformanceIndex
import com.xianying.g0.bench.QueryBenchmark
import com.xianying.g0.bench.QueryMode
import com.xianying.g0.model.CachedPromptProvider
import com.xianying.g0.model.OnnxMobileClipProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HotQueryBenchmarkTest {
    @Test
    fun collectsTwoHundredSamplesForDynamicAndCachedModes() {
        val args = InstrumentationRegistry.getArguments()
        require(args.getString("hotRun") == "true") {
            "required instrumentation argument 'hotRun' missing"
        }
        val deviceSlot = requireArgument(args.getString("deviceSlot"))
        val buildSha = requireArgument(args.getString("buildSha"))
        val modelSha = requireArgument(args.getString("modelSha"))
        val corpusSha = requireArgument(args.getString("corpusSha"))
        val configSha = requireArgument(args.getString("configSha"))
        val runId = G0BenchmarkAssets.resolveRunId(args, "hot")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cached = CachedPromptProvider.fromJson(
            context.assets.open("mobileclip/prompt_vectors.json")
                .bufferedReader()
                .use { it.readText() }
        )
        val corpusDir = G0BenchmarkAssets.requireCorpusDir(args)
        val indexCache = G0BenchmarkAssets.ensureIndexCache(
            context,
            corpusDir,
            corpusSha,
            modelSha,
            configSha,
        )
        val index = PerformanceIndex.build(
            G0BenchmarkAssets.loadCachedVectors(indexCache, corpusSha, modelSha, configSha),
        )
        val output = context.getExternalFilesDir("evidence")
            ?: error("external evidence directory unavailable")
        val recorder = EvidenceRecorder(
            outputDirectory = output.toPath(),
            runId = runId,
            context = EvidenceContext(
                gate = "G0-03",
                deviceSlot = deviceSlot,
                buildSha = buildSha,
                appVersion = "0.1.0-g0",
                cacheState = "WARM",
                thermalState = "NORMAL",
                modelSha = modelSha,
                corpusSha = corpusSha,
                configSha = configSha,
                clockSource = "ANDROID_ELAPSED_REALTIME",
            ),
            clock = AndroidMonotonicClock,
            wallClock = SystemWallClock,
        )

        OnnxMobileClipProvider.fromAssets(context).use { provider ->
            val benchmark = QueryBenchmark(provider, cached, index, recorder)

            repeat(200) { sampleIndex ->
                val result = benchmark.measure(
                    mode = QueryMode.DYNAMIC_PROMPT,
                    sampleIndex = sampleIndex,
                    caseId = "dynamic-$sampleIndex",
                    prompt = "a photo of campus memories $sampleIndex",
                )
                assertEquals(12, result.results.size)
            }
            repeat(200) { sampleIndex ->
                val result = benchmark.measure(
                    mode = QueryMode.CACHED_PROMPT,
                    sampleIndex = 200 + sampleIndex,
                    caseId = "cached-$sampleIndex",
                    themeKey = listOf(
                        "first_experience",
                        "interest_change",
                        "travel",
                        "friendship",
                        "graduation",
                        "campus_life",
                    )[sampleIndex % 6],
                )
                assertEquals(12, result.results.size)
            }
        }
    }

    private fun requireArgument(value: String?): String =
        requireNotNull(value) { "required instrumentation argument missing" }
}
