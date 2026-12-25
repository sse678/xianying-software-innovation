package com.xianying.beta.data.scan

/**
 * BFD 将素材质量权重定为 0.15 但未定义计算式；原型采用分辨率代理：
 * quality = clamp01(百万像素 / 12)。公式版本化，实测后调整并记录配置哈希。
 */
object QualityScorer {

    private const val FULL_SCORE_MEGAPIXELS = 12.0

    fun score(width: Int, height: Int): Float {
        if (width <= 0 || height <= 0) return 0f
        val megapixels = width.toLong() * height.toLong() / 1_000_000.0
        return (megapixels / FULL_SCORE_MEGAPIXELS).coerceIn(0.0, 1.0).toFloat()
    }
}
