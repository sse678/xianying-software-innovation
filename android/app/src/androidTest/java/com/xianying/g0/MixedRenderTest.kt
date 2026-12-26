package com.xianying.g0

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xianying.g0.render.AudioPolicy
import com.xianying.g0.render.MediaNormalizer
import com.xianying.g0.render.MixedCompositionRenderer
import com.xianying.g0.render.MixedSegment
import com.xianying.g0.render.SegmentSpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * G0-06 acceptance on D1/D2. Requires normalization_source.mp4,
 * sync_markers.mp4 (pushed from fixtures/g0) and instrumentation argument
 * fixtureDir. Never self-declares pass: host-side measure_av_sync.py must
 * independently verify the produced film.
 */
@RunWith(AndroidJUnit4::class)
class MixedRenderTest {

    @Test
    fun normalizesLandscape441KhzAndNonZeroAudioStartPts() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val source = fixtureFile("normalization_source.mp4")
        val output = File(context.cacheDir, "g0-06-normalized-source.mp4")
        output.delete()

        val info = MediaNormalizer.inspect(source)
        assertTrue("expected landscape source", info.width > info.height)
        assertEquals(44100, info.sampleRate)
        assertTrue("expected non-zero audio start PTS", info.audioStartUs > 0)

        val normalized = MediaNormalizer.normalize(context, Uri.fromFile(source), null, output)

        assertEquals(SegmentSpec.WIDTH, normalized.width)
        assertEquals(SegmentSpec.HEIGHT, normalized.height)
        assertEquals(SegmentSpec.FPS, normalized.fps)
        assertEquals(SegmentSpec.AUDIO_SAMPLE_RATE, normalized.sampleRate)
        assertEquals(0L, normalized.audioStartUs)
        assertEquals(AudioPolicy.VIDEO_ORIGINAL, normalized.audioPolicy)
    }

    @Test
    fun rejectsVideoWithoutAudioTrack() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val noAudio = File(context.cacheDir, "g0-06-no-audio.mp4")
        noAudio.delete()
        createNoAudioVideo(noAudio)
        val output = File(context.cacheDir, "g0-06-no-audio-out.mp4")
        output.delete()

        try {
            MediaNormalizer.normalize(context, Uri.fromFile(noAudio), null, output)
            fail("video without audio track must return an explicit error")
        } catch (error: IllegalStateException) {
            assertEquals(MediaNormalizer.ERROR_MISSING_AUDIO, error.message)
        }
    }

    @Test
    fun mixedCompositionWithThreePhotosAndThreeVideosProducesPlayableFilm() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val workDir = File(context.cacheDir, "g0-06-mixed").apply { mkdirs() }
        val photos = (0 until 3).map { createFixturePhoto(workDir, it) }
        val syncFixture = fixtureFile("sync_markers.mp4")
        val normalFixture = fixtureFile("normalization_source.mp4")
        val segments = listOf(
            MixedSegment(photoUri = photos[0], durationMs = 5000L, caption = "照片一", cacheKey = "mix-photo-0"),
            MixedSegment(videoUri = Uri.fromFile(syncFixture), durationMs = 8000L, cacheKey = "mix-video-0"),
            MixedSegment(photoUri = photos[1], durationMs = 5000L, caption = "照片二", cacheKey = "mix-photo-1"),
            MixedSegment(videoUri = Uri.fromFile(normalFixture), durationMs = 3000L, cacheKey = "mix-video-1"),
            MixedSegment(photoUri = photos[2], durationMs = 5000L, caption = "照片三", cacheKey = "mix-photo-2"),
            MixedSegment(videoUri = Uri.fromFile(syncFixture), durationMs = 8000L, cacheKey = "mix-video-2"),
        )
        val output = File(evidenceOutputDir(context), "mixed-output.mp4")
        output.delete()

        val result = MixedCompositionRenderer(context).render(segments, workDir, output)

        assertEquals(3, result.photoCount)
        assertEquals(3, result.normalizedVideoCount)
        assertTrue(result.outputFile.isFile)
        val info = MediaNormalizer.inspect(result.outputFile)
        assertEquals(SegmentSpec.WIDTH, info.width)
        assertEquals(SegmentSpec.HEIGHT, info.height)
        assertEquals(SegmentSpec.AUDIO_SAMPLE_RATE, info.sampleRate)
        assertTrue(info.hasAudio)
        assertNotNull(info.audioStartUs)
    }

    private fun evidenceOutputDir(context: android.content.Context): File {
        val evidenceRoot = context.getExternalFilesDir("evidence")
            ?: error("external evidence directory unavailable")
        return File(evidenceRoot, "g0-06").apply { mkdirs() }
    }

    private fun fixtureFile(name: String): File {
        val dir = requireNotNull(InstrumentationRegistry.getArguments().getString("fixtureDir")) {
            "required instrumentation argument 'fixtureDir' missing: G0-06 hosts fixtures/g0"
        }
        val file = File(dir, name)
        assertTrue("missing G0-06 fixture: $name", file.isFile)
        return file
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

    private fun createNoAudioVideo(output: File) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 320, 240).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 500_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = encoder.createInputSurface()
        try {
            encoder.start()
            val track = muxer.addTrack(encoder.outputFormat)
            muxer.start()
            val canvas = surface.lockCanvas(null)
            canvas.drawColor(Color.rgb(40, 80, 120))
            surface.unlockCanvasAndPost(canvas)
            val info = MediaCodec.BufferInfo()
            val frames = 90
            for (frame in 0 until frames) {
                val index = encoder.dequeueOutputBuffer(info, 10_000L)
                if (index >= 0) {
                    if (info.size > 0) {
                        muxer.writeSampleData(track, encoder.getOutputBuffer(index)!!, info)
                    }
                    encoder.releaseOutputBuffer(index, false)
                }
                val next = surface.lockCanvas(null)
                next.drawColor(Color.rgb(40 + frame, 80, 120))
                surface.unlockCanvasAndPost(next)
            }
            encoder.signalEndOfInputStream()
            var sawEos = false
            while (!sawEos) {
                val index = encoder.dequeueOutputBuffer(info, 10_000L)
                if (index >= 0) {
                    if (info.size > 0) {
                        muxer.writeSampleData(track, encoder.getOutputBuffer(index)!!, info)
                    }
                    sawEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    encoder.releaseOutputBuffer(index, false)
                }
            }
        } finally {
            muxer.stop()
            muxer.release()
            encoder.stop()
            encoder.release()
            surface.release()
        }
    }
}
