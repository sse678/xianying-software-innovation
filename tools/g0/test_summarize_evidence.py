import contextlib
import hashlib
import io
import json
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

try:
    from summarize_evidence import (
        EvidenceError,
        main,
        summarize_jsonl,
    )
except ImportError:
    EvidenceError = Exception
    main = None
    summarize_jsonl = None


HASH_A = "a" * 64
HASH_B = "b" * 64
HASH_C = "c" * 64
HASH_D = "d" * 64
HASH_E = "e" * 64
HASH_F = "f" * 64


def record(**overrides):
    value = {
        "schemaVersion": "1.0.0",
        "runId": "run-001",
        "sampleIndex": 0,
        "gate": "G0-03",
        "deviceSlot": "D1",
        "buildSha": HASH_A,
        "appVersion": "0.1.0-g0",
        "cacheState": "WARM",
        "thermalState": "NORMAL",
        "caseId": "query-hot",
        "metric": "query.latency",
        "metricType": "latency",
        "unit": "ms",
        "value": 120.0,
        "success": True,
        "errorCode": None,
        "clockSource": "ANDROID_ELAPSED_REALTIME",
        "startedAtUtc": "2026-12-23T10:00:00.000Z",
        "finishedAtUtc": "2026-12-23T10:00:00.120Z",
        "modelSha": HASH_B,
        "corpusSha": HASH_C,
        "fixtureSha": None,
        "configSha": HASH_D,
        "outputSha": None,
    }
    value.update(overrides)
    return value


def jsonl(items):
    return "\n".join(json.dumps(item, ensure_ascii=False) for item in items) + "\n"


class EvidenceSummaryTests(unittest.TestCase):
    def test_nearest_rank_p95_excludes_failed_values(self):
        records = [
            record(sampleIndex=i, value=float(i + 1))
            for i in range(100)
        ]
        records.append(
            record(
                sampleIndex=100,
                value=None,
                success=False,
                errorCode="RENDER_FAILED",
            )
        )

        result = summarize_jsonl(jsonl(records))
        group = result["groups"][0]

        self.assertEqual(group["sampleCount"], 101)
        self.assertEqual(group["successCount"], 100)
        self.assertEqual(group["failureCount"], 1)
        self.assertEqual(group["stats"]["minMs"], 1)
        self.assertEqual(group["stats"]["p50Ms"], 50)
        self.assertEqual(group["stats"]["p95Ms"], 95)
        self.assertEqual(group["stats"]["maxMs"], 100)
        self.assertEqual(result["invalidCount"], 0)

    def test_records_are_grouped_by_device_cache_and_metric(self):
        records = [
            record(runId="r1", sampleIndex=0),
            record(runId="r1", sampleIndex=1, value=130.0),
            record(runId="r2", sampleIndex=0, deviceSlot="D2"),
            record(runId="r3", sampleIndex=0, cacheState="COLD"),
            record(
                runId="r4",
                sampleIndex=0,
                metric="render.sync",
                metricType="offset",
                value=8.0,
            ),
        ]

        result = summarize_jsonl(jsonl(records))

        self.assertEqual(len(result["groups"]), 4)
        d1_warm = next(
            group
            for group in result["groups"]
            if group["key"]["deviceSlot"] == "D1"
            and group["key"]["cacheState"] == "WARM"
            and group["key"]["metric"] == "query.latency"
        )
        self.assertEqual(d1_warm["sampleCount"], 2)
        self.assertEqual(d1_warm["runIds"], ["r1"])

    def test_rate_and_boolean_metrics_do_not_receive_percentiles(self):
        records = [
            record(
                runId="rate",
                sampleIndex=0,
                metric="index.rate",
                metricType="rate",
                unit="items_per_second",
                value=15.0,
            ),
            record(
                runId="rate",
                sampleIndex=1,
                metric="index.rate",
                metricType="rate",
                unit="items_per_second",
                value=17.0,
            ),
            record(
                runId="bool",
                sampleIndex=0,
                metric="pts.monotonic",
                metricType="boolean",
                unit="boolean",
                value=True,
            ),
            record(
                runId="bool",
                sampleIndex=1,
                metric="pts.monotonic",
                metricType="boolean",
                unit="boolean",
                value=False,
            ),
        ]

        groups = summarize_jsonl(jsonl(records))["groups"]
        rate_group = next(g for g in groups if g["key"]["metric"] == "index.rate")
        bool_group = next(g for g in groups if g["key"]["metric"] == "pts.monotonic")

        self.assertEqual(rate_group["stats"], {"min": 15.0, "mean": 16.0, "max": 17.0})
        self.assertNotIn("p95Ms", rate_group["stats"])
        self.assertEqual(bool_group["stats"]["trueCount"], 1)
        self.assertEqual(bool_group["stats"]["falseCount"], 1)
        self.assertNotIn("p95Ms", bool_group["stats"])

    def test_rejects_nan_infinity_and_numeric_boolean_for_latency(self):
        bad_numeric = jsonl([record()]).replace('"value": 120.0', '"value": NaN')
        with self.assertRaises(EvidenceError) as context:
            summarize_jsonl(bad_numeric)
        self.assertEqual(context.exception.code, "INVALID_JSON")

        with self.assertRaises(EvidenceError):
            summarize_jsonl(jsonl([record(value=float("inf"))]))

        with self.assertRaises(EvidenceError):
            summarize_jsonl(jsonl([record(value=True)]))

        overflow = jsonl([record()]).replace('"value": 120.0', '"value": 1e309')
        with self.assertRaises(EvidenceError):
            summarize_jsonl(overflow)

    def test_rejects_unknown_private_fields_and_bad_enums(self):
        for extra in (
            {"absolutePath": "/private/photo.jpg"},
            {"fileName": "selfie.jpg"},
            {"token": "secret"},
            {"deviceSerial": "SERIAL"},
        ):
            with self.subTest(extra=extra):
                with self.assertRaises(EvidenceError):
                    summarize_jsonl(jsonl([record(**extra)]))

        for override in (
            {"schemaVersion": "2.0.0"},
            {"gate": "G9"},
            {"metricType": "unknown"},
            {"unit": "seconds"},
            {"cacheState": "HOT"},
            {"thermalState": "COOL"},
        ):
            with self.subTest(override=override):
                with self.assertRaises(EvidenceError):
                    summarize_jsonl(jsonl([record(**override)]))

    def test_rejects_missing_gate_specific_hashes(self):
        with self.assertRaises(EvidenceError):
            summarize_jsonl(jsonl([record(modelSha=None)]))

        with self.assertRaises(EvidenceError):
            summarize_jsonl(
                jsonl(
                    [
                        record(
                            gate="G0-05",
                            deviceSlot="D1",
                            fixtureSha=None,
                            configSha=HASH_D,
                            outputSha=HASH_F,
                        )
                    ]
                )
            )

    def test_rejects_duplicate_sample_and_reversed_time(self):
        duplicate = [record(sampleIndex=4), record(sampleIndex=4, value=121.0)]
        with self.assertRaises(EvidenceError) as context:
            summarize_jsonl(jsonl(duplicate))
        self.assertEqual(context.exception.code, "DUPLICATE_SAMPLE")

        with self.assertRaises(EvidenceError) as context:
            summarize_jsonl(
                jsonl(
                    [
                        record(
                            finishedAtUtc="2026-12-23T09:59:59.000Z",
                        )
                    ]
                )
            )
        self.assertEqual(context.exception.code, "SEMANTIC_VALIDATION")

        with self.assertRaises(EvidenceError) as context:
            summarize_jsonl(
                jsonl(
                    [
                        record(
                            startedAtUtc="2026-13-40T10:00:00.000Z",
                        )
                    ]
                )
            )
        self.assertEqual(context.exception.code, "SEMANTIC_VALIDATION")

    def test_output_contains_input_hash_tool_version_and_deterministic_groups(self):
        text = jsonl(
            [
                record(runId="r2", sampleIndex=0, deviceSlot="D2"),
                record(runId="r1", sampleIndex=0, deviceSlot="D1"),
            ]
        )
        result = summarize_jsonl(text)

        self.assertEqual(
            result["inputSha256"],
            hashlib.sha256(text.encode("utf-8")).hexdigest(),
        )
        self.assertEqual(result["schemaVersion"], "1.0.0")
        self.assertEqual(result["toolVersion"], "1.0.0")
        self.assertEqual(
            [group["key"]["deviceSlot"] for group in result["groups"]],
            ["D1", "D2"],
        )

    def test_cli_exit_codes_and_no_statistics_on_invalid_input(self):
        valid = jsonl([record()])
        with tempfile.TemporaryDirectory() as tmp:
            valid_path = Path(tmp) / "valid.jsonl"
            invalid_path = Path(tmp) / "invalid.jsonl"
            valid_path.write_text(valid, encoding="utf-8")
            invalid_path.write_text("{not-json}\n", encoding="utf-8")

            stdout = io.StringIO()
            stderr = io.StringIO()
            with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
                code = main([str(valid_path)])
            self.assertEqual(code, 0)
            self.assertEqual(json.loads(stdout.getvalue())["recordCount"], 1)

            stdout = io.StringIO()
            stderr = io.StringIO()
            with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
                code = main([str(invalid_path)])
            self.assertEqual(code, 1)
            self.assertEqual(stdout.getvalue(), "")
            self.assertIn("INVALID_JSON", stderr.getvalue())

            stdout = io.StringIO()
            stderr = io.StringIO()
            with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
                code = main([str(Path(tmp) / "missing.jsonl")])
            self.assertEqual(code, 2)
            self.assertEqual(stdout.getvalue(), "")
            self.assertIn("CLI_ERROR", stderr.getvalue())

    def test_cli_input_hash_uses_original_bytes_with_crlf(self):
        raw = jsonl([record()]).replace("\n", "\r\n").encode("utf-8")
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "crlf.jsonl"
            path.write_bytes(raw)
            stdout = io.StringIO()
            stderr = io.StringIO()
            with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
                code = main([str(path)])

        self.assertEqual(code, 0)
        self.assertEqual(stderr.getvalue(), "")
        self.assertEqual(
            json.loads(stdout.getvalue())["inputSha256"],
            hashlib.sha256(raw).hexdigest(),
        )

    def test_checked_in_valid_fixture_is_accepted(self):
        text = (HERE / "testdata" / "valid_measurements.jsonl").read_text(encoding="utf-8")
        result = summarize_jsonl(text)
        self.assertEqual(result["recordCount"], 2)
        self.assertEqual(result["groups"][0]["stats"]["p95Ms"], 190.25)

    def test_jsonschema_dependency_is_pinned(self):
        requirements = (HERE / "requirements.txt").read_text(encoding="utf-8")
        self.assertIn("jsonschema==4.23.0", requirements)


if __name__ == "__main__":
    unittest.main()
