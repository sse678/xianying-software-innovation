package com.xianying.g0

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

class EvidenceRecorderTest {
    private class FakeClock(var nanos: Long) : MonotonicClock {
        override fun elapsedNanos(): Long = nanos
    }

    private class FakeWallClock(var instant: Instant) : WallClock {
        override fun nowUtc(): Instant = instant
    }

    private val context = EvidenceContext(
        gate = "G0-03",
        deviceSlot = "D1",
        buildSha = "a".repeat(64),
        appVersion = "0.1.0-g0",
        cacheState = "WARM",
        thermalState = "NORMAL",
        modelSha = "b".repeat(64),
        corpusSha = "c".repeat(64),
        configSha = "d".repeat(64),
        clockSource = "ANDROID_ELAPSED_REALTIME",
    )

    @Test
    fun noRecordIsWrittenBeforeStop() {
        val directory = Files.createTempDirectory("evidence-test")
        val recorder = recorder(directory, FakeClock(1_000_000_000L))

        recorder.start("query-hot")

        assertEquals(0, Files.list(directory).use { it.count() })
    }

    @Test
    fun normalStopWritesCompleteTask1CompatibleRecord() {
        val directory = Files.createTempDirectory("evidence-test")
        val clock = FakeClock(1_000_000_000L)
        val wallClock = FakeWallClock(Instant.parse("2026-12-23T10:00:00.000Z"))
        val recorder = recorder(directory, clock, wallClock)
        recorder.start("query-hot")
        clock.nanos = 1_120_000_000L
        wallClock.instant = Instant.parse("2026-12-23T10:00:00.120Z")

        val path = recorder.stop(
            result(
                caseId = "query-hot",
                value = 120.0,
            )
        )
        val json = Files.readAllLines(path).single()

        listOf(
            "\"schemaVersion\":\"1.0.0\"",
            "\"runId\":\"run-001\"",
            "\"sampleIndex\":0",
            "\"gate\":\"G0-03\"",
            "\"deviceSlot\":\"D1\"",
            "\"buildSha\":\"${"a".repeat(64)}\"",
            "\"appVersion\":\"0.1.0-g0\"",
            "\"cacheState\":\"WARM\"",
            "\"thermalState\":\"NORMAL\"",
            "\"modelSha\":\"${"b".repeat(64)}\"",
            "\"corpusSha\":\"${"c".repeat(64)}\"",
            "\"configSha\":\"${"d".repeat(64)}\"",
            "\"clockSource\":\"ANDROID_ELAPSED_REALTIME\"",
            "\"startedAtUtc\":\"2026-12-23T10:00:00.000Z\"",
            "\"finishedAtUtc\":\"2026-12-23T10:00:00.120Z\"",
            "\"value\":120.0",
        ).forEach { fragment -> assertTrue("missing $fragment in $json", json.contains(fragment)) }
        assertFalse(json.contains("durationMs"))
    }

    @Test
    fun concurrentWritersUseUniqueRunFiles() {
        val directory = Files.createTempDirectory("evidence-test")
        val first = recorder(directory, FakeClock(1_000_000_000L))
        val second = recorder(directory, FakeClock(2_000_000_000L))
        first.start("case-a")
        second.start("case-b")

        val firstPath = first.stop(result("case-a", 100.0))
        val secondPath = second.stop(result("case-b", 100.0))

        assertFalse(firstPath == secondPath)
        assertEquals(2, Files.list(directory).use { it.count() })
        assertEquals(1, Files.readAllLines(firstPath).size)
        assertEquals(1, Files.readAllLines(secondPath).size)
    }

    @Test
    fun startCannotBeNestedAndStopRequiresStart() {
        val directory = Files.createTempDirectory("evidence-test")
        val recorder = recorder(directory, FakeClock(1_000_000_000L))

        assertThrows(IllegalStateException::class.java) { recorder.stop(result("missing")) }
        recorder.start("first")
        assertThrows(IllegalStateException::class.java) { recorder.start("second") }
    }

    @Test
    fun caseMismatchDoesNotConsumePendingSample() {
        val directory = Files.createTempDirectory("evidence-test")
        val clock = FakeClock(1_000_000_000L)
        val recorder = recorder(directory, clock)
        recorder.start("expected")
        clock.nanos = 1_050_000_000L

        assertThrows(IllegalArgumentException::class.java) {
            recorder.stop(result("wrong"))
        }

        val path = recorder.stop(result("expected", 50.0))
        assertEquals(1, Files.readAllLines(path).size)
    }

    @Test
    fun writeFailureDoesNotConsumePendingSample() {
        val parent = Files.createTempDirectory("evidence-test")
        val blocked = parent.resolve("output")
        Files.write(blocked, "not-a-directory".toByteArray())
        val clock = FakeClock(1_000_000_000L)
        val recorder = recorder(blocked, clock)
        recorder.start("retry-case")
        clock.nanos = 1_070_000_000L

        assertThrows(IOException::class.java) {
            recorder.stop(result("retry-case", 70.0))
        }

        Files.delete(blocked)
        Files.createDirectory(blocked)
        val path = recorder.stop(result("retry-case", 70.0))
        assertEquals(1, Files.readAllLines(path).size)
    }

    @Test
    fun nonFiniteValueIsRejectedWithoutConsumingSample() {
        val directory = Files.createTempDirectory("evidence-test")
        val recorder = recorder(directory, FakeClock(1_000_000_000L))
        recorder.start("finite-case")

        assertThrows(IllegalArgumentException::class.java) {
            recorder.stop(result("finite-case", Double.NaN))
        }

        val path = recorder.stop(result("finite-case", 10.0))
        assertEquals(1, Files.readAllLines(path).size)
    }

    @Test
    fun controlCharactersAreRejectedBeforeConsumingSample() {
        val directory = Files.createTempDirectory("evidence-test")
        val recorder = recorder(directory, FakeClock(1_000_000_000L))
        recorder.start("case")

        assertThrows(IllegalArgumentException::class.java) {
            recorder.stop(
                result("case", 10.0).copy(metric = "query\u0007")
            )
        }

        val path = recorder.stop(result("case", 10.0))
        assertEquals(1, Files.readAllLines(path).size)
    }

    private fun recorder(
        directory: Path,
        clock: FakeClock,
        wallClock: WallClock = FakeWallClock(
            Instant.parse("2026-12-23T10:00:00.000Z")
        ),
    ) = EvidenceRecorder(
        outputDirectory = directory,
        runId = "run-001",
        context = context,
        clock = clock,
        wallClock = wallClock,
    )

    private fun result(caseId: String, value: Double? = 100.0) =
        EvidenceResult(
            sampleIndex = 0,
            caseId = caseId,
            metric = "query.latency",
            metricType = "latency",
            unit = "ms",
            value = value,
            success = true,
            errorCode = null,
        )
}
