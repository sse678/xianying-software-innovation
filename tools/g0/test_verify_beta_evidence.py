"""Tests for the Beta (Q0-08 / Q0-09) release gate verifier."""

import contextlib
import hashlib
import io
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
SCRIPT = HERE / "verify_beta_evidence.py"
sys.path.insert(0, str(HERE))

import verify_beta_evidence as vbe  # noqa: E402

BUILD = "1" * 64
MODEL = "2" * 64
CORPUS = "3" * 64
CONFIG = "4" * 64
STARTED = "2026-12-26T10:00:00.000Z"
FINISHED = "2026-12-26T10:00:05.000Z"
TRIAL_TASKS = ("beta.trial.film", "beta.trial.replacement", "beta.trial.caption")


def participant_hash(index) -> str:
    return hashlib.sha256(f"participant-{index}".encode("utf-8")).hexdigest()


def q009_record(device, index, value=True, success=True, error_code=None, **overrides):
    record = {
        "schemaVersion": "1.0.0",
        "runId": f"q009-{device}-{index:02d}",
        "gate": "Q0-09",
        "deviceSlot": device,
        "buildSha": BUILD,
        "modelSha": MODEL,
        "corpusSha": CORPUS,
        "configSha": CONFIG,
        "caseId": f"coldstart-{device}-{index:02d}",
        "metric": "beta.offline.coldstart",
        "metricType": "boolean",
        "unit": "boolean",
        "value": value,
        "success": success,
        "errorCode": error_code,
        "startedAtUtc": STARTED,
        "finishedAtUtc": FINISHED,
        "participantIdHash": None,
    }
    record.update(overrides)
    return record


def q009_records(d1_attempts=10, d2_attempts=10, d1_values=None, d2_values=None):
    items = []
    for device, attempts, values in (
        ("D1", d1_attempts, d1_values),
        ("D2", d2_attempts, d2_values),
    ):
        for index in range(attempts):
            value = True if values is None else values[index]
            items.append(q009_record(device, index, value=value))
    return items


def q008_record(participant_index, metric, value, metric_type="boolean",
                unit="boolean", success=True, error_code=None, **overrides):
    suffix = metric.rsplit(".", 1)[-1]
    record = {
        "schemaVersion": "1.0.0",
        "runId": f"q008-p{participant_index}-{suffix}",
        "gate": "Q0-08",
        "deviceSlot": "NA",
        "buildSha": BUILD,
        "modelSha": MODEL,
        "corpusSha": CORPUS,
        "configSha": CONFIG,
        "caseId": f"trial-p{participant_index}-{suffix}",
        "metric": metric,
        "metricType": metric_type,
        "unit": unit,
        "value": value,
        "success": success,
        "errorCode": error_code,
        "startedAtUtc": STARTED,
        "finishedAtUtc": FINISHED,
        "participantIdHash": participant_hash(participant_index),
    }
    record.update(overrides)
    return record


def q008_records(participants=6):
    items = []
    for index in range(1, participants + 1):
        for metric in TRIAL_TASKS:
            items.append(q008_record(index, metric, True))
        items.append(q008_record(index, "beta.trial.rating", 4,
                                 metric_type="number", unit="score"))
    return items


def junit_xml(tests=2, failures=0, errors=0, skipped=0):
    return (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        f'<testsuites tests="{tests}" failures="{failures}" errors="{errors}" skipped="{skipped}">\n'
        f'  <testsuite name="beta" tests="{tests}" failures="{failures}" errors="{errors}" skipped="{skipped}">\n'
        '    <testcase classname="beta" name="test_film" time="0.010"/>\n'
        '    <testcase classname="beta" name="test_coldstart" time="0.020"/>\n'
        "  </testsuite>\n"
        "</testsuites>\n"
    )


def to_jsonl(records) -> str:
    return "".join(json.dumps(record, ensure_ascii=False) + "\n" for record in records)


def _as_text(value) -> str:
    return value if isinstance(value, str) else to_jsonl(value)


def _put_file(root: Path, rel: str, content) -> str:
    raw = content if isinstance(content, bytes) else content.encode("utf-8")
    target = root / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes(raw)
    return hashlib.sha256(raw).hexdigest()


def build_evidence(root: Path, q008=None, q009=None, junit=None,
                   manifest_files=None, manifest_overrides=None,
                   write_manifest=True, extra_files=None):
    q008_text = to_jsonl(q008_records() if q008 is None else q008) if not isinstance(q008, str) else q008
    q009_text = to_jsonl(q009_records() if q009 is None else q009) if not isinstance(q009, str) else q009
    junit_text = junit_xml() if junit is None else junit

    files = {}
    files["gates/Q0-08.jsonl"] = _put_file(root, "gates/Q0-08.jsonl", q008_text)
    files["gates/Q0-09.jsonl"] = _put_file(root, "gates/Q0-09.jsonl", q009_text)
    files["junit/TEST-beta.xml"] = _put_file(root, "junit/TEST-beta.xml", junit_text)
    for rel, content in (extra_files or {}).items():
        files[rel] = _put_file(root, rel, content)

    listed = manifest_files(files) if manifest_files is not None else files
    manifest = {
        "schemaVersion": "1.0.0",
        "buildSha": BUILD,
        "modelSha": MODEL,
        "corpusSha": CORPUS,
        "configSha": CONFIG,
        "files": listed,
    }
    if manifest_overrides:
        manifest.update(manifest_overrides)
    if write_manifest:
        (root / "beta-manifest.json").write_text(
            json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
        )
    return manifest


def run_main(argv):
    stdout, stderr = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
        code = vbe.main(argv)
    return code, stdout.getvalue(), stderr.getvalue()


class VerifyBetaEvidenceTests(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.tmpdir = Path(self._tmp.name)
        self.root = self.tmpdir / "beta-evidence"
        self.root.mkdir()

    def assert_invalid(self, code, out, err, expected_codes):
        self.assertEqual(code, 1, f"stdout={out} stderr={err}")
        self.assertEqual(err, "")
        self.assertNotIn("Traceback", out)
        result = json.loads(out)
        self.assertEqual(result["status"], "INVALID")
        self.assertEqual(result["verdict"], "BETA_NO_GO")
        codes = {issue["code"] for issue in result["issues"]}
        for expected in expected_codes:
            self.assertIn(expected, codes, result["issues"])
        for issue in result["issues"]:
            self.assertEqual(set(issue), {"code", "message", "details"})
        return result

    # ---------------------------------------------------------------- a) valid

    def test_valid_evidence_verified_and_summary_matches_stdout(self):
        build_evidence(self.root)
        summary = self.tmpdir / "out" / "beta-summary.json"
        code, out, err = run_main([str(self.root), "--summary-out", str(summary)])
        self.assertEqual(code, 0, f"stdout={out} stderr={err}")
        self.assertEqual(err, "")
        result = json.loads(out)
        self.assertEqual(result["schemaVersion"], "1.0.0")
        self.assertEqual(result["status"], "VERIFIED")
        self.assertEqual(result["verdict"], "BETA_GO")
        self.assertEqual(result["issues"], [])
        self.assertTrue(all(result["checks"].values()), result["checks"])
        self.assertEqual(result["checks"], {
            "manifest": True,
            "checksums": True,
            "requiredEvidence": True,
            "junit": True,
            "contextHashes": True,
            "q008Trials": True,
            "q009Stability": True,
        })
        self.assertEqual(result["manifestContextSha256"], {
            "buildSha": BUILD, "modelSha": MODEL, "corpusSha": CORPUS, "configSha": CONFIG,
        })
        self.assertEqual(result["counts"]["manifestFiles"], 3)
        self.assertEqual(result["counts"]["junit"], {
            "files": ["junit/TEST-beta.xml"], "tests": 2,
            "failures": 0, "errors": 0, "skipped": 0,
        })
        self.assertEqual(result["counts"]["q008"], {
            "participants": 6, "completeParticipants": 6, "records": 24,
        })
        self.assertEqual(result["counts"]["q009"]["devices"], {
            "D1": {"attempts": 10, "successes": 10, "failedSamples": 0, "valueFalse": 0},
            "D2": {"attempts": 10, "successes": 10, "failedSamples": 0, "valueFalse": 0},
        })
        self.assertTrue(result["generatedAtUtc"].endswith("Z"))

        self.assertTrue(summary.is_file())
        summary_text = summary.read_text(encoding="utf-8")
        self.assertEqual(summary_text, out)
        self.assertEqual(json.loads(summary_text), result)
        self.assertEqual([p.name for p in summary.parent.iterdir()], ["beta-summary.json"])

    def test_nine_of_ten_successes_still_verified(self):
        q009 = q009_records(d1_values=[True] * 9 + [False])
        build_evidence(self.root, q009=q009)
        code, out, err = run_main([str(self.root)])
        self.assertEqual(code, 0, out + err)
        result = json.loads(out)
        self.assertEqual(result["status"], "VERIFIED")
        self.assertEqual(result["counts"]["q009"]["devices"]["D1"]["successes"], 9)
        self.assertEqual(result["counts"]["q009"]["devices"]["D1"]["valueFalse"], 1)

    def test_junit_single_testsuite_root_is_accepted(self):
        junit = (
            '<?xml version="1.0" encoding="utf-8"?>\n'
            '<testsuite name="beta" tests="1" failures="0" errors="0" skipped="0">\n'
            '  <testcase classname="beta" name="test_only" time="0.001"/>\n'
            "</testsuite>\n"
        )
        build_evidence(self.root, junit=junit)
        code, out, err = run_main([str(self.root)])
        self.assertEqual(code, 0, out + err)
        result = json.loads(out)
        self.assertEqual(result["counts"]["junit"]["tests"], 1)

    # ---------------------------------------------------------------- b) D1 8/10

    def test_d1_two_failures_is_insufficient_stability(self):
        q009 = q009_records(d1_values=[True] * 8 + [False, False])
        build_evidence(self.root, q009=q009)
        summary = self.tmpdir / "beta-summary.json"
        code, out, err = run_main([str(self.root), "--summary-out", str(summary)])
        result = self.assert_invalid(code, out, err, {"INSUFFICIENT_STABILITY_SAMPLES"})
        codes = {issue["code"] for issue in result["issues"]}
        self.assertNotIn("FAILED_SAMPLES", codes)
        issue = next(i for i in result["issues"] if i["code"] == "INSUFFICIENT_STABILITY_SAMPLES")
        self.assertEqual(issue["details"]["deviceSlot"], "D1")
        self.assertEqual(issue["details"]["attempts"], 10)
        self.assertEqual(issue["details"]["successes"], 8)
        self.assertEqual(issue["details"]["requiredSuccesses"], 9)
        self.assertFalse(result["checks"]["q009Stability"])
        self.assertFalse(summary.exists())
        self.assertEqual(sorted(p.name for p in self.tmpdir.iterdir()), ["beta-evidence"])

    # ---------------------------------------------------------------- c) 9 attempts

    def test_nine_attempts_only_is_insufficient_stability(self):
        build_evidence(self.root, q009=q009_records(d1_attempts=9))
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"INSUFFICIENT_STABILITY_SAMPLES"})
        issue = next(i for i in result["issues"] if i["code"] == "INSUFFICIENT_STABILITY_SAMPLES")
        self.assertEqual(issue["details"]["deviceSlot"], "D1")
        self.assertEqual(issue["details"]["attempts"], 9)
        self.assertEqual(issue["details"]["successes"], 9)
        self.assertEqual(result["counts"]["q009"]["devices"]["D2"]["attempts"], 10)

    # ---------------------------------------------------------------- d) missing D2

    def test_missing_d2_reports_missing_device_slot(self):
        build_evidence(self.root, q009=q009_records(d2_attempts=0))
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"MISSING_DEVICE_SLOT"})
        slots = [i["details"]["deviceSlot"] for i in result["issues"]
                 if i["code"] == "MISSING_DEVICE_SLOT"]
        self.assertEqual(slots, ["D2"])
        self.assertEqual(result["counts"]["q009"]["devices"]["D2"]["attempts"], 0)

    # ---------------------------------------------------------------- e) 5 participants

    def test_five_participants_is_insufficient(self):
        build_evidence(self.root, q008=q008_records(participants=5))
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"INSUFFICIENT_TRIAL_PARTICIPANTS"})
        codes = {issue["code"] for issue in result["issues"]}
        self.assertEqual(codes, {"INSUFFICIENT_TRIAL_PARTICIPANTS"})
        issue = result["issues"][0]
        self.assertEqual(issue["details"]["participants"], 5)
        self.assertEqual(issue["details"]["required"], 6)

    # ---------------------------------------------------------------- f) incomplete trial

    def test_missing_rating_and_film_false_are_incomplete_trial(self):
        records = q008_records()
        missing_rating_participant = participant_hash(1)
        film_false_participant = participant_hash(2)
        filtered = []
        for record in records:
            if (record["participantIdHash"] == missing_rating_participant
                    and record["metric"] == "beta.trial.rating"):
                continue
            if (record["participantIdHash"] == film_false_participant
                    and record["metric"] == "beta.trial.film"):
                record = dict(record, value=False)
            filtered.append(record)
        build_evidence(self.root, q008=filtered)
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"INCOMPLETE_TRIAL"})
        codes = {issue["code"] for issue in result["issues"]}
        self.assertEqual(codes, {"INCOMPLETE_TRIAL"})
        pairs = {(i["details"]["participantIdHash"], i["details"]["metric"], i["details"]["reason"])
                 for i in result["issues"] if i["code"] == "INCOMPLETE_TRIAL"}
        self.assertIn((missing_rating_participant, "beta.trial.rating", "MISSING"), pairs)
        self.assertIn((film_false_participant, "beta.trial.film", "VALUE_FALSE"), pairs)
        self.assertEqual(len(pairs), 2)
        self.assertEqual(result["counts"]["q008"]["participants"], 6)
        self.assertEqual(result["counts"]["q008"]["completeParticipants"], 4)
        self.assertFalse(result["checks"]["q008Trials"])

    def test_rating_out_of_range_is_incomplete_trial(self):
        records = q008_records()
        target = participant_hash(3)
        for index, record in enumerate(records):
            if record["participantIdHash"] == target and record["metric"] == "beta.trial.rating":
                records[index] = dict(record, value=6)
        build_evidence(self.root, q008=records)
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"INCOMPLETE_TRIAL"})
        issue = next(i for i in result["issues"] if i["code"] == "INCOMPLETE_TRIAL")
        self.assertEqual(issue["details"]["participantIdHash"], target)
        self.assertEqual(issue["details"]["metric"], "beta.trial.rating")
        self.assertEqual(issue["details"]["reason"], "OUT_OF_RANGE")

    # ---------------------------------------------------------------- g) junit

    def test_junit_failures_is_rejected(self):
        build_evidence(self.root, junit=junit_xml(tests=3, failures=1, errors=0))
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"JUNIT_FAILURES"})
        self.assertEqual({i["code"] for i in result["issues"]}, {"JUNIT_FAILURES"})
        details = result["issues"][0]["details"]
        self.assertEqual(details["failures"], 1)
        self.assertEqual(details["tests"], 3)
        self.assertFalse(result["checks"]["junit"])

    def test_junit_errors_is_rejected(self):
        build_evidence(self.root, junit=junit_xml(tests=3, failures=0, errors=2, skipped=1))
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"JUNIT_FAILURES"})
        details = result["issues"][0]["details"]
        self.assertEqual(details["errors"], 2)
        self.assertEqual(details["skipped"], 1)

    def test_junit_zero_tests_is_rejected(self):
        build_evidence(self.root, junit=junit_xml(tests=0, failures=0, errors=0))
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"NO_JUNIT_TESTS"})
        codes = {i["code"] for i in result["issues"]}
        self.assertNotIn("JUNIT_FAILURES", codes)
        self.assertFalse(result["checks"]["junit"])

    def test_invalid_junit_xml_is_rejected(self):
        build_evidence(self.root, junit="<testsuite tests='2'><testcase name='x'>")
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"INVALID_JUNIT_XML"})
        self.assertEqual({i["code"] for i in result["issues"]}, {"INVALID_JUNIT_XML"})
        self.assertFalse(result["checks"]["junit"])

    # ---------------------------------------------------------------- h) checksum

    def test_tampered_manifest_hash_is_checksum_mismatch(self):
        build_evidence(self.root)
        manifest_path = self.root / "beta-manifest.json"
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        manifest["files"]["gates/Q0-09.jsonl"] = "0" * 64
        manifest_path.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"CHECKSUM_MISMATCH"})
        self.assertEqual({i["code"] for i in result["issues"]}, {"CHECKSUM_MISMATCH"})
        details = result["issues"][0]["details"]
        self.assertEqual(details["file"], "gates/Q0-09.jsonl")
        self.assertEqual(details["expected"], "0" * 64)
        self.assertFalse(result["checks"]["checksums"])

    def test_tampered_file_content_is_checksum_mismatch(self):
        build_evidence(self.root)
        (self.root / "junit" / "TEST-beta.xml").write_text(
            '<testsuite tests="1" failures="0" errors="0"/>\n', encoding="utf-8"
        )
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"CHECKSUM_MISMATCH"})
        self.assertEqual({i["code"] for i in result["issues"]}, {"CHECKSUM_MISMATCH"})
        self.assertEqual(result["issues"][0]["details"]["file"], "junit/TEST-beta.xml")

    def test_manifest_missing_listed_file_is_checksum_mismatch(self):
        manifest = build_evidence(self.root, extra_files={"notes/extra.txt": "hello\n"})
        (self.root / "notes" / "extra.txt").unlink()
        self.assertIn("notes/extra.txt", manifest["files"])
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"CHECKSUM_MISMATCH"})
        details = result["issues"][0]["details"]
        self.assertEqual(details["file"], "notes/extra.txt")
        self.assertEqual(details["reason"], "MISSING_FILE")

    # ---------------------------------------------------------------- i) manifest / json errors

    def test_missing_manifest_is_structured_invalid_manifest(self):
        build_evidence(self.root, write_manifest=False)
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"INVALID_MANIFEST"})
        self.assertEqual({i["code"] for i in result["issues"]}, {"INVALID_MANIFEST"})
        self.assertEqual(result["issues"][0]["details"]["reason"], "MISSING")
        self.assertFalse(result["checks"]["manifest"])

    def test_manifest_invalid_json_is_structured_invalid_manifest(self):
        build_evidence(self.root)
        (self.root / "beta-manifest.json").write_text("{not-json", encoding="utf-8")
        code, out, err = run_main([str(self.root)])
        self.assert_invalid(code, out, err, {"INVALID_MANIFEST"})

    def test_invalid_json_line_is_structured_error(self):
        q009_text = to_jsonl(q009_records()) + "{not-json}\n"
        build_evidence(self.root, q009=q009_text)
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"INVALID_JSON"})
        self.assertEqual({i["code"] for i in result["issues"]}, {"INVALID_JSON"})
        details = result["issues"][0]["details"]
        self.assertEqual(details["file"], "gates/Q0-09.jsonl")
        self.assertEqual(details["line"], 21)
        self.assertFalse(result["checks"]["q009Stability"])

    def test_blank_line_is_invalid_json(self):
        q008_text = to_jsonl(q008_records()) + "\n"
        build_evidence(self.root, q008=q008_text)
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"INVALID_JSON"})
        details = result["issues"][0]["details"]
        self.assertEqual(details["file"], "gates/Q0-08.jsonl")
        self.assertEqual(details["reason"], "BLANK_LINE")

    def test_schema_validation_rejects_bad_q008_participant(self):
        records = q008_records()
        records[0] = dict(records[0], participantIdHash=None)
        build_evidence(self.root, q008=records)
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"SCHEMA_VALIDATION", "INCOMPLETE_TRIAL"})
        schema_issue = next(i for i in result["issues"] if i["code"] == "SCHEMA_VALIDATION")
        self.assertEqual(schema_issue["details"]["path"], "participantIdHash")
        self.assertEqual(schema_issue["details"]["file"], "gates/Q0-08.jsonl")

    def test_schema_rejects_additional_property_and_wrong_unit(self):
        records = q009_records()
        records[0] = dict(records[0], extraField="nope")
        records[1] = dict(records[1], metricType="boolean", unit="score")
        build_evidence(self.root, q009=records)
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"SCHEMA_VALIDATION"})
        schema_issues = [i for i in result["issues"] if i["code"] == "SCHEMA_VALIDATION"]
        self.assertEqual(len(schema_issues), 2)
        paths = {i["details"]["path"] for i in schema_issues}
        self.assertEqual(paths, {"$", "unit"})

    def test_manifest_unsafe_path_is_invalid_manifest(self):
        def add_unsafe(files):
            updated = dict(files)
            updated["../escape.txt"] = "0" * 64
            return updated

        build_evidence(self.root, manifest_files=add_unsafe)
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"INVALID_MANIFEST"})
        self.assertIn("../escape.txt",
                      [i["details"].get("file") for i in result["issues"]
                       if i["code"] == "INVALID_MANIFEST"])
        self.assertFalse(result["checks"]["manifest"])

    def test_manifest_missing_required_gate_entry_is_missing_evidence(self):
        def drop_q009(files):
            return {rel: digest for rel, digest in files.items() if rel != "gates/Q0-09.jsonl"}

        build_evidence(self.root, manifest_files=drop_q009)
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"MISSING_EVIDENCE"})
        details = [i["details"] for i in result["issues"] if i["code"] == "MISSING_EVIDENCE"]
        self.assertIn({"file": "gates/Q0-09.jsonl", "reason": "NOT_IN_MANIFEST"}, details)
        self.assertFalse(result["checks"]["requiredEvidence"])

    def test_manifest_missing_junit_pattern_is_missing_evidence(self):
        def rename_junit(files):
            return {("junit/other.xml" if rel == "junit/TEST-beta.xml" else rel): digest
                    for rel, digest in files.items()}

        build_evidence(self.root, manifest_files=rename_junit)
        # The renamed file is listed in the manifest but does not exist on disk.
        (self.root / "junit" / "TEST-beta.xml").rename(self.root / "junit" / "other.xml")
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"MISSING_EVIDENCE"})
        details = [i["details"] for i in result["issues"] if i["code"] == "MISSING_EVIDENCE"]
        self.assertIn({"pattern": "junit/TEST-*.xml", "reason": "NOT_IN_MANIFEST"}, details)
        self.assertFalse(result["checks"]["requiredEvidence"])
        self.assertFalse(result["checks"]["junit"])

    # ---------------------------------------------------------------- j) context hash

    def test_record_context_hash_mismatch(self):
        q009 = q009_records()
        q009[0] = dict(q009[0], configSha="9" * 64)
        build_evidence(self.root, q009=q009)
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"CONTEXT_HASH_MISMATCH"})
        self.assertEqual({i["code"] for i in result["issues"]}, {"CONTEXT_HASH_MISMATCH"})
        details = result["issues"][0]["details"]
        self.assertEqual(details["field"], "configSha")
        self.assertEqual(details["file"], "gates/Q0-09.jsonl")
        self.assertEqual(details["line"], 1)
        self.assertFalse(result["checks"]["contextHashes"])

    def test_q008_record_context_hash_mismatch(self):
        q008 = q008_records()
        q008[0] = dict(q008[0], modelSha="8" * 64)
        build_evidence(self.root, q008=q008)
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"CONTEXT_HASH_MISMATCH"})
        details = result["issues"][0]["details"]
        self.assertEqual(details["field"], "modelSha")
        self.assertEqual(details["file"], "gates/Q0-08.jsonl")
        self.assertEqual(details["line"], 1)

    # ---------------------------------------------------------------- k) failed samples

    def test_failed_sample_success_false_is_rejected(self):
        q009 = q009_records()
        q009[0] = dict(q009[0], value=False, success=False, errorCode="COLDSTART_TIMEOUT")
        build_evidence(self.root, q009=q009)
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"FAILED_SAMPLES"})
        self.assertEqual({i["code"] for i in result["issues"]}, {"FAILED_SAMPLES"})
        details = result["issues"][0]["details"]
        self.assertEqual(details["gate"], "Q0-09")
        self.assertEqual(details["line"], 1)
        self.assertEqual(details["errorCode"], "COLDSTART_TIMEOUT")
        self.assertNotIn("INSUFFICIENT_STABILITY_SAMPLES",
                         {i["code"] for i in result["issues"]})
        self.assertEqual(result["counts"]["q009"]["devices"]["D1"]["successes"], 9)

    def test_q008_failed_sample_reports_failed_samples(self):
        q008 = q008_records()
        target_index = next(
            index for index, record in enumerate(q008)
            if record["participantIdHash"] == participant_hash(4)
            and record["metric"] == "beta.trial.film"
        )
        q008[target_index] = dict(q008[target_index], success=False,
                                  errorCode="FILM_RENDER_FAILED")
        build_evidence(self.root, q008=q008)
        code, out, err = run_main([str(self.root)])
        result = self.assert_invalid(code, out, err, {"FAILED_SAMPLES", "INCOMPLETE_TRIAL"})
        failed = next(i for i in result["issues"] if i["code"] == "FAILED_SAMPLES")
        self.assertEqual(failed["details"]["gate"], "Q0-08")
        self.assertEqual(failed["details"]["errorCode"], "FILM_RENDER_FAILED")
        trial = next(i for i in result["issues"] if i["code"] == "INCOMPLETE_TRIAL")
        self.assertEqual(trial["details"]["reason"], "NOT_SUCCESS")

    # ---------------------------------------------------------------- l) CLI / IO / summary

    def test_invalid_arguments_return_2_with_structured_stderr(self):
        build_evidence(self.root)
        for argv in (
            [str(self.root), "--unknown-flag"],
            [str(self.root), str(self.root)],
            ["--summary-out"],
        ):
            with self.subTest(argv=argv):
                code, out, err = run_main(argv)
                self.assertEqual(code, 2)
                self.assertEqual(out, "")
                payload = json.loads(err)
                self.assertEqual(payload["code"], "INVALID_ARGUMENTS")
                self.assertIn("message", payload)

    def test_missing_or_non_directory_evidence_dir_returns_2(self):
        missing = self.tmpdir / "does-not-exist"
        code, out, err = run_main([str(missing)])
        self.assertEqual(code, 2)
        self.assertEqual(out, "")
        payload = json.loads(err)
        self.assertEqual(payload["code"], "EVIDENCE_DIR_NOT_FOUND")
        self.assertIn("message", payload)

        a_file = self.tmpdir / "not-a-dir.txt"
        a_file.write_text("x", encoding="utf-8")
        code, out, err = run_main([str(a_file)])
        self.assertEqual(code, 2)
        self.assertEqual(out, "")
        self.assertEqual(json.loads(err)["code"], "INVALID_EVIDENCE_DIR")

    def test_summary_write_failure_returns_2_and_leaves_no_partial_file(self):
        build_evidence(self.root)
        target_dir = self.tmpdir / "taken-dir"
        target_dir.mkdir()
        code, out, err = run_main([str(self.root), "--summary-out", str(target_dir)])
        self.assertEqual(code, 2)
        self.assertEqual(out, "")
        payload = json.loads(err)
        self.assertEqual(payload["code"], "SUMMARY_WRITE_FAILED")
        self.assertTrue(target_dir.is_dir())
        self.assertEqual(list(target_dir.iterdir()), [])
        self.assertEqual(sorted(p.name for p in self.tmpdir.iterdir()),
                         ["beta-evidence", "taken-dir"])

    def test_summary_parent_is_file_returns_2_without_artifacts(self):
        build_evidence(self.root)
        blocker = self.tmpdir / "blocker"
        blocker.write_text("i am a file", encoding="utf-8")
        summary = blocker / "summary.json"
        code, out, err = run_main([str(self.root), "--summary-out", str(summary)])
        self.assertEqual(code, 2)
        self.assertEqual(out, "")
        self.assertEqual(json.loads(err)["code"], "SUMMARY_WRITE_FAILED")
        self.assertEqual(blocker.read_text(encoding="utf-8"), "i am a file")
        self.assertEqual(sorted(p.name for p in self.tmpdir.iterdir()),
                         ["beta-evidence", "blocker"])

    def test_invalid_evidence_never_writes_summary(self):
        build_evidence(self.root, q008=q008_records(participants=5))
        summary = self.tmpdir / "should-not-exist.json"
        code, out, err = run_main([str(self.root), "--summary-out", str(summary)])
        self.assertEqual(code, 1)
        self.assertEqual(err, "")
        self.assertFalse(summary.exists())
        self.assertFalse(any(p.name.endswith(".tmp") for p in self.tmpdir.iterdir()))

    def test_subprocess_cli_exit_codes(self):
        build_evidence(self.root)
        summary = self.tmpdir / "sub" / "beta-summary.json"
        env = dict(os.environ, PYTHONUTF8="1")
        proc = subprocess.run(
            [sys.executable, str(SCRIPT), str(self.root), "--summary-out", str(summary)],
            capture_output=True, text=True, encoding="utf-8", env=env,
        )
        if proc.returncode != 0:
            self.fail(f"rc={proc.returncode} stdout={proc.stdout} stderr={proc.stderr}")
        self.assertEqual(proc.stderr, "")
        result = json.loads(proc.stdout)
        self.assertEqual(result["status"], "VERIFIED")
        self.assertEqual(result["verdict"], "BETA_GO")
        self.assertEqual(summary.read_text(encoding="utf-8"), proc.stdout)

        proc_missing = subprocess.run(
            [sys.executable, str(SCRIPT), str(self.tmpdir / "missing-dir")],
            capture_output=True, text=True, encoding="utf-8", env=env,
        )
        self.assertEqual(proc_missing.returncode, 2)
        self.assertEqual(proc_missing.stdout, "")
        payload = json.loads(proc_missing.stderr)
        self.assertEqual(payload["code"], "EVIDENCE_DIR_NOT_FOUND")

        proc_invalid = subprocess.run(
            [sys.executable, str(SCRIPT), str(self.root), "--bogus"],
            capture_output=True, text=True, encoding="utf-8", env=env,
        )
        self.assertEqual(proc_invalid.returncode, 2)
        self.assertEqual(json.loads(proc_invalid.stderr)["code"], "INVALID_ARGUMENTS")


if __name__ == "__main__":
    unittest.main()
