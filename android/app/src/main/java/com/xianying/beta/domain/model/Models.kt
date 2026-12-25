package com.xianying.beta.domain.model

enum class AssetType { PHOTO, VIDEO }

enum class AssetIndexState { PENDING, INDEXED, FAILED }

data class MediaAsset(
    val id: String,
    val uri: String,
    val type: AssetType,
    val dateMs: Long,
    val latitude: Double?,
    val longitude: Double?,
    val qualityScore: Float,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val fingerprint: String,
    val eventId: String?,
    val indexState: AssetIndexState,
)

class EmbeddingRecord(
    val assetFingerprint: String,
    val modelVersion: String,
    val preprocessVersion: String,
    vector: FloatArray,
) {
    private val stored = vector.copyOf()
    val vector: FloatArray get() = stored.copyOf()
    val id: String get() = "$assetFingerprint|$modelVersion|$preprocessVersion"
}

data class EventCluster(
    val id: String,
    val startMs: Long,
    val endMs: Long,
    val representativeLocation: String?,
    val assetIds: List<String>,
)

enum class ParseStatus { FULL, PARTIAL, UNSUPPORTED }

enum class IntentTheme {
    FIRST_EXPERIENCE,
    INTEREST_CHANGE,
    TRAVEL,
    FRIENDSHIP,
    GRADUATION,
    CAMPUS_LIFE,
}

enum class IntentStyle { WARM_REVIEW, GROWTH_RECORD, LIGHT, CONCISE }

data class TimeRange(val startMs: Long, val endMs: Long, val label: String)

data class IntentSpec(
    val rawText: String,
    val status: ParseStatus,
    val theme: IntentTheme?,
    val timeRange: TimeRange?,
    val objects: List<String>,
    val style: IntentStyle?,
    val prompts: List<String>,
    val missingFields: List<String>,
)

data class AnchorCandidate(
    val assetId: String,
    val eventId: String,
    val score: Float,
    val reasons: List<String>,
)

enum class ShotRole { OPENING, SETUP, DEVELOPMENT, CLIMAX, CLOSING }

enum class EvidenceSourceType { USER_INPUT, LOCAL_METADATA, EVENT_TAG, MODEL_SUGGESTION }

enum class EvidenceStatus { CONFIRMED, PENDING }

data class CaptionEvidence(
    val sourceType: EvidenceSourceType,
    val sourceId: String,
    val factText: String,
    val status: EvidenceStatus,
)

data class Caption(val text: String, val evidence: List<CaptionEvidence>)

data class Shot(
    val assetId: String,
    val inMs: Long,
    val outMs: Long,
    val order: Int,
    val role: ShotRole,
    val durationMs: Long,
    val caption: Caption?,
    val cacheKey: String,
)

object OutputSpec {
    const val WIDTH = 720
    const val HEIGHT = 1280
    const val FPS = 30
    const val VIDEO_CODEC = "H.264"
    const val AUDIO_CODEC = "AAC"
    const val AUDIO_SAMPLE_RATE = 48000
    const val AUDIO_POLICY_VERSION = "photo-silent-aac-v1"
}

enum class EdlSource { LOCAL_TEMPLATE, VALIDATED_MODEL_SUGGESTION }

data class EditDecisionList(
    val projectId: String,
    val revision: Long,
    val targetDurationMs: Int,
    val shots: List<Shot>,
    val source: EdlSource,
    val audioPolicyVersion: String = OutputSpec.AUDIO_POLICY_VERSION,
)

data class EdlViolation(val code: String, val message: String)
