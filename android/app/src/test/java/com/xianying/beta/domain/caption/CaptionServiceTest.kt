package com.xianying.beta.domain.caption

import com.xianying.beta.domain.model.CaptionEvidence
import com.xianying.beta.domain.model.EvidenceSourceType
import com.xianying.beta.domain.model.EvidenceStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionServiceTest {
    private val service = CaptionService()

    private fun fact(text: String, status: EvidenceStatus = EvidenceStatus.CONFIRMED) =
        CaptionEvidence(EvidenceSourceType.LOCAL_METADATA, "m-$text", text, status)

    @Test
    fun noEvidenceProducesNull() {
        assertNull(service.buildCaption(emptyList()))
    }

    @Test
    fun pendingOnlyProducesNull() {
        assertNull(service.buildCaption(listOf(fact("待确认", EvidenceStatus.PENDING))))
    }

    @Test
    fun onlyConfirmedFactsUsed() {
        val caption = service.buildCaption(
            listOf(fact("2024年夏天"), fact("模型猜测", EvidenceStatus.PENDING), fact("青岛海边")),
        )
        assertEquals("2024年夏天，青岛海边", caption!!.text)
        assertTrue(caption.evidence.all { it.status == EvidenceStatus.CONFIRMED })
        assertEquals(2, caption.evidence.size)
    }

    @Test
    fun overlongFactSkippedNotTruncated() {
        val long = "长".repeat(25)
        val caption = service.buildCaption(listOf(fact(long), fact("青岛海边")))
        assertEquals("青岛海边", caption!!.text)
        assertNull(service.buildCaption(listOf(fact(long))))
    }

    @Test
    fun joinedCaptionNeverExceedsLimit() {
        val caption = service.buildCaption(
            listOf(fact("二〇二四年夏天毕业旅行"), fact("青岛海边看日出"), fact("和室友一起")),
        )
        assertTrue(caption!!.text.length <= 24)
        assertTrue(caption.text.startsWith("二〇二四年夏天毕业旅行"))
    }

    @Test
    fun duplicateFactsDeduplicated() {
        val caption = service.buildCaption(listOf(fact("青岛海边"), fact("青岛海边")))
        assertEquals("青岛海边", caption!!.text)
        assertEquals(1, caption.evidence.size)
    }

    @Test
    fun blankFactsIgnored() {
        assertNull(service.buildCaption(listOf(fact("   "), fact(""))))
    }
}
