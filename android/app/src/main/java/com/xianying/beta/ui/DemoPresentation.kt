package com.xianying.beta.ui

import com.xianying.beta.data.db.AssetEntity
import com.xianying.beta.domain.model.Caption
import com.xianying.beta.domain.model.EditDecisionList
import com.xianying.beta.domain.model.EvidenceSourceType
import com.xianying.beta.domain.model.Shot
import com.xianying.beta.domain.model.ShotRole
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 纯 Kotlin 展示策略（不依赖 Compose / Android Context，便于 JVM 单测）。 */

fun shotRoleText(role: ShotRole): String = when (role) {
    ShotRole.OPENING -> "开场"
    ShotRole.SETUP -> "铺垫"
    ShotRole.DEVELOPMENT -> "发展"
    ShotRole.CLIMAX -> "高潮"
    ShotRole.CLOSING -> "收尾"
}

fun evidenceSourceLabel(source: EvidenceSourceType): String = when (source) {
    EvidenceSourceType.USER_INPUT -> "用户输入"
    EvidenceSourceType.LOCAL_METADATA -> "本地元数据（拍摄日期）"
    EvidenceSourceType.EVENT_TAG -> "事件标签"
    EvidenceSourceType.MODEL_SUGGESTION -> "模型建议"
}

/** 字幕来源中文标签（多来源去重后拼接）。 */
fun captionSourceLabel(caption: Caption?): String {
    if (caption == null) return "无"
    val labels = caption.evidence.map { evidenceSourceLabel(it.sourceType) }.distinct()
    return if (labels.isEmpty()) "未知来源" else labels.joinToString("、")
}

data class ShotCaptionEvidenceRow(
    val shotOrder: Int,
    val shotLabel: String,
    val captionText: String,
    val sourceLabel: String,
) {
    val displayLine: String get() = "$shotLabel：$captionText ｜ 来源：$sourceLabel"
}

/** 预览页字幕证据栏只读行；无字幕时明确显示「无字幕」。 */
fun shotCaptionEvidenceRows(edl: EditDecisionList?): List<ShotCaptionEvidenceRow> =
    edl?.shots.orEmpty().sortedBy { it.order }.map { shot ->
        ShotCaptionEvidenceRow(
            shotOrder = shot.order,
            shotLabel = "镜头 ${shot.order + 1}",
            captionText = shot.caption?.text?.takeIf { it.isNotBlank() } ?: "无字幕",
            sourceLabel = captionSourceLabel(shot.caption),
        )
    }

/** 当前脚本修订是否尚未体现在已导出成片里（无成片时 currentRevision > 0 即为待渲染）。 */
fun hasPendingRevision(currentRevision: Long, latestOutputRevision: Long?): Boolean =
    currentRevision > (latestOutputRevision ?: 0L)

fun renderButtonLabel(currentRevision: Long, latestOutputRevision: Long?): String =
    if (hasPendingRevision(currentRevision, latestOutputRevision) && latestOutputRevision != null) {
        "生成新版本（仅重渲改动镜头）"
    } else {
        "渲染并导出"
    }

private val factDateFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

private fun formatAssetTime(dateMs: Long): String =
    Instant.ofEpochMilli(dateMs).atZone(ZoneId.systemDefault()).format(factDateFormat)

/**
 * 镜头可核实事实列表。
 * 注意：AnchorPlanner 的 reasons（检索相关度等）目前仅在内存计算、未持久化到 DB；
 * anchor reasons 持久化属于后续项（需改 schema，本需求不改）。此处绝不编造相关度数字。
 */
fun shotFactReasons(shot: Shot, asset: AssetEntity?): List<String> {
    val facts = mutableListOf(
        "叙事角色：${shotRoleText(shot.role)}，镜头时长 ${String.format(Locale.ROOT, "%.1f", shot.durationMs / 1000.0)} 秒",
    )
    if (asset == null) {
        facts.add("素材记录缺失（assetId=${shot.assetId}）")
    } else {
        facts.add("素材拍摄时间：${formatAssetTime(asset.dateMs)}")
        facts.add("所属事件：${asset.eventId ?: "未分配事件"}")
        val quality = String.format(Locale.ROOT, "%.2f", asset.qualityScore)
        val sizeText = if (asset.width > 0 && asset.height > 0) "，尺寸 ${asset.width}×${asset.height}" else ""
        facts.add("画质评分：$quality$sizeText")
    }
    facts.add("字幕来源：${captionSourceLabel(shot.caption)}")
    return facts
}
