package com.xianying.beta.domain.edl

import com.xianying.beta.domain.model.EdlSource
import com.xianying.beta.domain.model.EdlViolation
import com.xianying.beta.domain.model.EditDecisionList
import com.xianying.beta.domain.model.EvidenceStatus
import com.xianying.beta.domain.model.MediaAsset
import com.xianying.beta.domain.model.OutputSpec
import com.xianying.beta.domain.model.ShotRole

sealed class EdlValidationResult {
    data class Valid(val edl: EditDecisionList) : EdlValidationResult()
    data class Failed(val violations: List<EdlViolation>) : EdlValidationResult()
}

class EdlValidator {

    fun validate(edl: EditDecisionList, assets: List<MediaAsset>): List<EdlViolation> {
        val violations = mutableListOf<EdlViolation>()
        fun add(code: String, message: String) { violations.add(EdlViolation(code, message)) }
        val shots = edl.shots
        val assetById = assets.associateBy { it.id }

        if (shots.size !in MIN_SHOTS..MAX_SHOTS) add("SHOT_COUNT", "镜头数量须在6到12之间")
        val total = shots.sumOf { it.durationMs }
        if (total !in MIN_TOTAL_MS..MAX_TOTAL_MS) add("TOTAL_DURATION", "总时长须在25到35秒之间")
        if (shots.any { it.durationMs !in MIN_SHOT_MS..MAX_SHOT_MS }) add("SHOT_DURATION", "单镜时长须在1到8秒之间")
        if (shots.any { it.inMs < 0 || it.outMs - it.inMs != it.durationMs }) add("SHOT_RANGE", "镜头区间与时长不一致")
        if (shots.map { it.order } != shots.indices.toList()) add("ORDER", "镜头顺序须连续且从零开始")
        if (shots.map { it.assetId }.distinct().size != shots.size) add("DUPLICATE_ASSET", "同一素材不得重复入片")
        if (shots.any { !assetById.containsKey(it.assetId) }) add("UNKNOWN_ASSET", "存在未知素材")

        if (shots.isNotEmpty()) {
            val rolesOk = shots.first().role == ShotRole.OPENING &&
                shots.last().role == ShotRole.CLOSING &&
                shots.count { it.role == ShotRole.OPENING } == 1 &&
                shots.count { it.role == ShotRole.CLOSING } == 1 &&
                shots.any { it.role == ShotRole.CLIMAX }
            if (!rolesOk) add("ROLE_STRUCTURE", "叙事角色结构不完整")
        }

        val perEvent = shots
            .mapNotNull { assetById[it.assetId]?.eventId }
            .groupingBy { it }
            .eachCount()
        if (perEvent.values.any { it > MAX_PER_EVENT }) add("EVENT_LIMIT", "同一事件镜头不得超过3个")

        for (shot in shots) {
            val caption = shot.caption ?: continue
            if (caption.text.length > MAX_CAPTION_LENGTH) add("CAPTION_LENGTH", "字幕不得超过24字")
            if (caption.evidence.isEmpty() || caption.evidence.any { it.status != EvidenceStatus.CONFIRMED }) {
                add("CAPTION_EVIDENCE", "字幕证据须全部确认")
            }
        }

        if (edl.audioPolicyVersion != OutputSpec.AUDIO_POLICY_VERSION) add("AUDIO_POLICY", "音频策略版本不匹配")
        return violations
    }

    fun validateWithFallback(
        primary: EditDecisionList,
        assets: List<MediaAsset>,
        templateProvider: () -> EditDecisionList,
    ): EdlValidationResult {
        val primaryViolations = validate(primary, assets)
        if (primaryViolations.isEmpty()) return EdlValidationResult.Valid(primary)
        if (primary.source == EdlSource.LOCAL_TEMPLATE) return EdlValidationResult.Failed(primaryViolations)
        val template = templateProvider()
        val templateViolations = validate(template, assets)
        return if (templateViolations.isEmpty()) {
            EdlValidationResult.Valid(template)
        } else {
            EdlValidationResult.Failed(templateViolations)
        }
    }

    private companion object {
        const val MIN_SHOTS = 6
        const val MAX_SHOTS = 12
        const val MIN_TOTAL_MS = 25_000L
        const val MAX_TOTAL_MS = 35_000L
        const val MIN_SHOT_MS = 1_000L
        const val MAX_SHOT_MS = 8_000L
        const val MAX_PER_EVENT = 3
        const val MAX_CAPTION_LENGTH = 24
    }
}
