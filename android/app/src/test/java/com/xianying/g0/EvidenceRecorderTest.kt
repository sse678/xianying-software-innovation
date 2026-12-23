package com.xianying.g0

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class EvidenceRecorderTest {
    private class FakeClock(var nanos: Long) : MonotonicClock {
        override fun elapsedNanos(): Long = nanos
    }

    @Test
    fun noRecordIsWrittenBeforeStop() {
        val directory = Files.createTempDirectory("evidence-test")
        val recorder = EvidenceRecorder(
            outputDirectory = directory,
            runId = "run-001",
            appVersion = "0.1.0-g0",
            clock = FakeClock(1_000_000_000L),
        )

        recorder.start("query-hot")

        assertEquals(0, Files.list(directory).use { it.count() })
    }

    @Test
    fun normalStopWritesOneValidLineWithMonotonicDuration() {
        val directory = Files.createTempDirectory("evidence-test")
        val clock = FakeClock(1_000_000_000L)
        val recorder = EvidenceRecorder(
            outputDirectory = directory,
            runId = "run-001",
            appVersion = "0.1.0-g0",
            clock = clock,
        )
        recorder.start("query-hot")
        clock.nanos = 1_120_000_000L

        val path = recorder.stop(
            EvidenceResult(
                caseId = "query-hot",
                metric = "query.latency",
                metricType = "latency",
                unit = "ms",
                value = 120.0,
                success = true,
                errorCode = null,
            )
        )
        val lines = Files.readAllLines(path)

        assertEquals(1, lines.size)
        assertTrue(lines[0].contains("\"durationMs\":120.0"))
        assertTrue(lines[0].contains("\"runId\":\"run-001\""))
        assertTrue(lines[0].contains("\"appVersion\":\"0.1.0-g0\""))
    }

    @Test
    fun concurrentWritersUseUniqueRunFiles() {
        val directory = Files.createTempDirectory("evidence-test")
        val first = recorder(directory, "run-shared", FakeClock(1_000_000_000L))
        val second = recorder(directory, "run-shared", FakeClock(2_000_000_000L))
        first.start("case-a")
        second.start("case-b")

        val firstPath = first.stop(result("case-a"))
        val secondPath = second.stop(result("case-b"))

        assertFalse(firstPath == secondPath)
        assertEquals(2, Files.list(directory).use { it.count() })
        assertEquals(1, Files.readAllLines(firstPath).size)
        assertEquals(1, Files.readAllLines(secondPath).size)
    }

    @Test
    fun startCannotBeNestedAndStopRequiresStart() {
        val directory = Files.createTempDirectory("evidence-test")
        val recorder = recorder(directory, "run-001", FakeClock(1_000_000_000L))

        assertThrows(IllegalStateException::class.java) { recorder.stop(result("missing")) }
        recorder.start("first")
        assertThrows(IllegalStateException::class.java) { recorder.start("second") }
    }

    private fun recorder(directory: Path, runId: String, clock: FakeClock) =
        EvidenceRecorder(directory, runId, "0.1.0-g0", clock)

    private fun result(caseId: String) =
        EvidenceResult(
            caseId = caseId,
            metric = "query.latency",
            metricType = "latency",
            unit = "ms",
            value = 100.0,
            success = true,
            errorCode = null,
        )
}
