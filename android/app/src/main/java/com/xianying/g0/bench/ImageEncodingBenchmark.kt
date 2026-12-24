package com.xianying.g0.bench

import android.graphics.Bitmap
import com.xianying.g0.EvidenceRecorder
import com.xianying.g0.EvidenceResult
import com.xianying.g0.model.EmbeddingProvider
import java.nio.file.Path

data class ImageBenchmarkOutcome(
    val embedding: FloatArray,
    val evidencePath: Path,
)

class ImageEncodingBenchmark(
    private val provider: EmbeddingProvider,
    private val recorder: EvidenceRecorder,
) {
    fun measure(
        sampleIndex: Int,
        caseId: String,
        bitmapLoader: () -> Bitmap,
    ): ImageBenchmarkOutcome {
        recorder.start(caseId)
        var bitmap: Bitmap? = null
        try {
            bitmap = bitmapLoader()
            val embedding = provider.embedImage(bitmap)
            val path = recorder.stop(
                EvidenceResult(
                    sampleIndex = sampleIndex,
                    caseId = caseId,
                    metric = "image.encode.latency",
                    metricType = "latency",
                    unit = "ms",
                    value = null,
                    success = true,
                    errorCode = null,
                )
            )
            return ImageBenchmarkOutcome(embedding, path)
        } catch (error: Exception) {
            try {
                recorder.stop(
                    EvidenceResult(
                        sampleIndex = sampleIndex,
                        caseId = caseId,
                        metric = "image.encode.latency",
                        metricType = "latency",
                        unit = "ms",
                        value = null,
                        success = false,
                        errorCode = "IMAGE_ENCODE_FAILED",
                    )
                )
            } catch (evidenceError: Exception) {
                error.addSuppressed(evidenceError)
            }
            throw error
        } finally {
            bitmap?.recycle()
        }
    }
}
