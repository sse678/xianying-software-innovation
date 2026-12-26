package com.xianying.g0.bench

import java.util.Random
import kotlin.math.sqrt

class AssetVector(
    val assetId: String,
    vector: FloatArray,
    val timeScore: Float,
    val qualityScore: Float,
) {
    private val storedVector = vector.copyOf()

    val vector: FloatArray
        get() = storedVector.copyOf()

    fun copy(
        assetId: String = this.assetId,
        vector: FloatArray = this.vector,
        timeScore: Float = this.timeScore,
        qualityScore: Float = this.qualityScore,
    ): AssetVector = AssetVector(assetId, vector, timeScore, qualityScore)
}

class IndexedVector(
    val recordId: String,
    val sourceAssetId: String,
    vector: FloatArray,
    val timeScore: Float,
    val qualityScore: Float,
) {
    private val storedVector = vector.copyOf()

    val vector: FloatArray
        get() = storedVector.copyOf()

    val dimension: Int
        get() = storedVector.size

    fun dot(other: FloatArray): Float {
        require(other.size == storedVector.size) { "vector dimensions differ" }
        var value = 0f
        for (index in storedVector.indices) {
            value += storedVector[index] * other[index]
        }
        return value
    }
}

object PerformanceIndex {
    const val REQUIRED_ASSET_COUNT = 520
    const val REQUIRED_RECORD_COUNT = 10_000
    const val SHUFFLE_SEED = 20261223L
    const val MODEL_EMBEDDING_DIMENSION = 512

    fun build(baseVectors: List<AssetVector>): List<IndexedVector> {
        require(baseVectors.size == REQUIRED_ASSET_COUNT) {
            "performance index requires exactly $REQUIRED_ASSET_COUNT assets"
        }
        require(baseVectors.map { it.assetId }.toSet().size == REQUIRED_ASSET_COUNT) {
            "asset IDs must be unique"
        }
        val dimension = baseVectors.first().vector.size
        require(dimension == MODEL_EMBEDDING_DIMENSION) {
            "index vector dimension must equal model embedding dimension $MODEL_EMBEDDING_DIMENSION, got $dimension"
        }
        baseVectors.forEach { asset ->
            require(asset.vector.size == dimension) { "all vectors must share one dimension" }
            require(isUnitVector(asset.vector)) { "base vectors must be L2 normalized" }
            require(asset.timeScore.isFinite() && asset.timeScore in 0f..1f) {
                "timeScore must be finite and within 0..1"
            }
            require(asset.qualityScore.isFinite() && asset.qualityScore in 0f..1f) {
                "qualityScore must be finite and within 0..1"
            }
        }

        val records = ArrayList<IndexedVector>(REQUIRED_RECORD_COUNT)
        baseVectors.forEachIndexed { index, asset ->
            val copies = if (index < 120) 20 else 19
            repeat(copies) { copyIndex ->
                records += IndexedVector(
                    recordId = "${asset.assetId}#${copyIndex + 1}",
                    sourceAssetId = asset.assetId,
                    vector = asset.vector,
                    timeScore = asset.timeScore,
                    qualityScore = asset.qualityScore,
                )
            }
        }
        check(records.size == REQUIRED_RECORD_COUNT)
        java.util.Collections.shuffle(records, Random(SHUFFLE_SEED))
        return records
    }

    private fun isUnitVector(vector: FloatArray): Boolean {
        val normSquared = vector.sumOf { (it * it).toDouble() }
        return normSquared.isFinite() &&
            kotlin.math.abs(sqrt(normSquared) - 1.0) <= 1e-4
    }
}
