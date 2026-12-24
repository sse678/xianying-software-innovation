package com.xianying.g0.model

import android.graphics.Bitmap

interface EmbeddingProvider {
    fun embedImage(bitmap: Bitmap): FloatArray
    fun embedText(prompt: String): FloatArray
}

interface CachedPromptLookup {
    fun lookup(themeKey: String): FloatArray
    fun prompt(themeKey: String): String?
}

class CachedPromptProvider private constructor(
    private val entries: Map<String, Entry>,
) : CachedPromptLookup {
    private data class Entry(val prompt: String, val vector: FloatArray)

    override fun lookup(themeKey: String): FloatArray {
        val entry = entries[themeKey]
            ?: throw IllegalArgumentException("unsupported cached theme")
        return entry.vector.copyOf()
    }

    override fun prompt(themeKey: String): String? = entries[themeKey]?.prompt

    companion object {
        fun fromJson(json: String): CachedPromptProvider {
            val entryPattern = Regex(
                """"([a-z_]+)":\{"prompt":"([^"]+)","vector":\[([^\]]+)]}"""
            )
            val entries = entryPattern.findAll(json).associate { match ->
                val key = match.groupValues[1]
                val prompt = match.groupValues[2]
                val vector = match.groupValues[3].split(',').map { it.toFloat() }.toFloatArray()
                require(vector.size == 512) { "cached vector must contain 512 values" }
                require(norm(vector).let { kotlin.math.abs(it - 1.0) <= 1e-3 }) {
                    "cached vector must be L2 normalized"
                }
                key to Entry(prompt, vector)
            }
            require(entries.isNotEmpty()) { "no cached prompt vectors found" }
            return CachedPromptProvider(entries)
        }

        private fun norm(vector: FloatArray): Double =
            kotlin.math.sqrt(vector.sumOf { (it * it).toDouble() })
    }
}
