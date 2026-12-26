package com.xianying.beta.domain.intent

import com.xianying.beta.domain.model.IntentSpec
import com.xianying.beta.domain.model.IntentStyle
import com.xianying.beta.domain.model.IntentTheme
import com.xianying.beta.domain.model.ParseStatus
import com.xianying.beta.domain.model.TimeRange
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class IntentParser {
    private val styleAliases = linkedMapOf(
        IntentStyle.WARM_REVIEW to listOf("温暖", "温情", "回顾"),
        IntentStyle.GROWTH_RECORD to listOf("成长", "记录"),
        IntentStyle.LIGHT to listOf("轻快", "活泼"),
        IntentStyle.CONCISE to listOf("简洁", "简短", "短一点"),
    )

    fun parse(rawText: String, nowMs: Long): IntentSpec {
        val text = rawText.trim()
        if (text.isEmpty()) {
            return IntentSpec(
                rawText = rawText,
                status = ParseStatus.UNSUPPORTED,
                theme = null,
                timeRange = null,
                objects = emptyList(),
                style = null,
                prompts = emptyList(),
                missingFields = listOf("theme", "time", "objects"),
            )
        }
        val today = Instant.ofEpochMilli(nowMs).atZone(ZoneOffset.UTC).toLocalDate()
        val theme = detectTheme(text)
        val timeRange = detectTime(text, today)
        val objects = ConceptDictionary.objectConcepts().keys
            .filter { text.contains(it) }
            .sortedBy { text.indexOf(it) }
        val style = detectStyle(text)
        val status = when {
            theme != null -> ParseStatus.FULL
            timeRange != null || objects.isNotEmpty() -> ParseStatus.PARTIAL
            else -> ParseStatus.UNSUPPORTED
        }
        val objectPrompts = objects.map { "a photo of ${ConceptDictionary.objectConcepts().getValue(it)}" }
        val prompts = when {
            theme != null && status == ParseStatus.FULL ->
                ConceptDictionary.themePrompts(theme) + objectPrompts
            // 生活化物体/场景兜底：缺少主题仍如实标 PARTIAL，但给出纯视觉 prompt 供检索使用；
            // 纯时间输入无 objects，不伪造 prompts。timeRange 不写入 prompt，由检索阶段过滤。
            status == ParseStatus.PARTIAL && objectPrompts.isNotEmpty() -> objectPrompts
            else -> emptyList()
        }
        val missing = when (status) {
            ParseStatus.FULL -> emptyList()
            ParseStatus.PARTIAL -> listOf("theme")
            ParseStatus.UNSUPPORTED -> listOf("theme", "time", "objects")
        }
        return IntentSpec(
            rawText = rawText,
            status = status,
            theme = theme,
            timeRange = timeRange,
            objects = objects,
            style = style,
            prompts = prompts,
            missingFields = missing,
        )
    }

    private fun detectTheme(text: String): IntentTheme? =
        IntentTheme.entries
            .mapNotNull { theme ->
                val index = ConceptDictionary.themeAliases(theme)
                    .map { text.indexOf(it) }
                    .filter { it >= 0 }
                    .minOrNull() ?: return@mapNotNull null
                theme to index
            }
            .sortedWith(compareBy({ it.second }, { it.first.ordinal }))
            .firstOrNull()?.first

    private fun detectStyle(text: String): IntentStyle? =
        styleAliases.entries
            .mapNotNull { (style, words) ->
                val index = words.map { text.indexOf(it) }.filter { it >= 0 }.minOrNull()
                    ?: return@mapNotNull null
                style to index
            }
            .sortedWith(compareBy({ it.second }, { it.first.ordinal }))
            .firstOrNull()?.first

    private fun detectTime(text: String, today: LocalDate): TimeRange? {
        val explicitYear = Regex("(20\\d{2})\\s*年").find(text)?.groupValues?.get(1)?.toInt()
        val relativeYear = when {
            text.contains("去年") -> today.year - 1
            text.contains("前年") -> today.year - 2
            text.contains("今年") -> today.year
            else -> null
        }
        val year = explicitYear ?: relativeYear
        val season = listOf("春" to 3, "夏" to 6, "秋" to 9, "冬" to 12)
            .firstOrNull { text.contains(it.first) }
        val month = Regex("(\\d{1,2})\\s*月").find(text)
            ?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..12 }
        val semester = when {
            text.contains("上学期") -> 9
            text.contains("下学期") -> 2
            else -> null
        }
        return when {
            season != null -> {
                val resolvedYear = year ?: recentYear(season.second, today)
                val start = LocalDate.of(resolvedYear, season.second, 1)
                val end = start.plusMonths(3)
                TimeRange(start.utcMs(), end.utcMs(), "${resolvedYear}年${season.first}")
            }
            month != null -> {
                val resolvedYear = year ?: recentYear(month, today)
                val start = LocalDate.of(resolvedYear, month, 1)
                TimeRange(start.utcMs(), start.plusMonths(1).utcMs(), "${resolvedYear}年${month}月")
            }
            semester != null -> {
                val resolvedYear = year ?: recentYear(semester, today)
                val start = LocalDate.of(resolvedYear, semester, 1)
                val end = if (semester == 9) start.plusMonths(5) else start.plusMonths(6)
                val name = if (semester == 9) "上学期" else "下学期"
                TimeRange(start.utcMs(), end.utcMs(), "${resolvedYear}年$name")
            }
            year != null -> {
                val start = LocalDate.of(year, 1, 1)
                TimeRange(start.utcMs(), start.plusYears(1).utcMs(), "${year}年")
            }
            else -> null
        }
    }

    private fun recentYear(startMonth: Int, today: LocalDate): Int =
        if (startMonth <= today.monthValue) today.year else today.year - 1

    private fun LocalDate.utcMs(): Long =
        atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
}
