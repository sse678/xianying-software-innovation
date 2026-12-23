package com.xianying.g0

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

data class EvidenceResult(
    val caseId: String,
    val metric: String,
    val metricType: String,
    val unit: String,
    val value: Double?,
    val success: Boolean,
    val errorCode: String?,
)

class EvidenceRecorder(
    private val outputDirectory: Path,
    private val runId: String,
    private val appVersion: String,
    private val clock: MonotonicClock,
) {
    private data class Pending(val caseId: String, val startedNanos: Long)

    private var pending: Pending? = null

    @Synchronized
    fun start(caseId: String) {
        check(pending == null) { "an evidence sample is already active" }
        require(caseId.isNotBlank()) { "caseId must not be blank" }
        pending = Pending(caseId, clock.elapsedNanos())
    }

    @Synchronized
    fun stop(result: EvidenceResult): Path {
        val sample = checkNotNull(pending) { "stop requires an active evidence sample" }
        pending = null
        require(sample.caseId == result.caseId) {
            "result caseId does not match the active sample"
        }
        Files.createDirectories(outputDirectory)
        val durationMs = (clock.elapsedNanos() - sample.startedNanos) / 1_000_000.0
        val json = buildString {
            append('{')
            field("runId", runId)
            append(',')
            field("appVersion", appVersion)
            append(',')
            field("caseId", result.caseId)
            append(',')
            field("metric", result.metric)
            append(',')
            field("metricType", result.metricType)
            append(',')
            field("unit", result.unit)
            append(",\"durationMs\":")
            append(durationMs)
            append(",\"value\":")
            if (result.value == null) append("null") else append(result.value)
            append(",\"success\":")
            append(result.success)
            append(",\"errorCode\":")
            if (result.errorCode == null) append("null") else quoted(result.errorCode)
            append("}\n")
        }

        val temporary = Files.createTempFile(outputDirectory, ".evidence-", ".tmp")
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
        return finalPath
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
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(character)
            }
        }
    }

    private fun safeName(value: String): String =
        value.replace(Regex("[^A-Za-z0-9._-]"), "_").take(64).ifBlank { "run" }
}
