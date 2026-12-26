package com.xianying.g0

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Bundle
import com.xianying.g0.bench.AssetVector
import com.xianying.g0.bench.PerformanceIndex
import com.xianying.g0.model.OnnxMobileClipProvider
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import kotlin.math.max

/**
 * Builds the G0-03 performance index from the C1 authorized corpus using the
 * real ONNX image tower. Synthetic vectors are prohibited: a missing corpus
 * directory or insufficient media samples fails the benchmark explicitly.
 *
 * Encoded vectors are cached once outside the measured cold-start window so
 * cold latency covers model load + index load + query, not 520 image encodes.
 * The cache is bound to corpusSha + modelSha + configSha and rebuilt when any
 * of them changes; concurrent callers are serialized.
 */
object G0BenchmarkAssets {
    private const val MAX_DECODE_DIMENSION = 1024
    private const val CACHE_FILE_NAME = "g0-c1-perf-vectors.bin"
    private const val CACHE_MAGIC = "G0C1VEC2"
    private const val MIN_IMAGE_SAMPLES = 100
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png")
    private val VIDEO_EXTENSIONS = setOf("mp4", "mov", "m4v")
    private val MEDIA_EXTENSIONS = IMAGE_EXTENSIONS + VIDEO_EXTENSIONS
    private val SHA256_PATTERN = Regex("^[0-9a-f]{64}$")
    private val RUN_ID_PATTERN = Regex("^[A-Za-z0-9._-]{1,64}$")

    fun resolveRunId(arguments: Bundle, defaultPrefix: String): String {
        val provided = arguments.getString("runId")
        if (provided != null) {
            require(provided.matches(RUN_ID_PATTERN)) {
                "instrumentation runId must match [A-Za-z0-9._-]{1,64}"
            }
            return provided
        }
        return "$defaultPrefix-${System.currentTimeMillis()}"
    }

    fun requireCorpusDir(arguments: Bundle): File {
        val path = requireNotNull(arguments.getString("corpusDir")) {
            "required instrumentation argument 'corpusDir' missing: C1 authorized corpus is mandatory for G0-03"
        }
        return File(path)
    }

    @Synchronized
    fun ensureIndexCache(
        context: Context,
        corpusDir: File,
        corpusSha: String,
        modelSha: String,
        configSha: String,
    ): File {
        requireHashes(corpusSha, modelSha, configSha)
        val cache = File(context.cacheDir, CACHE_FILE_NAME)
        if (isCacheValid(cache, corpusSha, modelSha, configSha)) return cache
        val vectors = OnnxMobileClipProvider.fromAssets(context).use { provider ->
            load(corpusDir, provider)
        }
        val temporary = File(context.cacheDir, "$CACHE_FILE_NAME.${UUID.randomUUID()}.tmp")
        try {
            DataOutputStream(FileOutputStream(temporary)).use { output ->
                output.writeUTF(CACHE_MAGIC)
                output.writeUTF(corpusSha)
                output.writeUTF(modelSha)
                output.writeUTF(configSha)
                output.writeInt(vectors.size)
                output.writeInt(PerformanceIndex.MODEL_EMBEDDING_DIMENSION)
                vectors.forEach { asset ->
                    output.writeUTF(asset.assetId)
                    asset.vector.forEach { value -> output.writeFloat(value) }
                }
            }
            check(temporary.renameTo(cache)) { "unable to publish G0-03 index cache" }
        } finally {
            temporary.delete()
        }
        return cache
    }

    fun loadCachedVectors(
        cache: File,
        corpusSha: String,
        modelSha: String,
        configSha: String,
    ): List<AssetVector> {
        requireHashes(corpusSha, modelSha, configSha)
        require(cache.isFile) { "G0-03 index cache is not available" }
        DataInputStream(FileInputStream(cache)).use { input ->
            require(input.readUTF() == CACHE_MAGIC) { "invalid G0-03 index cache" }
            require(input.readUTF() == corpusSha) { "G0-03 index cache corpusSha mismatch" }
            require(input.readUTF() == modelSha) { "G0-03 index cache modelSha mismatch" }
            require(input.readUTF() == configSha) { "G0-03 index cache configSha mismatch" }
            val count = input.readInt()
            val dimension = input.readInt()
            require(count == PerformanceIndex.REQUIRED_ASSET_COUNT) {
                "G0-03 index cache must contain ${PerformanceIndex.REQUIRED_ASSET_COUNT} assets"
            }
            require(dimension == PerformanceIndex.MODEL_EMBEDDING_DIMENSION) {
                "G0-03 index cache dimension must equal ${PerformanceIndex.MODEL_EMBEDDING_DIMENSION}"
            }
            return List(count) { index ->
                val assetId = input.readUTF()
                val vector = FloatArray(dimension) { input.readFloat() }
                AssetVector(assetId, vector, 1f, 0.8f)
            }
        }
    }

    private fun requireHashes(vararg hashes: String) {
        hashes.forEach { value ->
            require(value.matches(SHA256_PATTERN)) {
                "G0-03 corpus/model/config hashes must be 64 lowercase hex characters"
            }
        }
    }

    private fun isCacheValid(
        cache: File,
        corpusSha: String,
        modelSha: String,
        configSha: String,
    ): Boolean =
        try {
            loadCachedVectors(cache, corpusSha, modelSha, configSha).size == PerformanceIndex.REQUIRED_ASSET_COUNT
        } catch (_: Exception) {
            false
        }

    fun load(corpusDir: File, provider: OnnxMobileClipProvider): List<AssetVector> {
        require(corpusDir.isDirectory) { "C1 corpus directory is not available" }
        val files = corpusDir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in MEDIA_EXTENSIONS }
            ?.sortedBy { it.name }
            ?: emptyList()
        require(files.size >= PerformanceIndex.REQUIRED_ASSET_COUNT) {
            "C1 corpus contains ${files.size} media files, requires ${PerformanceIndex.REQUIRED_ASSET_COUNT}"
        }
        return files.take(PerformanceIndex.REQUIRED_ASSET_COUNT).mapIndexed { index, file ->
            val bitmap = decodeFrame(file)
                ?: error("unable to decode C1 media sample #$index")
            try {
                val vector = provider.embedImage(bitmap)
                require(vector.size == PerformanceIndex.MODEL_EMBEDDING_DIMENSION) {
                    "image embedding dimension must equal ${PerformanceIndex.MODEL_EMBEDDING_DIMENSION}"
                }
                AssetVector(
                    assetId = "c1-%04d".format(index + 1),
                    vector = vector,
                    timeScore = 1f,
                    qualityScore = 0.8f,
                )
            } finally {
                bitmap.recycle()
            }
        }
    }

    /** Real C1 photo files used by the G0-03 image encoding benchmark. */
    fun imageFiles(corpusDir: File, minimumCount: Int = MIN_IMAGE_SAMPLES): List<File> {
        require(corpusDir.isDirectory) { "C1 corpus directory is not available" }
        val files = corpusDir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in IMAGE_EXTENSIONS }
            ?.sortedBy { it.name }
            ?: emptyList()
        require(files.size >= minimumCount) {
            "C1 corpus contains ${files.size} photos, requires at least $minimumCount real photos"
        }
        return files
    }

    fun decodeBitmap(file: File): Bitmap =
        decodeImage(file) ?: error("unable to decode C1 photo")

    private fun decodeFrame(file: File): Bitmap? =
        if (file.extension.lowercase() in IMAGE_EXTENSIONS) {
            decodeImage(file)
        } else {
            decodeVideoFrame(file)
        }

    private fun decodeImage(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val scale = max(bounds.outWidth, bounds.outHeight).toFloat() / MAX_DECODE_DIMENSION
        val options = BitmapFactory.Options().apply {
            inSampleSize = if (scale > 1f) scale.toInt().coerceAtLeast(1) else 1
        }
        return BitmapFactory.decodeFile(file.absolutePath, options)
    }

    private fun decodeVideoFrame(file: File): Bitmap? =
        MediaMetadataRetriever().use { retriever ->
            retriever.setDataSource(file.absolutePath)
            retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        }
}
