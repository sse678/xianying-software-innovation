package com.xianying.beta.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Amber = Color(0xFFE8B04B)
private val AmberDim = Color(0xFF8A6A2F)
private val Ink = Color(0xFF121110)
private val InkSurface = Color(0xFF1C1A18)
private val InkVariant = Color(0xFF2A2724)
private val Paper = Color(0xFFF2EDE4)

private val XianyingColors = darkColorScheme(
    primary = Amber,
    onPrimary = Ink,
    secondary = AmberDim,
    onSecondary = Paper,
    background = Ink,
    onBackground = Paper,
    surface = InkSurface,
    onSurface = Paper,
    surfaceVariant = InkVariant,
    onSurfaceVariant = Color(0xFFC9C2B6),
    error = Color(0xFFCF6679),
)

/** 显影 Beta 主题：暗色电影感，琥珀点缀。 */
@Composable
fun XianyingTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = XianyingColors, content = content)
}
