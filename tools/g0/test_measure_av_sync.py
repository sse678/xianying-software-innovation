"""Unit and integration tests for the G0-06 host-side A/V sync measurer."""

import contextlib
import hashlib
import io
import json
import math
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
sys.path.insert(0, str(HERE))

import measure_av_sync as m  # noqa: E402
import summarize_evidence  # noqa: E402
import verify_g0  # noqa: E402

REQUIRED_FIELDS = (
    "maxMarkerDeltaMs",
    "joinDeltaMs",
    "driftMs",
    "videoPtsMonotonic",
    "audioPtsMonotonic",
    "fixtureSha",
    "configSha",
    "outputSha",
    "issues",
)
SHA_RE = re.compile(r"^[0-9a-f]{64}$")


def packet_probe(video_pts, audio_pts):
    packets = [
        {"stream_index": 0, "pts_time": value, "dts_time": value} for value in video_pts
    ] + [
        {"stream_index": 1, "pts_time": value, "dts_time": value} for value in audio_pts
    ]
    return {"packets": packets}


def run_main_json(argv):
    stdout = io.StringIO()
    with contextlib.redirect_stdout(stdout):
        code = m.main(argv)
    report = json.loads(stdout.getvalue())
    return code, report


def assert_required_fields(test_case, report):
    for field in REQUIRED_FIELDS:
        test_case.assertIn(field, report)
    for field in ("fixtureSha", "configSha", "outputSha"):
        if report[field] is not None:
            test_case.assertRegex(report[field], SHA_RE)
    test_case.assertIsInstance(report["issues"], list)


BUILD_SHA = "1" * 64
MODEL_SHA = "2" * 64
CORPUS_SHA = "3" * 64
UTC_RE = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d{1,9})?Z$")
G0_06_METRIC_FIELDS = (
    ("av.sync.join.offset", "av-sync-join", 0, "joinDeltaMs"),
    ("av.sync.marker.offset", "av-sync-marker", 1, "maxMarkerDeltaMs"),
    ("av.sync.drift.offset", "av-sync-drift", 2, "driftMs"),
)


def run_synthetic_main(argv, video_pts, audio_pts, video_markers, audio_markers, duration=30.0):
    """Run main() with synthetic ffprobe/ffmpeg results (no real tools needed)."""
    streams_probe = {
        "format": {"duration": f"{duration:.3f}"},
        "streams": [
            {"index": 0, "codec_type": "video", "duration": f"{duration:.3f}"},
            {"index": 1, "codec_type": "audio", "duration": f"{duration:.3f}"},
        ],
    }
    probes = packet_probe(video_pts, audio_pts)
    stdout = io.StringIO()
    with contextlib.ExitStack() as stack:
        stack.enter_context(patch.object(m.shutil, "which", side_effect=lambda name: name))
        stack.enter_context(patch.object(m, "probe_streams", return_value=streams_probe))
        stack.enter_context(patch.object(m, "probe_packets", return_value=probes))
        stack.enter_context(patch.object(m, "decode_video_markers", return_value=list(video_markers)))
        stack.enter_context(patch.object(m, "decode_audio_markers", return_value=list(audio_markers)))
        with contextlib.redirect_stdout(stdout):
            code = m.main(argv)
    return code, json.loads(stdout.getvalue())


def read_jsonl_records(path: Path) -> list[dict]:
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


class PureFunctionTests(unittest.TestCase):
    def test_pts_monotonic_in_presentation_order(self):
        probe = packet_probe(["0.000000", "0.133333", "0.066667"], ["0.000000", "0.021333", "0.042667"])
        result = m.analyze_packets(probe, 0, 1)
        self.assertTrue(result["videoPtsMonotonic"])
        self.assertTrue(result["audioPtsMonotonic"])
        self.assertEqual(result["videoPts"], [0.0, 0.066667, 0.133333])
        self.assertEqual(result["issues"], [])

        regressed = packet_probe(["0.0", "0.1", "0.1", "0.2"], ["0.0", "0.02"])
        result = m.analyze_packets(regressed, 0, 1)
        self.assertFalse(result["videoPtsMonotonic"])
        self.assertIn("PTS_NOT_MONOTONIC", [i["code"] for i in result["issues"]])

    def test_na_and_non_numeric_pts_are_pts_missing(self):
        probe = {
            "packets": [
                {"stream_index": 0, "pts_time": "0.0"},
                {"stream_index": 0, "pts_time": "N/A"},
                {"stream_index": 1, "pts_time": "abc"},
                {"stream_index": 1, "pts_time": "0.02"},
            ]
        }
        result = m.analyze_packets(probe, 0, 1)
        self.assertFalse(result["videoPtsMonotonic"])
        self.assertFalse(result["audioPtsMonotonic"])
        codes = [i["code"] for i in result["issues"]]
        self.assertEqual(codes.count("PTS_MISSING"), 2, "both streams must report PTS_MISSING")
        self.assertEqual(m.exit_code({"issues": result["issues"]}), 30)

    def test_empty_packets_report_pts_empty(self):
        result = m.analyze_packets({"packets": []}, 0, 1)
        self.assertFalse(result["videoPtsMonotonic"])
        self.assertFalse(result["audioPtsMonotonic"])
        self.assertEqual([i["code"] for i in result["issues"]], ["PTS_EMPTY", "PTS_EMPTY"])
        self.assertEqual(m.exit_code({"issues": result["issues"]}), 30)

    def test_probe_json_parse_failure_raises_probe_failed(self):
        with self.assertRaises(m.MeasurementError) as ctx:
            m.parse_probe_json("{not-json")
        self.assertEqual(ctx.exception.code, "PROBE_FAILED")
        with self.assertRaises(m.MeasurementError) as ctx:
            m.parse_probe_json("[]")
        self.assertEqual(ctx.exception.code, "PROBE_FAILED")

    def test_video_flash_onsets_from_signalstats_log(self):
        lines = []
        for pts, yavg in [
            (0.0, 16),
            (0.966667, 16),
            (1.0, 235),
            (1.033333, 235),
            (1.066667, 235),
            (1.1, 16),
            (4.0, 235),
            (4.033333, 235),
            (4.066667, 16),
        ]:
            lines.append(f"[Parsed_metadata_1 @ 0000] frame:0 pts:0 pts_time:{pts}")
            lines.append(f"[Parsed_metadata_1 @ 0000] lavfi.signalstats.YAVG={yavg}")
        onsets = m.parse_video_marker_log("\n".join(lines))
        self.assertEqual([round(v, 3) for v in onsets], [1.0, 4.0])

    def test_audio_1khz_marker_onsets_from_synthetic_pcm(self):
        rate = m.AUDIO_SAMPLE_RATE
        total = rate * 5
        samples = [0] * total
        for burst_start in (1.0, 4.0):
            begin = round(burst_start * rate)
            for i in range(round(0.2 * rate)):
                samples[begin + i] = round(12000 * math.sin(2 * math.pi * 1000 * i / rate))
        pcm = struct.pack(f"<{total}h", *samples)
        onsets = m.detect_audio_markers_pcm(pcm)
        self.assertEqual(len(onsets), 2)
        for actual, expected in zip(onsets, (1.0, 4.0)):
            self.assertAlmostEqual(actual, expected, delta=0.01)
        self.assertEqual(m.detect_audio_markers_pcm(b""), [])

    def test_marker_delta_calculation_and_missing_marker(self):
        result = m.compute_marker_delta_ms(
            [1.02, 4.01, 7.0], [1.0, 4.0, 7.0], m.DEFAULT_EXPECTED_MARKERS
        )
        self.assertAlmostEqual(result["maxMarkerDeltaMs"], 20.0)
        self.assertEqual(result["issues"], [])
        self.assertEqual(len(result["pairs"]), 3)

        missing = m.compute_marker_delta_ms(
            [1.02, 4.01], [1.0, 4.0, 7.0], m.DEFAULT_EXPECTED_MARKERS
        )
        self.assertIsNone(missing["maxMarkerDeltaMs"])
        codes = [i["code"] for i in missing["issues"]]
        self.assertIn("MARKER_NOT_FOUND", codes)
        self.assertEqual(m.exit_code({"issues": missing["issues"]}), 40)

    def test_marker_threshold_boundary_50ms(self):
        at_limit = m.compute_marker_delta_ms([1.05], [1.0], [1.0])
        self.assertAlmostEqual(at_limit["maxMarkerDeltaMs"], 50.0)
        self.assertEqual(at_limit["issues"], [])
        over_limit = m.compute_marker_delta_ms([1.0501], [1.0], [1.0])
        self.assertGreater(over_limit["maxMarkerDeltaMs"], m.MARKER_DELTA_LIMIT_MS)
        self.assertIn("MARKER_DELTA_EXCEEDED", [i["code"] for i in over_limit["issues"]])

    def test_join_delta_start_and_splice_boundary_33ms(self):
        video = [0.0, 5.033, 10.0]
        audio = [0.0, 5.0, 10.0]
        at_limit = m.compute_join_deltas(video, audio, [5.0])
        self.assertEqual(at_limit["joinDeltaMs"], 33.0)
        self.assertEqual(at_limit["issues"], [])
        self.assertEqual(len(at_limit["joinDetails"]), 2)

        over = m.compute_join_deltas([0.0, 5.034, 10.0], audio, [5.0])
        self.assertGreater(over["joinDeltaMs"], 33.0)
        self.assertIn("JOIN_DELTA_EXCEEDED", [i["code"] for i in over["issues"]])

        start_offset = m.compute_join_deltas([0.04], [0.0], [])
        self.assertEqual(start_offset["joinDeltaMs"], 40.0)
        self.assertIn("JOIN_DELTA_EXCEEDED", [i["code"] for i in start_offset["issues"]])

    def test_drift_normalization_and_boundary_40ms(self):
        at_limit = m.compute_drift_ms([0.0, 30.04], [0.0, 30.0])
        self.assertAlmostEqual(at_limit["driftMs"], 40.0)
        self.assertEqual(at_limit["issues"], [])
        self.assertFalse(at_limit["normalized"])

        over = m.compute_drift_ms([0.0, 30.041], [0.0, 30.0])
        self.assertGreater(over["driftMs"], 40.0)
        self.assertIn("DRIFT_EXCEEDED", [i["code"] for i in over["issues"]])

        short = m.compute_drift_ms([0.0, 10.013333], [0.0, 10.0])
        self.assertTrue(short["normalized"])
        self.assertAlmostEqual(short["driftMs"], 39.999, delta=0.01)
        self.assertIn("不足30秒", short["driftNote"])


class ToolAndCliTests(unittest.TestCase):
    def test_tool_unavailable_monkeypatch(self):
        with patch.object(m.shutil, "which", return_value=None):
            code, report = run_main_json([str(m.FIXTURE_PATH)])
        self.assertNotEqual(code, 0)
        self.assertIn("TOOL_UNAVAILABLE", [i["code"] for i in report["issues"]])
        assert_required_fields(self, report)
        self.assertEqual(code, 10)

    def test_probe_failed_monkeypatch(self):
        completed = subprocess.CompletedProcess(args=[], returncode=1, stdout="", stderr="Invalid data")
        with patch.object(m.subprocess, "run", return_value=completed):
            code, report = run_main_json([str(m.FIXTURE_PATH)])
        self.assertNotEqual(code, 0)
        self.assertIn("PROBE_FAILED", [i["code"] for i in report["issues"]])
        assert_required_fields(self, report)
        self.assertEqual(code, 20)

    def test_malformed_probe_json_not_silently_passed(self):
        completed = subprocess.CompletedProcess(args=[], returncode=0, stdout="{broken", stderr="")
        with patch.object(m.subprocess, "run", return_value=completed):
            code, report = run_main_json([str(m.FIXTURE_PATH)])
        self.assertNotEqual(code, 0)
        self.assertIn("PROBE_FAILED", [i["code"] for i in report["issues"]])
        self.assertFalse(report["ok"])

    def test_sha256_fields_are_lowercase_64_hex(self):
        config_sha = m.sha256_file(m.CONFIG_PATH)
        fixture_sha = m.sha256_file(m.FIXTURE_PATH)
        self.assertRegex(config_sha, SHA_RE)
        self.assertRegex(fixture_sha, SHA_RE)
        self.assertEqual(config_sha, hashlib.sha256(m.CONFIG_PATH.read_bytes()).hexdigest())
        self.assertEqual(fixture_sha, hashlib.sha256(m.FIXTURE_PATH.read_bytes()).hexdigest())
        manifest = json.loads(m.CONFIG_PATH.read_text(encoding="utf-8"))
        self.assertEqual(fixture_sha, manifest["fixtures"]["sync_markers.mp4"]["sha256"])


class IntegrationTests(unittest.TestCase):
    def test_real_sync_markers_fixture(self):
        if shutil.which("ffprobe") is None or shutil.which("ffmpeg") is None:
            self.skipTest("ffprobe/ffmpeg unavailable，未实测")
        code, report = run_main_json([str(m.FIXTURE_PATH)])
        assert_required_fields(self, report)
        self.assertEqual(report["configSha"], hashlib.sha256(m.CONFIG_PATH.read_bytes()).hexdigest())
        self.assertEqual(report["fixtureSha"], hashlib.sha256(m.FIXTURE_PATH.read_bytes()).hexdigest())
        self.assertEqual(report["outputSha"], report["fixtureSha"])
        self.assertTrue(report["videoPtsMonotonic"])
        self.assertTrue(report["audioPtsMonotonic"])
        self.assertEqual(report["videoMarkers"], [1.0, 4.0, 7.0])
        self.assertEqual(report["audioMarkers"], [1.0, 4.0, 7.0])
        self.assertAlmostEqual(report["maxMarkerDeltaMs"], 0.0)
        self.assertLessEqual(report["maxMarkerDeltaMs"], m.MARKER_DELTA_LIMIT_MS)
        self.assertLessEqual(report["joinDeltaMs"], m.JOIN_DELTA_LIMIT_MS)
        self.assertLessEqual(report["driftMs"], m.DRIFT_LIMIT_MS)
        # The bare sync fixture is 8s, not a ~30s G0-06 mixed output.
        self.assertNotEqual(code, 0)
        self.assertIn("DURATION_TOO_SHORT", [i["code"] for i in report["issues"]])


class EvidenceEmitTests(unittest.TestCase):
    """P4 bridge: --emit-jsonl produces G0-06 evidence the release gate accepts."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.tmp = Path(self._tmp.name)

    def _passing_measurement(self, emit_path, device_slot="D1", extra=()):
        # join=10ms, marker=12ms, drift=20ms, 30s window -> all within thresholds.
        argv = [
            str(m.FIXTURE_PATH),
            "--emit-jsonl", str(emit_path),
            "--device-slot", device_slot,
            "--build-sha", BUILD_SHA,
            "--run-id", "run-0001",
            *extra,
        ]
        return run_synthetic_main(
            argv,
            video_pts=[0.010, 5.0, 10.0, 15.0, 20.0, 25.0, 30.030],
            audio_pts=[0.0, 5.0, 10.0, 15.0, 20.0, 25.0, 30.0],
            video_markers=[1.012, 4.008, 7.0],
            audio_markers=[1.0, 4.0, 7.005],
        )

    def test_emit_jsonl_passing_measurement_is_schema_valid(self):
        emit_path = self.tmp / "nested" / "dir" / "G0-06.jsonl"
        code, report = self._passing_measurement(
            emit_path,
            extra=["--model-sha", MODEL_SHA, "--corpus-sha", CORPUS_SHA, "--app-version", "0.1.0-g0"],
        )
        self.assertEqual(code, 0)
        self.assertTrue(report["ok"])
        self.assertEqual(report["issues"], [])
        self.assertAlmostEqual(report["joinDeltaMs"], 10.0, delta=0.01)
        self.assertAlmostEqual(report["maxMarkerDeltaMs"], 12.0, delta=0.01)
        self.assertAlmostEqual(report["driftMs"], 20.0, delta=0.01)

        self.assertTrue(emit_path.is_file(), "JSONL evidence must be written")
        self.assertEqual([p.name for p in emit_path.parent.iterdir()], ["G0-06.jsonl"],
                         "atomic write must not leave temp files behind")
        text = emit_path.read_text(encoding="utf-8")

        # Must pass tools/g0/summarize_evidence.py against evidence_schema.json.
        summary = summarize_evidence.summarize_jsonl(text)
        self.assertEqual(summary["invalidCount"], 0)
        self.assertEqual(summary["recordCount"], 3)
        self.assertEqual(summary["errors"], [])
        self.assertEqual(len(summary["groups"]), 3)
        for group in summary["groups"]:
            self.assertEqual(group["successCount"], 1)
            self.assertEqual(group["failureCount"], 0)

        records = read_jsonl_records(emit_path)
        self.assertEqual(len(records), 3)
        expected_hashes = {
            "fixtureSha": report["fixtureSha"],
            "configSha": report["configSha"],
            "outputSha": report["outputSha"],
        }
        for field, value in expected_hashes.items():
            self.assertRegex(value, SHA_RE)
        for record, (metric, case_id, sample_index, field) in zip(records, G0_06_METRIC_FIELDS):
            self.assertEqual(record["schemaVersion"], "1.0.0")
            self.assertEqual(record["runId"], "run-0001")
            self.assertEqual(record["gate"], "G0-06")
            self.assertEqual(record["deviceSlot"], "D1")
            self.assertEqual(record["buildSha"], BUILD_SHA)
            self.assertEqual(record["appVersion"], "0.1.0-g0")
            self.assertEqual(record["cacheState"], "NOT_APPLICABLE")
            self.assertEqual(record["thermalState"], "NOT_APPLICABLE")
            self.assertEqual(record["caseId"], case_id)
            self.assertEqual(record["metric"], metric)
            self.assertEqual(record["metricType"], "offset")
            self.assertEqual(record["unit"], "ms")
            self.assertEqual(record["sampleIndex"], sample_index)
            self.assertEqual(record["value"], report[field])
            self.assertIsInstance(record["value"], (int, float))
            self.assertGreaterEqual(record["value"], 0)
            self.assertIs(record["success"], True)
            self.assertIsNone(record["errorCode"])
            self.assertEqual(record["clockSource"], "FFPROBE_PTS")
            self.assertRegex(record["startedAtUtc"], UTC_RE)
            self.assertRegex(record["finishedAtUtc"], UTC_RE)
            self.assertLessEqual(record["startedAtUtc"], record["finishedAtUtc"])
            for key, value in expected_hashes.items():
                self.assertEqual(record[key], value)
                self.assertRegex(record[key], SHA_RE)
            self.assertEqual(record["modelSha"], MODEL_SHA)
            self.assertEqual(record["corpusSha"], CORPUS_SHA)
        self.assertEqual([r["value"] for r in records],
                         [report["joinDeltaMs"], report["maxMarkerDeltaMs"], report["driftMs"]])

        # Release-gate metric matching: join/marker/drift buckets resolve via _select.
        buckets = verify_g0._buckets(records)
        for token, (metric, _, _, _) in zip(("join", "marker", "drift"), G0_06_METRIC_FIELDS):
            selected = verify_g0._select("D1", None, (token,), buckets)
            self.assertEqual(len(selected), 1, f"{token} bucket must be selected")
            self.assertEqual(selected[0]["key"][2], metric)
            self.assertEqual(selected[0]["successCount"], 1)
            self.assertEqual(len(selected[0]["values"]), 1)
            expected_value = next(r["value"] for r in records if r["metric"] == metric)
            self.assertEqual(verify_g0._combined(selected)["p95Ms"], expected_value)

        # Both device slots present -> _check_g0_06 passes with no issues.
        emit_d2 = self.tmp / "G0-06-D2.jsonl"
        code_d2, report_d2 = self._passing_measurement(emit_d2, device_slot="D2")
        self.assertEqual(code_d2, 0)
        combined = records + read_jsonl_records(emit_d2)
        collector = verify_g0.IssueCollector()
        self.assertTrue(verify_g0._check_g0_06(combined, collector))
        self.assertEqual(collector.issues, [])
        self.assertEqual(report_d2["outputSha"], report["outputSha"])

    def test_emit_jsonl_threshold_exceeded_still_publishes_real_values(self):
        # join=45ms (>33), marker=60ms (>50), drift=50ms (>40): measured OK, below target.
        emit_path = self.tmp / "G0-06-over.jsonl"
        argv = [
            str(m.FIXTURE_PATH),
            "--emit-jsonl", str(emit_path),
            "--device-slot", "D1",
            "--build-sha", BUILD_SHA,
        ]
        code, report = run_synthetic_main(
            argv,
            video_pts=[0.045, 5.0, 10.0, 15.0, 20.0, 25.0, 30.095],
            audio_pts=[0.0, 5.0, 10.0, 15.0, 20.0, 25.0, 30.0],
            video_markers=[1.06, 4.0, 7.0],
            audio_markers=[1.0, 4.0, 7.0],
        )
        codes = [i["code"] for i in report["issues"]]
        self.assertEqual(code, m.EXIT_CODES["JOIN_DELTA_EXCEEDED"])
        self.assertEqual(code, 50)
        self.assertFalse(report["ok"])
        self.assertIn("JOIN_DELTA_EXCEEDED", codes)
        self.assertIn("MARKER_DELTA_EXCEEDED", codes)
        self.assertIn("DRIFT_EXCEEDED", codes)
        self.assertAlmostEqual(report["joinDeltaMs"], 45.0, delta=0.01)
        self.assertAlmostEqual(report["maxMarkerDeltaMs"], 60.0, delta=0.01)
        self.assertAlmostEqual(report["driftMs"], 50.0, delta=0.01)

        self.assertTrue(emit_path.is_file(), "threshold breach must still write evidence")
        text = emit_path.read_text(encoding="utf-8")
        summarize_evidence.summarize_jsonl(text)  # schema-valid
        records = read_jsonl_records(emit_path)
        self.assertEqual(len(records), 3)
        for record, (_, _, _, field) in zip(records, G0_06_METRIC_FIELDS):
            self.assertIs(record["success"], True)
            self.assertIsNone(record["errorCode"])
            self.assertEqual(record["value"], report[field])
        self.assertEqual([r["value"] for r in records],
                         [report["joinDeltaMs"], report["maxMarkerDeltaMs"], report["driftMs"]])
        self.assertEqual(records[0]["runId"], "auto")

        # verify_g0 recomputes the published values and sees each threshold breach.
        buckets = verify_g0._buckets(records)
        for token, limit in (("join", 33), ("marker", 50), ("drift", 40)):
            selected = verify_g0._select("D1", None, (token,), buckets)
            self.assertEqual(len(selected), 1)
            self.assertGreater(verify_g0._combined(selected)["p95Ms"], limit)

    def test_emit_jsonl_invalid_measurement_publishes_failure_records_only(self):
        emit_path = self.tmp / "G0-06-invalid.jsonl"
        argv = [
            str(m.FIXTURE_PATH),
            "--emit-jsonl", str(emit_path),
            "--device-slot", "D1",
            "--build-sha", BUILD_SHA,
        ]
        # Third marker missing from video -> MARKER_NOT_FOUND / MARKER_COUNT_MISMATCH.
        code, report = run_synthetic_main(
            argv,
            video_pts=[0.010, 5.0, 10.0, 15.0, 20.0, 25.0, 30.030],
            audio_pts=[0.0, 5.0, 10.0, 15.0, 20.0, 25.0, 30.0],
            video_markers=[1.012, 4.008],
            audio_markers=[1.0, 4.0, 7.005],
        )
        self.assertEqual(code, 40)
        self.assertFalse(report["ok"])
        codes = [i["code"] for i in report["issues"]]
        self.assertIn("MARKER_NOT_FOUND", codes)
        self.assertIn("MARKER_COUNT_MISMATCH", codes)
        self.assertIsNone(report["maxMarkerDeltaMs"])
        # Some numbers were computed, but the measurement is invalid: never publish them.
        self.assertIsNotNone(report["joinDeltaMs"])
        self.assertIsNotNone(report["driftMs"])

        self.assertTrue(emit_path.is_file())
        text = emit_path.read_text(encoding="utf-8")
        summarize_evidence.summarize_jsonl(text)  # failure records are still schema-valid
        records = read_jsonl_records(emit_path)
        self.assertEqual(len(records), 3)
        for record in records:
            self.assertIs(record["success"], False)
            self.assertIsNone(record["value"])
            self.assertEqual(record["errorCode"], "MARKER_NOT_FOUND")
            self.assertRegex(record["errorCode"], re.compile(r"^[A-Z0-9_.-]{1,64}$"))
        self.assertFalse(any(record["success"] for record in records))

    def test_emit_jsonl_requires_device_slot_and_build_sha(self):
        cases = {
            "device": [str(m.FIXTURE_PATH), "--emit-jsonl", "{path}", "--build-sha", BUILD_SHA],
            "build": [str(m.FIXTURE_PATH), "--emit-jsonl", "{path}", "--device-slot", "D1"],
        }
        for name, template in cases.items():
            with self.subTest(missing=name):
                emit_path = self.tmp / name / "G0-06.jsonl"
                argv = [part.format(path=emit_path) for part in template]
                code, report = run_main_json(argv)
                self.assertEqual(code, 2)
                self.assertFalse(report["ok"])
                self.assertIn("USAGE", [i["code"] for i in report["issues"]])
                self.assertFalse(emit_path.exists(), "USAGE error must not write evidence")
                self.assertFalse(emit_path.parent.exists())

    def test_emit_jsonl_rejects_non_64_lower_hex_hashes(self):
        bad_cases = (
            ("short-build", ["--build-sha", "abc123", "--device-slot", "D1"]),
            ("upper-build", ["--build-sha", "A" * 64, "--device-slot", "D1"]),
            ("short-fixture", ["--build-sha", BUILD_SHA, "--device-slot", "D1", "--fixture-sha", "xyz"]),
            ("upper-config", ["--build-sha", BUILD_SHA, "--device-slot", "D1", "--config-sha", "B" * 64]),
            ("bad-model", ["--build-sha", BUILD_SHA, "--device-slot", "D1", "--model-sha", "nothex"]),
        )
        for name, extra in bad_cases:
            with self.subTest(case=name):
                emit_path = self.tmp / name / "G0-06.jsonl"
                code, report = run_main_json(
                    [str(m.FIXTURE_PATH), "--emit-jsonl", str(emit_path), *extra]
                )
                self.assertEqual(code, 2)
                self.assertFalse(report["ok"])
                self.assertIn("USAGE", [i["code"] for i in report["issues"]])
                self.assertFalse(emit_path.exists(), "invalid hash must not write evidence")

    def test_help_exits_zero_and_prints_usage(self):
        stdout = io.StringIO()
        with contextlib.redirect_stdout(stdout):
            code = m.main(["--help"])
        self.assertEqual(code, 0)
        text = stdout.getvalue()
        self.assertIn("usage:", text.lower())
        self.assertIn("--emit-jsonl", text)
        self.assertIn("--device-slot", text)

    def test_invalid_arguments_still_return_2_with_usage_error(self):
        stderr = io.StringIO()
        with contextlib.redirect_stderr(stderr):
            code, report = run_main_json([
                str(m.FIXTURE_PATH), "--device-slot", "D9", "--emit-jsonl", str(self.tmp / "x.jsonl")
            ])
        self.assertEqual(code, 2)
        self.assertIn("USAGE", [i["code"] for i in report["issues"]])
        self.assertIn("invalid choice", stderr.getvalue())

    def test_missing_config_and_fixture_report_hash_failed(self):
        missing = self.tmp / "missing"
        code, report = run_main_json([
            str(missing / "out.mp4"),
            "--config", str(missing / "manifest.json"),
            "--fixture", str(missing / "sync_markers.mp4"),
        ])
        self.assertNotEqual(code, 0)
        self.assertFalse(report["ok"])
        codes = [i["code"] for i in report["issues"]]
        self.assertEqual(codes.count("HASH_FAILED"), 2, codes)
        self.assertIn("INPUT_MISSING", codes)
        self.assertEqual(code, 5)
        self.assertIsNone(report["configSha"])
        self.assertIsNone(report["fixtureSha"])
        assert_required_fields(self, report)

        # Existing input, missing config only: HASH_FAILED even when tools are absent.
        with patch.object(m.shutil, "which", return_value=None):
            code2, report2 = run_main_json([str(m.FIXTURE_PATH), "--config", str(missing / "manifest.json")])
        self.assertNotEqual(code2, 0)
        self.assertFalse(report2["ok"])
        codes2 = [i["code"] for i in report2["issues"]]
        self.assertIn("HASH_FAILED", codes2)
        self.assertIn("TOOL_UNAVAILABLE", codes2)
        self.assertIsNone(report2["configSha"])

    def test_emit_jsonl_missing_default_hashes_writes_no_evidence(self):
        missing = self.tmp / "missing"
        emit_path = self.tmp / "nohash" / "G0-06.jsonl"
        code, report = run_main_json([
            str(missing / "out.mp4"),
            "--config", str(missing / "manifest.json"),
            "--emit-jsonl", str(emit_path),
            "--device-slot", "D1",
            "--build-sha", BUILD_SHA,
        ])
        self.assertNotEqual(code, 0)
        self.assertFalse(report["ok"])
        codes = [i["code"] for i in report["issues"]]
        self.assertIn("HASH_FAILED", codes)
        self.assertIn("EVIDENCE_NOT_WRITTEN", codes)
        self.assertFalse(emit_path.exists(), "unhashable inputs must not produce evidence")
        self.assertFalse(emit_path.parent.exists())


if __name__ == "__main__":
    unittest.main()
