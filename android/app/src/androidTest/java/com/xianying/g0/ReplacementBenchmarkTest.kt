package com.xianying.g0

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xianying.g0.bench.ReplacementBenchmark
import com.xianying.g0.cache.Hashes
import com.xianying.g0.cache.SegmentCache
import com.xianying.g0.render.ReplacementClip
import com.xianying.g0.render.ReplacementRenderer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * G0-07 acceptance: one warmup plus 10 hot replacements on D1/D2.
 * Requires real device and instrumentation arguments; never self-declares pass.
 */
@RunWith(AndroidJUnit4::class)
class ReplacementBenchmarkTest {

    @Test
    fun hotReplacementReusesFiveSegmentsWithinTenSeconds() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val args = InstrumentationRegistry.getArguments()
        val deviceSlot = requireArgument(args.getString("deviceSlot"))
        val buildSha = requireArgument(args.getString("buildSha"))
        val modelSha = requireArgument(args.getString("modelSha"))
        val configSha = requireArgument(args.getString("configSha"))
        val fixtureSha = requireArgument(args.getString("fixtureSha"))
        val runId = G0BenchmarkAssets.resolveRunId(args, "g0-07-$deviceSlot")
        val workDir = File(context.cacheDir, "g0-07-replacement").apply { mkdirs() }
        val photos = (0 until 6).map { createFixturePhoto(workDir, it) }
        val cache = SegmentCache(File(workDir, "cache"))
        val renderer = ReplacementRenderer(context, cache)
        val outputDir = File(workDir, "films").apply { mkdirs() }
        val clips = photos.mapIndexed { index, photo ->
            ReplacementClip(
                revision = "rev-0",
                assetFingerprint = "photo-$index",
                photoUri = photo,
                durationMs = 5000L,
                caption = "镜头${index + 1}字幕",
            )
        }
        val baseline = File(outputDir, "baseline.mp4")
        renderer.render(clips, 0, baseline, File(workDir, "clips"))

        val evidenceDir = File(context.getExternalFilesDir("evidence"), "g0-07")
        val timings = ReplacementBenchmark.run(
            workDir = outputDir,
            recorderFactory = { caseId ->
                EvidenceRecorder(
                    outputDirectory = evidenceDir.toPath(),
                    runId = runId,
                    context = EvidenceContext(
                        gate = "G0-07",
                        deviceSlot = deviceSlot,
                        buildSha = buildSha,
                        appVersion = "0.1.0-g0",
                        cacheState = "WARM",
                        thermalState = "NORMAL",
                        modelSha = modelSha,
                        fixtureSha = fixtureSha,
                        configSha = configSha,
                        clockSource = "ANDROID_ELAPSED_REALTIME",
                    ),
                    clock = AndroidMonotonicClock,
                    wallClock = SystemWallClock,
                )
            },
            render = { sampleIndex, output ->
                val updated = clips.toMutableList()
                updated[0] = clips[0].copy(
                    revision = if (sampleIndex >= 0) "rev-${sampleIndex + 1}" else "rev-warmup",
                )
                renderer.render(updated, 0, output, File(workDir, "clips"))
            },
            onPublished = { file -> registerMediaStore(context, file) },
        )

        assertEquals(ReplacementBenchmark.HOT_SAMPLES, timings.size)
        assertTrue(timings.all { it.success })
        assertTrue(timings.all { it.reusedSegments == 5 })
        val p95 = ReplacementBenchmark.p95Ms(timings.map { it.durationMs })
        assertTrue("hot replacement p95 missing", p95 != null)
        assertTrue("hot replacement p95 $p95 exceeds 10000ms", p95!! <= ReplacementBenchmark.HOT_P95_LIMIT_MS)
        assertEquals(12, outputDir.listFiles { it.name.startsWith("film-hot-") }?.size ?: 0)
    }

    @Test
    fun coldReplacementIsMeasuredSeparately() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val args = InstrumentationRegistry.getArguments()
        val deviceSlot = requireArgument(args.getString("deviceSlot"))
        val buildSha = requireArgument(args.getString("buildSha"))
        val modelSha = requireArgument(args.getString("modelSha"))
        val fixtureSha = requireArgument(args.getString("fixtureSha"))
        val configSha = requireArgument(args.getString("configSha"))
        val baseRunId = G0BenchmarkAssets.resolveRunId(args, "g0-07-cold-$deviceSlot")
        val workDir = File(context.cacheDir, "g0-07-cold").apply { mkdirs() }
        val photo = createFixturePhoto(workDir, 0)
        val cache = SegmentCache(File(workDir, "cache"))
        val renderer = ReplacementRenderer(context, cache)
        val clips = listOf(
            ReplacementClip("cold-0", "cold-photo", photo, 5000L, "冷态字幕"),
        )
        val evidenceDir = File(context.getExternalFilesDir("evidence"), "g0-07-cold")
        val recorder = EvidenceRecorder(
            outputDirectory = evidenceDir.toPath(),
            runId = "${baseRunId.take(58)}-cold",
            context = EvidenceContext(
                gate = "G0-07",
                deviceSlot = deviceSlot,
                buildSha = buildSha,
                appVersion = "0.1.0-g0",
                cacheState = "COLD",
                thermalState = "NORMAL",
                modelSha = modelSha,
                fixtureSha = fixtureSha,
                configSha = configSha,
                clockSource = "ANDROID_ELAPSED_REALTIME",
            ),
            clock = AndroidMonotonicClock,
            wallClock = SystemWallClock,
        )
        val output = File(workDir, "cold-film.mp4")
        recorder.start("cold-replacement")
        val outcome = renderer.render(clips, 0, output, File(workDir, "clips"))
        val outputSha = Hashes.sha256Hex(outcome.outputFile)
        val path = recorder.stop(
            EvidenceResult(
                sampleIndex = 0,
                caseId = "cold-replacement",
                metric = "render.replacement.cold.latency",
                metricType = "latency",
                unit = "ms",
                value = null,
                success = true,
                errorCode = null,
                outputSha = outputSha,
            ),
        )
        assertTrue(path.toFile().isFile)
        assertNotEquals(0L, output.length())
    }

    private fun registerMediaStore(context: android.content.Context, file: File) {
        val name = "g0-07-${file.name}"
        val existing = context.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Video.Media._ID),
            "${MediaStore.Video.Media.DISPLAY_NAME} = ?",
            arrayOf(name),
            null,
        )
        val count = existing?.use { it.count } ?: 0
        assertEquals("duplicate MediaStore final record", 0, count)
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/XianyingG0")
        }
        val uri: Uri? = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
        assertTrue("MediaStore registration failed", uri != null)
    }

    private fun createFixturePhoto(dir: File, index: Int): Uri {
        val bitmap = Bitmap.createBitmap(1600, 1200, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(30 + index * 20, 60, 140 - index * 15))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(10, 10, 10)
            textSize = 300f
        }
        canvas.drawText(index.toString(), 650f, 700f, paint)
        val file = File(dir, "photo-$index.jpg")
        FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        bitmap.recycle()
        return Uri.fromFile(file)
    }

    private fun requireArgument(value: String?): String =
        requireNotNull(value) { "required instrumentation argument missing" }
}
