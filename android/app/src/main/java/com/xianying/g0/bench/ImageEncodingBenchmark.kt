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
        val bitmap = bitmapLoader()
        val embedding = try {
            provider.embedImage(bitmap)
        } finally {
            bitmap.recycle()
        }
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
    }
}
