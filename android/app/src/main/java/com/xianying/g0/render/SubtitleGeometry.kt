package com.xianying.g0.render

import kotlin.math.min
import kotlin.math.roundToInt

data class SubtitleLayout(val leftPx: Int, val topPx: Int, val rightPx: Int, val bottomPx: Int, val textSizePx: Float)

object SubtitleGeometry {
    const val SIDE_MARGIN_PX = 48
    const val BOTTOM_MARGIN_PX = 120
    const val MAX_TEXT_SIZE_PX = 44f
    const val MIN_TEXT_SIZE_PX = 28f

    fun layout(textLength: Int, widthPx: Int = SegmentSpec.WIDTH, heightPx: Int = SegmentSpec.HEIGHT): SubtitleLayout {
        require(textLength > 0) { "empty subtitle" }
        val available = widthPx - 2 * SIDE_MARGIN_PX
        val textSize = (available.toFloat() / textLength).coerceIn(MIN_TEXT_SIZE_PX, MAX_TEXT_SIZE_PX)
        val textWidth = min((textLength * textSize).roundToInt(), available)
        val left = (widthPx - textWidth) / 2
        val lineHeight = (textSize * 1.4f).roundToInt()
        val bottom = heightPx - BOTTOM_MARGIN_PX
        return SubtitleLayout(left, bottom - lineHeight, left + textWidth, bottom, textSize)
    }
}
