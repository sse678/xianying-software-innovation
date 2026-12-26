package com.xianying.g0

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.time.format.DateTimeFormatterBuilder
import java.util.UUID

data class EvidenceContext(
    val gate: String,
    val deviceSlot: String,
    val buildSha: String,
    val appVersion: String,
    val cacheState: String,
    val thermalState: String,
    val modelSha: String? = null,
    val corpusSha: String? = null,
    val fixtureSha: String? = null,
    val configSha: String? = null,
    val outputSha: String? = null,
    val clockSource: String = "ANDROID_ELAPSED_REALTIME",
    val schemaVersion: String = "1.0.0",
)

data class EvidenceResult(
    val sampleIndex: Int,
    val caseId: String,
    val metric: String,
    val metricType: String,
    val unit: String,
    val value: Any?,
    val success: Boolean,
    val errorCode: String?,
    val outputSha: String? = null,
)

class EvidenceRecorder(
    private val outputDirectory: Path,
    private val runId: String,
    private val context: EvidenceContext,
    private val clock: MonotonicClock,
    private val wallClock: WallClock,
) {
    private data class Pending(
        val caseId: String,
        val startedNanos: Long,
        val startedAtUtc: Instant,
    )

    private var pending: Pending? = null

    @Synchronized
    fun start(caseId: String) {
        check(pending == null) { "an evidence sample is already active" }
        require(caseId.isNotBlank()) { "caseId must not be blank" }
        requireSafeString(caseId, "caseId")
        pending = Pending(caseId, clock.elapsedNanos(), wallClock.nowUtc())
    }

    @Synchronized
    fun stop(result: EvidenceResult): Path {
        val sample = checkNotNull(pending) { "stop requires an active evidence sample" }
        require(sample.caseId == result.caseId) {
            "result caseId does not match the active sample"
        }

        val finishedNanos = clock.elapsedNanos()
        val durationMs = (finishedNanos - sample.startedNanos) / 1_000_000.0
        require(durationMs >= 0.0 && durationMs.isFinite()) {
            "monotonic clock moved backwards or produced a non-finite duration"
        }
        val outputValue = measuredValue(result, durationMs)
        validateResult(result, outputValue)
        validateContext()

        val finishedAtUtc = wallClock.nowUtc()
        require(!finishedAtUtc.isBefore(sample.startedAtUtc)) {
            "wall clock moved backwards"
        }
        val json = serialize(sample, finishedAtUtc, result, outputValue)

        Files.createDirectories(outputDirectory)
        val temporary = Files.createTempFile(outputDirectory, ".evidence-", ".tmp")
        try {
            Files.write(
                temporary,
                json.toByteArray(StandardCharsets.UTF_8),
                StandardOpenOption.TRUNCATE_EXISTING,
            )
            val finalPath = outputDirectory.resolve(
                "${safeName(runId)}-${UUID.randomUUID()}.jsonl",
            )
            Files.move(
                temporary,
                finalPath,
                StandardCopyOption.ATOMIC_MOVE,
            )
            pending = null
            return finalPath
        } catch (error: Exception) {
            Files.deleteIfExists(temporary)
            throw error
        }
    }

    private fun measuredValue(result: EvidenceResult, durationMs: Double): Any? {
        if (result.value is Number) {
            require(result.value.toDouble().isFinite()) {
                "value must be finite"
            }
        }
        if (!result.success) return null
        return if (result.metricType == "latency" || result.metricType == "offset") {
            durationMs
        } else {
            result.value
        }
    }

    private fun validateResult(result: EvidenceResult, outputValue: Any?) {
        require(result.sampleIndex >= 0) { "sampleIndex must be non-negative" }
        listOf(
            result.caseId to "caseId",
            result.metric to "metric",
            result.metricType to "metricType",
            result.unit to "unit",
        ).forEach { (value, name) ->
            require(value.matches(Regex("[A-Za-z0-9._-]{1,64}"))) {
                "$name contains an invalid character"
            }
        }
        require(result.metricType in METRIC_TYPES) { "unsupported metricType" }
        require(result.unit == UNIT_BY_TYPE[result.metricType]) {
            "unit does not match metricType"
        }
        require(result.success || !result.errorCode.isNullOrBlank()) {
            "failed result requires errorCode"
        }
        require(!result.success || result.errorCode == null) {
            "successful result must not contain errorCode"
        }
        if (result.success) {
            when (result.metricType) {
                "boolean" -> require(outputValue is Boolean) {
                    "boolean metric requires Boolean value"
                }
                else -> require(outputValue is Number && outputValue.toDouble().isFinite()) {
                    "numeric metric requires a finite number"
                }
            }
        } else {
            require(outputValue == null) { "failed result value must be null" }
        }
        result.errorCode?.let {
            require(it.matches(Regex("[A-Z0-9_.-]{1,64}"))) {
                "errorCode contains an invalid character"
            }
        }
        result.outputSha?.let {
            require(it.matches(Regex("[0-9a-f]{64}"))) {
                "outputSha must be 64 lowercase hexadecimal characters"
            }
        }
        if (context.gate in OUTPUT_SHA_GATES) {
            val outputSha = result.outputSha ?: context.outputSha
            require(outputSha != null && outputSha.matches(Regex("[0-9a-f]{64}"))) {
                "outputSha is required for gate ${context.gate}"
            }
        }
    }

    private fun validateContext() {
        require(context.schemaVersion == "1.0.0") { "unsupported schemaVersion" }
        listOf(
            runId to "runId",
            context.gate to "gate",
            context.deviceSlot to "deviceSlot",
            context.appVersion to "appVersion",
        ).forEach { (value, name) ->
            require(value.isNotBlank() && !value.any { it.isISOControl() }) {
                "$name must be non-blank and contain no control characters"
            }
        }
        listOf(
            context.buildSha to "buildSha",
            context.modelSha to "modelSha",
            context.corpusSha to "corpusSha",
            context.fixtureSha to "fixtureSha",
            context.configSha to "configSha",
            context.outputSha to "outputSha",
        ).forEach { (value, name) ->
            if (value != null) {
                require(value.matches(Regex("[0-9a-f]{64}"))) {
                    "$name must be 64 lowercase hexadecimal characters"
                }
            }
        }
        require(context.cacheState in CACHE_STATES) { "unsupported cacheState" }
        require(context.thermalState in THERMAL_STATES) { "unsupported thermalState" }
        require(context.clockSource in CLOCK_SOURCES) { "unsupported clockSource" }
        require(context.gate in GATE_NAMES) { "unsupported gate" }
        val requiredHashes = REQUIRED_CONTEXT_HASHES.getValue(context.gate)
        requiredHashes.forEach { field ->
            val present = when (field) {
                "modelSha" -> context.modelSha
                "corpusSha" -> context.corpusSha
                "fixtureSha" -> context.fixtureSha
                "configSha" -> context.configSha
                else -> null
            }
            require(present != null) { "$field is required for gate ${context.gate}" }
        }
        requireSafeString(context.appVersion, "appVersion")
    }

    private fun serialize(
        sample: Pending,
        finishedAtUtc: Instant,
        result: EvidenceResult,
        outputValue: Any?,
    ): String = buildString {
        append('{')
        field("schemaVersion", context.schemaVersion)
        append(',')
        field("runId", runId)
        append(",\"sampleIndex\":")
        append(result.sampleIndex)
        append(',')
        field("gate", context.gate)
        append(',')
        field("deviceSlot", context.deviceSlot)
        append(',')
        field("buildSha", context.buildSha)
        append(',')
        field("appVersion", context.appVersion)
        append(',')
        field("cacheState", context.cacheState)
        append(',')
        field("thermalState", context.thermalState)
        append(',')
        field("caseId", result.caseId)
        append(',')
        field("metric", result.metric)
        append(',')
        field("metricType", result.metricType)
        append(',')
        field("unit", result.unit)
        append(",\"value\":")
        appendJsonValue(outputValue)
        append(",\"success\":")
        append(result.success)
        append(",\"errorCode\":")
        if (result.errorCode == null) append("null") else append(quoted(result.errorCode))
        append(',')
        field("clockSource", context.clockSource)
        append(',')
        field("startedAtUtc", UTC_FORMATTER.format(sample.startedAtUtc))
        append(',')
        field("finishedAtUtc", UTC_FORMATTER.format(finishedAtUtc))
        optionalHash("modelSha", context.modelSha)
        optionalHash("corpusSha", context.corpusSha)
        optionalHash("fixtureSha", context.fixtureSha)
        optionalHash("configSha", context.configSha)
        optionalHash("outputSha", result.outputSha ?: context.outputSha)
        append("}\n")
    }

    private fun StringBuilder.optionalHash(name: String, value: String?) {
        if (value != null) {
            append(',')
            field(name, value)
        }
    }

    private fun StringBuilder.appendJsonValue(value: Any?) {
        when (value) {
            null -> append("null")
            is Boolean -> append(value)
            is Number -> append(value.toDouble())
            else -> error("unsupported JSON value")
        }
    }

    private fun StringBuilder.field(name: String, value: String) {
        append('"')
        append(escape(name))
        append("\":")
        append(quoted(value))
    }

    private fun quoted(value: String): String =
        "\"${escape(value)}\""

    private fun escape(value: String): String = buildString {
        for (character in value) {
            when (character) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (character.code < 0x20) {
                    append("\\u")
                    append(character.code.toString(16).padStart(4, '0'))
                } else {
                    append(character)
                }
            }
        }
    }

    private fun requireSafeString(value: String, name: String) {
        require(value.isNotBlank() && value.none { it.isISOControl() }) {
            "$name cannot contain control characters"
        }
    }

    private fun safeName(value: String): String =
        value.replace(Regex("[^A-Za-z0-9._-]"), "_").take(64).ifBlank { "run" }

    private companion object {
        val UTC_FORMATTER = DateTimeFormatterBuilder()
            .appendInstant(3)
            .toFormatter()
        val METRIC_TYPES = setOf("latency", "offset", "rate", "count", "boolean")
        val UNIT_BY_TYPE = mapOf(
            "latency" to "ms",
            "offset" to "ms",
            "rate" to "items_per_second",
            "count" to "count",
            "boolean" to "boolean",
        )
        val CACHE_STATES = setOf("COLD", "WARM", "NOT_APPLICABLE")
        val THERMAL_STATES = setOf("NORMAL", "WARM", "THROTTLED", "NOT_APPLICABLE")
        val CLOCK_SOURCES = setOf(
            "ANDROID_ELAPSED_REALTIME",
            "FFPROBE_PTS",
            "DEVICE_MONOTONIC",
        )
        val GATE_NAMES = setOf("G0-02", "G0-03", "G0-04", "G0-05", "G0-06", "G0-07")
        val REQUIRED_CONTEXT_HASHES = mapOf(
            "G0-02" to listOf("modelSha", "corpusSha", "configSha"),
            "G0-03" to listOf("modelSha", "corpusSha", "configSha"),
            "G0-04" to listOf("modelSha", "corpusSha", "configSha"),
            "G0-05" to listOf("fixtureSha", "configSha"),
            "G0-06" to listOf("fixtureSha", "configSha"),
            "G0-07" to listOf("fixtureSha", "configSha"),
        )
        val OUTPUT_SHA_GATES = setOf("G0-05", "G0-06", "G0-07")
    }
}
