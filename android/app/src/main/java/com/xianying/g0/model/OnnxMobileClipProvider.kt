package com.xianying.g0.model

import android.content.Context
import android.graphics.Bitmap
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.Closeable
import java.io.ByteArrayInputStream
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

class OnnxMobileClipProvider private constructor(
    private val environment: OrtEnvironment,
    private val imageSession: OrtSession,
    private val textSession: OrtSession,
    private val tokenizer: MobileClipTokenizer,
) : EmbeddingProvider, Closeable {
    override fun embedImage(bitmap: Bitmap): FloatArray {
        val input = preprocess(bitmap)
        OnnxTensor.createTensor(
            environment,
            FloatBuffer.wrap(input),
            longArrayOf(1, 3, 256, 256),
        ).use { tensor ->
            imageSession.run(mapOf("pixel_values" to tensor)).use { result ->
                val output = (result.get(0) as OnnxTensor).value as Array<*>
                val values = (output[0] as FloatArray)
                require(values.size == EMBEDDING_DIMENSION) { "unexpected image embedding size" }
                return normalize(values)
            }
        }
    }

    override fun embedText(prompt: String): FloatArray {
        val tokens = tokenizer.encode(prompt)
        OnnxTensor.createTensor(
            environment,
            LongBuffer.wrap(tokens),
            longArrayOf(1, 77),
        ).use { tensor ->
            textSession.run(mapOf("input_ids" to tensor)).use { result ->
                val output = (result.get(0) as OnnxTensor).value as Array<*>
                val values = (output[0] as FloatArray)
                require(values.size == EMBEDDING_DIMENSION) { "unexpected text embedding size" }
                return normalize(values)
            }
        }
    }

    override fun close() {
        imageSession.close()
        textSession.close()
    }

    private fun preprocess(bitmap: Bitmap): FloatArray {
        require(bitmap.width > 0 && bitmap.height > 0) { "bitmap is empty" }
        val scale = max(256f / bitmap.width, 256f / bitmap.height)
        val scaledWidth = (bitmap.width * scale).roundToInt().coerceAtLeast(256)
        val scaledHeight = (bitmap.height * scale).roundToInt().coerceAtLeast(256)
        val scaled = Bitmap.createScaledBitmap(bitmap, scaledWidth, scaledHeight, true)
        val cropped = Bitmap.createBitmap(
            scaled,
            (scaledWidth - 256) / 2,
            (scaledHeight - 256) / 2,
            256,
            256,
        )
        val pixels = IntArray(256 * 256)
        cropped.getPixels(pixels, 0, 256, 0, 0, 256, 256)
        val result = FloatArray(3 * 256 * 256)
        val plane = 256 * 256
        pixels.forEachIndexed { index, color ->
            result[index] = ((color shr 16) and 0xFF) / 255f
            result[plane + index] = ((color shr 8) and 0xFF) / 255f
            result[2 * plane + index] = (color and 0xFF) / 255f
        }
        if (cropped !== scaled) cropped.recycle()
        if (scaled !== bitmap) scaled.recycle()
        return result
    }

    companion object {
        const val EMBEDDING_DIMENSION = 512

        fun fromAssets(
            context: Context,
            imageModel: String = "mobileclip/mobileclip_s0_image_fp32.onnx",
            textModel: String = "mobileclip/mobileclip_s0_text_int8.onnx",
        ): OnnxMobileClipProvider {
            val expectedHashes = runtimeAssetHashes(context)
            val imageBytes = readVerifiedAsset(context, imageModel, expectedHashes)
            val textBytes = readVerifiedAsset(context, textModel, expectedHashes)
            val tokenizerBytes = readVerifiedAsset(
                context,
                "mobileclip/bpe_simple_vocab_16e6.gzip",
                expectedHashes,
            )
            val environment = OrtEnvironment.getEnvironment()
            val options = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(1)
                setInterOpNumThreads(1)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            var imageSession: OrtSession? = null
            var textSession: OrtSession? = null
            try {
                val tokenizer = MobileClipTokenizer(
                    GZIPInputStream(ByteArrayInputStream(tokenizerBytes)),
                    contextLength = 77,
                )
                imageSession = environment.createSession(imageBytes, options)
                textSession = environment.createSession(textBytes, options)
                // imageBytes/textBytes go out of scope on return, releasing the transient byte copies.
                return OnnxMobileClipProvider(
                    environment,
                    imageSession,
                    textSession,
                    tokenizer,
                )
            } catch (error: Throwable) {
                textSession?.close()
                imageSession?.close()
                throw error
            } finally {
                options.close()
            }
        }

        private fun runtimeAssetHashes(context: Context): Map<String, String> {
            val manifest = JSONObject(
                context.assets.open("mobileclip/runtime-assets.json")
                    .bufferedReader()
                    .use { it.readText() },
            )
            val assets = manifest.getJSONObject("assets")
            val hashes = mutableMapOf<String, String>()
            val keys = assets.keys()
            while (keys.hasNext()) {
                val entry = assets.getJSONObject(keys.next())
                val fileName = entry.optString("fileName")
                val sha = entry.optString("sha256")
                if (fileName.isNotEmpty() && sha.matches(Regex("^[0-9a-f]{64}$"))) {
                    hashes[fileName] = sha
                }
            }
            return hashes
        }

        private fun readVerifiedAsset(
            context: Context,
            assetPath: String,
            expectedHashes: Map<String, String>,
        ): ByteArray {
            val fileName = assetPath.substringAfterLast('/')
            val expected = expectedHashes[fileName] ?: error("MODEL_ASSET_UNLISTED: $fileName")
            // Stream first so tampered assets fail without allocating the full byte array on the heap.
            val streamedSha = context.assets.open(assetPath).use { sha256Hex(it) }
            require(streamedSha == expected) { "MODEL_ASSET_HASH_MISMATCH: $fileName" }
            return context.assets.open(assetPath).use { it.readBytes() }
        }

        internal fun sha256Hex(input: java.io.InputStream): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(8 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

private fun normalize(values: FloatArray): FloatArray {
    val norm = sqrt(values.sumOf { (it * it).toDouble() })
    require(norm.isFinite() && norm > 1e-12) { "embedding norm is invalid" }
    return FloatArray(values.size) { (values[it] / norm).toFloat() }
}
