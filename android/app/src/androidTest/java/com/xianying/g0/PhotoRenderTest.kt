package com.xianying.g0

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xianying.beta.data.cache.SegmentCacheVerifier
import com.xianying.g0.render.BitmapSubtitleRenderer
import com.xianying.g0.render.PhotoSegmentRenderer
import com.xianying.g0.render.SegmentSpec
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * G0-05 acceptance: six 5s photo clips form a 30s film, rendered 10 times.
 * Execution requires a real device (D1/D2); this suite stays pending until
 * the device matrix is unblocked. It never marks the gate as passed by itself.
 */
@RunWith(AndroidJUnit4::class)
class PhotoRenderTest {

    @Test
    fun sixPhotoFilmRendersTenTimesWithValidStreams() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val deviceSlot = requireArgument(args.getString("deviceSlot"))
        val buildSha = requireArgument(args.getString("buildSha"))
        val modelSha = requireArgument(args.getString("modelSha"))
        val corpusSha = requireArgument(args.getString("corpusSha"))
        val configSha = requireArgument(args.getString("configSha"))
        val fixtureSha = requireArgument(args.getString("fixtureSha"))
        val runId = G0BenchmarkAssets.resolveRunId(args, "g0-05")
        val workDir = File(context.cacheDir, "photo-render-test").apply { mkdirs() }
        val evidenceDir = File(
            context.getExternalFilesDir("evidence") ?: error("external evidence directory unavailable"),
            "g0-05",
        ).apply { mkdirs() }
        val photos = (0 until 6).map { createFixturePhoto(workDir, it) }
        assertEquals(6, photos.size)
        val renderer = PhotoSegmentRenderer(context)
        val recorder = EvidenceRecorder(
            outputDirectory = evidenceDir.toPath(),
            runId = runId,
            context = EvidenceContext(
                gate = "G0-05",
                deviceSlot = deviceSlot,
                buildSha = buildSha,
                appVersion = "0.1.0-g0",
                cacheState = "WARM",
                thermalState = "NORMAL",
                modelSha = modelSha,
                corpusSha = corpusSha,
                fixtureSha = fixtureSha,
                configSha = configSha,
                clockSource = "ANDROID_ELAPSED_REALTIME",
            ),
            clock = AndroidMonotonicClock,
            wallClock = SystemWallClock,
        )
        repeat(10) { iteration ->
            val requests = photos.mapIndexed { index, uri ->
                PhotoSegmentRenderer.SegmentRequest(
                    photoUri = uri,
                    durationMs = 5000,
                    caption = "测试字幕第" + (index + 1) + "条",
                    cacheKey = "test-" + iteration + "-" + index,
                )
            }
            val clipDir = File(workDir, "clips-" + iteration)
            val output = File(evidenceDir, "film-" + iteration + ".mp4")
            output.delete()
            val caseId = "render-photo-$iteration"
            recorder.start(caseId)
            val result = renderer.renderFilm(requests, clipDir, output)
            assertTrue(result.outputFile.exists())
            assertFalse(
                "iteration " + iteration + " fell back: " + result.fallbackReason,
                result.usedCompositionFallback,
            )
            verifyFilm(output, expectedDurationUs = 30_000_000L)
            recorder.stop(
                EvidenceResult(
                    sampleIndex = iteration,
                    caseId = caseId,
                    metric = "render.photo.latency",
                    metricType = "latency",
                    unit = "ms",
                    value = null,
                    success = true,
                    errorCode = null,
                    outputSha = SegmentCacheVerifier.sha256(output),
                ),
            )
        }
    }

    @Test
    fun singleClipHasSilentAacMatchingVideoDuration() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val workDir = File(context.cacheDir, "photo-render-single").apply { mkdirs() }
        val photo = createFixturePhoto(workDir, 0)
        val output = File(workDir, "clip.mp4")
        PhotoSegmentRenderer(context).renderSegment(
            PhotoSegmentRenderer.SegmentRequest(photo, 5000, "单段字幕", "single"),
            output,
        )
        verifyFilm(output, expectedDurationUs = 5_000_000L)
    }

    @Test
    fun captionsStayInsideSafeArea() {
        val width = 720
        val height = 1280
        val pixels = IntArray(width * height)
        for (length in listOf(4, 12, 24)) {
            val source = Bitmap.createBitmap(1600, 1200, Bitmap.Config.ARGB_8888)
            source.eraseColor(Color.rgb(40, 80, 120))
            val frame = BitmapSubtitleRenderer.composeFrame(source, "测".repeat(length))
            frame.getPixels(pixels, 0, width, 0, 0, width, height)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val insideSafe = x >= 48 && x < width - 48 && y < height - 120
                    if (!insideSafe) {
                        val pixel = pixels[y * width + x]
                        val nearWhite = Color.red(pixel) >= 240 &&
                            Color.green(pixel) >= 240 &&
                            Color.blue(pixel) >= 240
                        assertFalse("caption pixel outside safe area at " + x + "," + y, nearWhite)
                    }
                }
            }
            source.recycle()
            frame.recycle()
        }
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
        val file = File(dir, "photo-" + index + ".jpg")
        FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        bitmap.recycle()
        return Uri.fromFile(file)
    }

    private fun verifyFilm(file: File, expectedDurationUs: Long) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            var videoFormat: MediaFormat? = null
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                when {
                    mime.startsWith("video/") -> {
                        assertEquals("video/avc", mime)
                        videoFormat = format
                    }
                    mime.startsWith("audio/") -> {
                        assertEquals("audio/mp4a-latm", mime)
                        audioFormat = format
                    }
                }
            }
            assertNotNull("missing video track", videoFormat)
            assertNotNull("missing audio track", audioFormat)
            videoFormat!!
            audioFormat!!
            assertEquals(720, videoFormat.getInteger(MediaFormat.KEY_WIDTH))
            assertEquals(1280, videoFormat.getInteger(MediaFormat.KEY_HEIGHT))
            if (videoFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                assertEquals(30, videoFormat.getInteger(MediaFormat.KEY_FRAME_RATE))
            }
            assertEquals(48000, audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE))
            val videoDurationUs = videoFormat.getLong(MediaFormat.KEY_DURATION)
            assertTrue(
                "video duration off: " + videoDurationUs,
                abs(videoDurationUs - expectedDurationUs) <= SegmentSpec.FRAME_TOLERANCE_US,
            )
            val audioDurationUs = audioFormat.getLong(MediaFormat.KEY_DURATION)
            assertTrue(
                "audio/video duration mismatch: " + audioDurationUs + " vs " + videoDurationUs,
                abs(audioDurationUs - videoDurationUs) <= SegmentSpec.FRAME_TOLERANCE_US,
            )
            for (i in 0 until extractor.trackCount) {
                extractor.selectTrack(i)
                extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                var lastPts = -1L
                while (true) {
                    val pts = extractor.sampleTime
                    if (pts < 0) break
                    assertTrue("non-monotonic PTS on track " + i, pts > lastPts)
                    lastPts = pts
                    extractor.advance()
                }
                extractor.unselectTrack(i)
            }
        } finally {
            extractor.release()
        }
    }

    private fun requireArgument(value: String?): String =
        requireNotNull(value) { "required instrumentation argument missing" }
}
