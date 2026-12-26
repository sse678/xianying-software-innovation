package com.xianying.beta.domain.intent

import com.xianying.beta.domain.model.IntentStyle
import com.xianying.beta.domain.model.IntentTheme
import com.xianying.beta.domain.model.ParseStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class IntentParserTest {
    private val parser = IntentParser()
    private val nowMs = Instant.parse("2026-12-25T00:00:00Z").toEpochMilli()

    private fun utcMs(year: Int, month: Int, day: Int): Long =
        LocalDate.of(year, month, day).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    @Test
    fun travelIntentWithTimeAndObjectIsFullyRecognized() {
        val spec = parser.parse("想去年的海边旅行", nowMs)
        assertEquals(ParseStatus.FULL, spec.status)
        assertEquals(IntentTheme.TRAVEL, spec.theme)
        assertNotNull(spec.timeRange)
        assertEquals(utcMs(2025, 1, 1), spec.timeRange!!.startMs)
        assertEquals(utcMs(2026, 1, 1), spec.timeRange!!.endMs)
        assertTrue(spec.objects.contains("海边"))
        assertTrue(spec.prompts.isNotEmpty())
        assertTrue(spec.prompts.all { it.all { c -> c.code < 128 } })
    }

    @Test
    fun allSixThemesAreRecognizedFromAliases() {
        val cases = mapOf(
            "毕业那天的照片" to IntentTheme.GRADUATION,
            "和朋友们的友情岁月" to IntentTheme.FRIENDSHIP,
            "校园生活记录" to IntentTheme.CAMPUS_LIFE,
            "第一次上台演出" to IntentTheme.FIRST_EXPERIENCE,
            "这些年的兴趣变化" to IntentTheme.INTEREST_CHANGE,
            "夏天的出游" to IntentTheme.TRAVEL,
        )
        cases.forEach { (text, theme) ->
            val spec = parser.parse(text, nowMs)
            assertEquals("theme for: $text", theme, spec.theme)
            assertEquals(ParseStatus.FULL, spec.status)
        }
    }

    @Test
    fun explicitYearAndSeasonResolveToUtcRange() {
        val spec = parser.parse("2024年夏天的旅行", nowMs)
        val range = spec.timeRange!!
        assertEquals(utcMs(2024, 6, 1), range.startMs)
        assertEquals(utcMs(2024, 9, 1), range.endMs)
    }

    @Test
    fun winterSpansIntoNextYear() {
        val spec = parser.parse("2024年冬天的旅行", nowMs)
        val range = spec.timeRange!!
        assertEquals(utcMs(2024, 12, 1), range.startMs)
        assertEquals(utcMs(2025, 3, 1), range.endMs)
    }

    @Test
    fun monthWithoutYearUsesMostRecentOccurrence() {
        val spec = parser.parse("3月的旅行", nowMs)
        val range = spec.timeRange!!
        assertEquals(utcMs(2026, 3, 1), range.startMs)
        assertEquals(utcMs(2026, 4, 1), range.endMs)
    }

    @Test
    fun semesterResolvesToAcademicWindow() {
        val spec = parser.parse("2024年上学期的校园生活", nowMs)
        val range = spec.timeRange!!
        assertEquals(utcMs(2024, 9, 1), range.startMs)
        assertEquals(utcMs(2025, 2, 1), range.endMs)
    }

    @Test
    fun timeOnlyInputIsPartialAndAsksForTheme() {
        val spec = parser.parse("去年3月", nowMs)
        assertEquals(ParseStatus.PARTIAL, spec.status)
        assertNull(spec.theme)
        assertNotNull(spec.timeRange)
        assertTrue(spec.missingFields.contains("theme"))
        assertTrue(spec.prompts.isEmpty())
    }

    @Test
    fun objectOnlyInputIsPartial() {
        val spec = parser.parse("海边和日落", nowMs)
        assertEquals(ParseStatus.PARTIAL, spec.status)
        assertTrue(spec.objects.contains("海边"))
        assertTrue(spec.objects.contains("日落"))
    }

    @Test
    fun seasideSunsetWithoutThemeGetsObjectPromptsButStaysPartial() {
        val spec = parser.parse("海边日落", nowMs)
        assertEquals(ParseStatus.PARTIAL, spec.status)
        assertTrue(spec.missingFields.contains("theme"))
        assertTrue(spec.prompts.isNotEmpty())
        assertTrue(spec.prompts.any { it.contains("beach") || it.contains("sea") })
        assertTrue(spec.prompts.any { it.contains("sunset") })
        assertTrue(spec.prompts.all { prompt -> prompt.all { c -> c.code < 128 } })
    }

    @Test
    fun catOnlyInputGetsCatPrompt() {
        val spec = parser.parse("猫", nowMs)
        assertEquals(ParseStatus.PARTIAL, spec.status)
        assertEquals(listOf("theme"), spec.missingFields)
        assertTrue(spec.prompts.contains("a photo of cat"))
    }

    @Test
    fun travelWithSeasideSunsetIsFullAndCombinesThemeAndObjectPrompts() {
        val spec = parser.parse("旅行 海边日落", nowMs)
        assertEquals(ParseStatus.FULL, spec.status)
        assertTrue(spec.missingFields.isEmpty())
        ConceptDictionary.themePrompts(IntentTheme.TRAVEL).forEach { themePrompt ->
            assertTrue("expected theme prompt $themePrompt in ${spec.prompts}", spec.prompts.contains(themePrompt))
        }
        assertTrue(spec.prompts.any { it.contains("beach") || it.contains("sea") })
        assertTrue(spec.prompts.any { it.contains("sunset") })
    }

    @Test
    fun pureTimeWithoutThemeOrObjectsNeverFabricatesPrompts() {
        val relative = parser.parse("上个月", nowMs)
        assertEquals(ParseStatus.UNSUPPORTED, relative.status)
        assertTrue(relative.prompts.isEmpty())
        val explicit = parser.parse("去年3月", nowMs)
        assertEquals(ParseStatus.PARTIAL, explicit.status)
        assertTrue(explicit.prompts.isEmpty())
    }

    @Test
    fun unrecognizedInputIsUnsupportedAndStopsPlanning() {
        val spec = parser.parse("随便来一个", nowMs)
        assertEquals(ParseStatus.UNSUPPORTED, spec.status)
        assertTrue(spec.prompts.isEmpty())
        assertNull(spec.theme)
    }

    @Test
    fun blankInputIsUnsupported() {
        assertEquals(ParseStatus.UNSUPPORTED, parser.parse("   ", nowMs).status)
    }

    @Test
    fun styleKeywordsAreRecognized() {
        assertEquals(IntentStyle.LIGHT, parser.parse("轻快一点的旅行", nowMs).style)
        assertEquals(IntentStyle.CONCISE, parser.parse("简洁的毕业回顾", nowMs).style)
        assertEquals(IntentStyle.WARM_REVIEW, parser.parse("温暖的友情", nowMs).style)
        assertEquals(IntentStyle.GROWTH_RECORD, parser.parse("成长记录：兴趣", nowMs).style)
    }

    @Test
    fun parsingIsDeterministic() {
        val first = parser.parse("去年夏天和朋友的旅行", nowMs)
        val second = parser.parse("去年夏天和朋友的旅行", nowMs)
        assertEquals(first, second)
    }
}
