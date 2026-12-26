package com.xianying.beta.ui

import com.xianying.beta.data.db.AssetEntity
import com.xianying.beta.domain.model.Caption
import com.xianying.beta.domain.model.CaptionEvidence
import com.xianying.beta.domain.model.EditDecisionList
import com.xianying.beta.domain.model.EdlSource
import com.xianying.beta.domain.model.EvidenceSourceType
import com.xianying.beta.domain.model.EvidenceStatus
import com.xianying.beta.domain.model.Shot
import com.xianying.beta.domain.model.ShotRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DemoPresentationPolicyTest {

    private fun evidence(type: EvidenceSourceType) = CaptionEvidence(type, "src-1", "事实", EvidenceStatus.CONFIRMED)

    private fun shot(order: Int, caption: Caption?) = Shot(
        assetId = "a$order",
        inMs = 0L,
        outMs = 3_000L,
        order = order,
        role = if (order == 0) ShotRole.OPENING else ShotRole.DEVELOPMENT,
        durationMs = 3_000L,
        caption = caption,
        cacheKey = "ck$order",
    )

    private fun asset(id: String) = AssetEntity(
        id = id,
        sourceUri = "content://media/$id",
        dateModified = 1_700_000_000L,
        sizeBytes = 100L,
        type = "PHOTO",
        dateMs = 1_700_000_000_000L,
        latitude = null,
        longitude = null,
        qualityScore = 0.87f,
        durationMs = 0L,
        width = 4000,
        height = 3000,
        fingerprint = "fp-$id",
        eventId = "event-42",
        indexState = "INDEXED",
        accessScope = "FULL",
    )

    @Test
    fun everyEvidenceSourceTypeMapsToChineseLabel() {
        val values = EvidenceSourceType.entries
        assertEquals(4, values.size)
        assertEquals("用户输入", evidenceSourceLabel(EvidenceSourceType.USER_INPUT))
        assertEquals("本地元数据（拍摄日期）", evidenceSourceLabel(EvidenceSourceType.LOCAL_METADATA))
        assertEquals("事件标签", evidenceSourceLabel(EvidenceSourceType.EVENT_TAG))
        assertEquals("模型建议", evidenceSourceLabel(EvidenceSourceType.MODEL_SUGGESTION))
        values.forEach { assertTrue(evidenceSourceLabel(it).isNotBlank()) }
    }

    @Test
    fun captionSourceLabelHandlesNullAndMultipleDistinctSources() {
        assertEquals("无", captionSourceLabel(null))
        assertEquals("本地元数据（拍摄日期）", captionSourceLabel(Caption("2023年11月", listOf(evidence(EvidenceSourceType.LOCAL_METADATA)))))
        val multi = Caption(
            "用户文案",
            listOf(
                evidence(EvidenceSourceType.USER_INPUT),
                evidence(EvidenceSourceType.USER_INPUT),
                evidence(EvidenceSourceType.EVENT_TAG),
            ),
        )
        assertEquals("用户输入、事件标签", captionSourceLabel(multi))
    }

    @Test
    fun shotCaptionEvidenceRowsShowPlaceholderForMissingCaption() {
        val edl = EditDecisionList(
            projectId = "p1",
            revision = 3L,
            targetDurationMs = 30_000,
            shots = listOf(
                shot(0, null),
                shot(1, Caption("2023年11月", listOf(evidence(EvidenceSourceType.LOCAL_METADATA)))),
            ),
            source = EdlSource.LOCAL_TEMPLATE,
        )
        val rows = shotCaptionEvidenceRows(edl)
        assertEquals(2, rows.size)
        assertEquals("镜头 1", rows[0].shotLabel)
        assertEquals("无字幕", rows[0].captionText)
        assertTrue(rows[0].displayLine.contains("无字幕"))
        assertEquals("2023年11月", rows[1].captionText)
        assertEquals("本地元数据（拍摄日期）", rows[1].sourceLabel)
        assertTrue(shotCaptionEvidenceRows(null).isEmpty())
    }

    @Test
    fun hasPendingRevisionComparesCurrentRevisionWithLatestOutput() {
        assertTrue(hasPendingRevision(1L, null))
        assertTrue(hasPendingRevision(3L, 2L))
        assertFalse(hasPendingRevision(2L, 2L))
        assertFalse(hasPendingRevision(0L, null))
    }

    @Test
    fun renderButtonLabelOffersNewVersionOnlyWhenReRenderingExistingOutput() {
        assertEquals("渲染并导出", renderButtonLabel(1L, null))
        assertEquals("生成新版本（仅重渲改动镜头）", renderButtonLabel(2L, 1L))
        assertEquals("渲染并导出", renderButtonLabel(2L, 2L))
    }

    @Test
    fun shotFactReasonsUseVerifiableFactsAndNeverFabricateRelevance() {
        val s = shot(0, Caption("2023年11月", listOf(evidence(EvidenceSourceType.LOCAL_METADATA))))
        val facts = shotFactReasons(s, asset(s.assetId))
        val joined = facts.joinToString("\n")
        assertTrue(joined.contains("开场"))
        assertTrue(joined.contains("event-42"))
        assertTrue(joined.contains("0.87"))
        assertTrue(joined.contains("本地元数据（拍摄日期）"))
        assertFalse(joined.contains("相关度"))

        val missing = shotFactReasons(s, null).joinToString("\n")
        assertTrue(missing.contains("素材记录缺失"))
        assertFalse(missing.contains("相关度"))
    }

    @Test
    fun roleLabelsCoverAllRoles() {
        assertEquals("开场", shotRoleText(ShotRole.OPENING))
        assertEquals("铺垫", shotRoleText(ShotRole.SETUP))
        assertEquals("发展", shotRoleText(ShotRole.DEVELOPMENT))
        assertEquals("高潮", shotRoleText(ShotRole.CLIMAX))
        assertEquals("收尾", shotRoleText(ShotRole.CLOSING))
    }
}
