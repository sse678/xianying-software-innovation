"""Offline unit tests for collect_beta_evidence.py (no real device / ffmpeg needed)."""

from __future__ import annotations

import contextlib
import hashlib
import io
import json
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path
from types import SimpleNamespace

from jsonschema import Draft202012Validator

HERE = Path(__file__).resolve().parent
SCRIPT = HERE / "collect_beta_evidence.py"
sys.path.insert(0, str(HERE))

import collect_beta_evidence as cbe  # noqa: E402
import verify_beta_evidence as vbe  # noqa: E402

PY = sys.executable
BUILD = "1" * 64
MODEL = "2" * 64
CORPUS = "3" * 64
CONFIG = "4" * 64

PASS_INSTRUMENTATION = (
    "INSTRUMENTATION_STATUS: class=com.xianying.beta.BetaE2ETest\n"
    "INSTRUMENTATION_STATUS: current=1\n"
    "INSTRUMENTATION_STATUS: method=fullVerticalChainScanPlanRenderEditReexport\n"
    "INSTRUMENTATION_STATUS: numTests=1\n"
    "INSTRUMENTATION_STATUS_CODE: 1\n"
    "INSTRUMENTATION_STATUS: class=com.xianying.beta.BetaE2ETest\n"
    "INSTRUMENTATION_STATUS: current=1\n"
    "INSTRUMENTATION_STATUS: method=fullVerticalChainScanPlanRenderEditReexport\n"
    "INSTRUMENTATION_STATUS: numTests=1\n"
    "INSTRUMENTATION_STATUS_CODE: 0\n"
    "INSTRUMENTATION_RESULT: stream=\n"
    "Time: 3.210\n\n"
    "OK (1 test)\n\n"
    "INSTRUMENTATION_CODE: -1\n"
)

FAIL_INSTRUMENTATION = (
    "INSTRUMENTATION_STATUS: class=com.xianying.beta.BetaE2ETest\n"
    "INSTRUMENTATION_STATUS: method=fullVerticalChainScanPlanRenderEditReexport\n"
    "INSTRUMENTATION_STATUS: numTests=1\n"
    "INSTRUMENTATION_STATUS_CODE: 1\n"
    "INSTRUMENTATION_STATUS: class=com.xianying.beta.BetaE2ETest\n"
    "INSTRUMENTATION_STATUS: method=fullVerticalChainScanPlanRenderEditReexport\n"
    "INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: expected mp4\n"
    "  at com.xianying.beta.BetaE2ETest.test(BetaE2ETest.kt:100)\n"
    "  at androidx.test.runner.AndroidJUnitRunner.main(Unknown Source)\n"
    "INSTRUMENTATION_STATUS_CODE: -2\n"
    "INSTRUMENTATION_RESULT: stream=\n"
    "Time: 1.000\n\n"
    "FAILURES!!!\n"
    "Tests run: 1,  Failures: 1\n\n"
    "INSTRUMENTATION_CODE: 0\n"
)


class FakeAdbRunner:
    """Simulates ``adb -s <serial> ...`` commands and records every invocation."""

    def __init__(self):
        self.airplane_on = False
        self.airplane_broken = False
        self.inst_calls = 0
        self.fail_inst_calls = set()  # 0-based instrumentation call indices
        self.fail_pull = False
        self.ls_empty = False
        self.device_online = True
        self.commands: list[list[str]] = []

    def __call__(self, cmd: list[str]):
        self.commands.append(list(cmd))
        if cmd[:1] == ["git"]:
            return SimpleNamespace(returncode=0, stdout="a" * 40 + "\n", stderr="")
        assert cmd[0] == "adb", f"unexpected command: {cmd}"
        if cmd[1:3] != ["-s", cmd[2]]:
            raise AssertionError(f"missing -s serial in {cmd}")
        rest = cmd[3:]
        if rest == ["get-state"]:
            if self.device_online:
                return SimpleNamespace(returncode=0, stdout="device\n", stderr="")
            return SimpleNamespace(returncode=1, stdout="", stderr="offline\n")

        # shell commands
        if rest and rest[0] == "shell":
            shell = rest[1:]
        elif rest and rest[0] == "pull":
            if self.fail_pull:
                return SimpleNamespace(returncode=1, stdout="", stderr="pull failed")
            local = Path(rest[-1])
            local.parent.mkdir(parents=True, exist_ok=True)
            local.write_bytes(b"fake-mp4-bytes")
            return SimpleNamespace(returncode=0, stdout="ok", stderr="")
        else:
            raise AssertionError(f"unexpected adb args: {rest}")

        if shell[:4] == ["settings", "put", "global", "airplane_mode_on"]:
            if not self.airplane_broken:
                self.airplane_on = shell[4] == "1"
            return SimpleNamespace(returncode=0, stdout="", stderr="")
        if shell[:4] == ["settings", "get", "global", "airplane_mode_on"]:
            return SimpleNamespace(
                returncode=0, stdout=("1\n" if self.airplane_on else "0\n"), stderr=""
            )
        if shell and shell[0] == "am" and shell[1] == "broadcast":
            return SimpleNamespace(returncode=0, stdout="Broadcast completed\n", stderr="")
        if shell[:2] == ["am", "force-stop"]:
            return SimpleNamespace(returncode=0, stdout="", stderr="")
        if shell[:3] == ["am", "start", "-W"]:
            return SimpleNamespace(
                returncode=0,
                stdout="Status: ok\nThisTime: 100\nTotalTime: 140\nComplete\n",
                stderr="",
            )
        if shell[:2] == ["am", "instrument"]:
            idx = self.inst_calls
            self.inst_calls += 1
            if idx in self.fail_inst_calls:
                return SimpleNamespace(returncode=0, stdout=FAIL_INSTRUMENTATION, stderr="")
            return SimpleNamespace(returncode=0, stdout=PASS_INSTRUMENTATION, stderr="")
        if shell[:2] == ["ls", "-t"]:
            if self.ls_empty:
                return SimpleNamespace(returncode=0, stdout="", stderr="")
            return SimpleNamespace(
                returncode=0,
                stdout=f"/sdcard/Movies/Xianying/out_{self.inst_calls}.mp4\nolder.mp4\n",
                stderr="",
            )
        raise AssertionError(f"unhandled shell command: {shell}")


class FakeFilmVerifier:
    def __init__(self):
        self.ok = True
        self.fail_paths = set()
        self.calls: list[str] = []

    def __call__(self, path):
        self.calls.append(str(path))
        ok = self.ok and Path(path).name not in self.fail_paths
        return (True, None) if ok else (False, "FILM_NOT_PLAYABLE")


def make_q008_records() -> list[dict]:
    """Test-only fixture: 6 synthetic participants for the gate verifier.

    Production code NEVER generates Q0-08 records; this fixture exists solely to
    test that ``verify_beta_evidence.main`` returns 0 when given complete evidence.
    """
    records = []
    stamp = "2026-12-26T10:00:00.000Z"
    for i in range(1, 7):
        phash = hashlib.sha256(f"participant-{i}".encode("utf-8")).hexdigest()
        base = {
            "schemaVersion": "1.0.0",
            "gate": "Q0-08",
            "deviceSlot": "NA",
            "buildSha": BUILD,
            "modelSha": MODEL,
            "corpusSha": CORPUS,
            "configSha": CONFIG,
            "success": True,
            "errorCode": None,
            "startedAtUtc": stamp,
            "finishedAtUtc": stamp,
            "participantIdHash": phash,
        }
        for metric in ("beta.trial.film", "beta.trial.replacement", "beta.trial.caption"):
            records.append({
                **base,
                "runId": f"trial-{i}-{metric.rsplit('.', 1)[-1]}",
                "caseId": f"trial-{i}-{metric.rsplit('.', 1)[-1]}",
                "metric": metric,
                "metricType": "boolean",
                "unit": "boolean",
                "value": True,
            })
        records.append({
            **base,
            "runId": f"trial-{i}-rating",
            "caseId": f"trial-{i}-rating",
            "metric": "beta.trial.rating",
            "metricType": "number",
            "unit": "score",
            "value": 5,
        })
    return records


class CollectBetaEvidenceTests(unittest.TestCase):
    def setUp(self):
        self.tmp_ctx = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp_ctx.cleanup)
        self.tmp = Path(self.tmp_ctx.name)
        self.evidence_dir = self.tmp / ".beta-evidence"
        self.fake_adb = FakeAdbRunner()
        self.fake_film = FakeFilmVerifier()
        self.schema = json.loads(
            (HERE / "beta_evidence_schema.json").read_text(encoding="utf-8")
        )
        self.validator = Draft202012Validator(self.schema)

    def q09_args(self, slot="D1", attempts=10, extra=None):
        args = [
            "q09",
            "--evidence-dir", str(self.evidence_dir),
            "--serial", f"serial-{slot}",
            "--slot", slot,
            "--attempts", str(attempts),
            "--build-sha", BUILD,
            "--model-sha", MODEL,
            "--corpus-sha", CORPUS,
            "--config-sha", CONFIG,
        ]
        return args + list(extra or [])

    def run_q09(self, slot="D1", attempts=10, extra=None):
        stderr = io.StringIO()
        with contextlib.redirect_stderr(stderr), contextlib.redirect_stdout(io.StringIO()):
            rc = cbe.main(
                self.q09_args(slot, attempts, extra),
                runner=self.fake_adb,
                film_verifier=self.fake_film,
            )
        return rc, stderr.getvalue()

    def read_q009_records(self) -> list[dict]:
        path = self.evidence_dir / "gates" / "Q0-09.jsonl"
        return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines()]

    # ------------------------------------------------------------- parser tests

    def test_parse_all_pass_generates_valid_junit(self):
        xml_text = cbe.parse_instrumentation_output(PASS_INSTRUMENTATION)
        root = ET.fromstring(xml_text)
        self.assertEqual(root.tag, "testsuite")
        self.assertEqual(root.attrib["tests"], "1")
        self.assertEqual(root.attrib["failures"], "0")
        self.assertEqual(root.attrib["errors"], "0")
        self.assertEqual(len(root.findall("testcase")), 1)

    def test_parse_failure_emits_failure_and_multiline_stack(self):
        xml_text = cbe.parse_instrumentation_output(FAIL_INSTRUMENTATION)
        root = ET.fromstring(xml_text)
        self.assertEqual(root.attrib["failures"], "1")
        failure = root.find("./testcase/failure")
        self.assertIsNotNone(failure)
        self.assertIn("java.lang.AssertionError: expected mp4", failure.text)
        self.assertIn("at androidx.test.runner.AndroidJUnitRunner.main", failure.text)

    def test_parse_ignored_and_assumption_codes_emit_skipped(self):
        sample = (
            "INSTRUMENTATION_STATUS: class=pkg.T\nINSTRUMENTATION_STATUS: method=a\n"
            "INSTRUMENTATION_STATUS_CODE: 1\n"
            "INSTRUMENTATION_STATUS: class=pkg.T\nINSTRUMENTATION_STATUS: method=a\n"
            "INSTRUMENTATION_STATUS_CODE: -3\n"
            "INSTRUMENTATION_STATUS: class=pkg.T\nINSTRUMENTATION_STATUS: method=b\n"
            "INSTRUMENTATION_STATUS_CODE: 1\n"
            "INSTRUMENTATION_STATUS: class=pkg.T\nINSTRUMENTATION_STATUS: method=b\n"
            "INSTRUMENTATION_STATUS_CODE: -4\n"
            "OK (0 tests)\nINSTRUMENTATION_CODE: -1\n"
        )
        root = ET.fromstring(cbe.parse_instrumentation_output(sample))
        self.assertEqual(root.attrib["tests"], "2")
        self.assertEqual(root.attrib["skipped"], "2")
        self.assertEqual(root.attrib["failures"], "0")
        self.assertEqual(len(root.findall("./testcase/skipped")), 2)

    def test_parse_minus_one_status_code_is_pass(self):
        sample = (
            "INSTRUMENTATION_STATUS: class=pkg.T\nINSTRUMENTATION_STATUS: method=ok\n"
            "INSTRUMENTATION_STATUS_CODE: 1\n"
            "INSTRUMENTATION_STATUS: class=pkg.T\nINSTRUMENTATION_STATUS: method=ok\n"
            "INSTRUMENTATION_STATUS_CODE: -1\n"
        )
        root = ET.fromstring(cbe.parse_instrumentation_output(sample))
        self.assertEqual(root.attrib["tests"], "1")
        self.assertEqual(root.attrib["failures"], "0")

    def test_instrumentation_xml_satisfies_verify_beta_junit_rules(self):
        collector = vbe.IssueCollector()
        raw = cbe.parse_instrumentation_output(PASS_INSTRUMENTATION).encode("utf-8")
        stats = vbe._parse_junit(raw, "junit/TEST-inst.xml", collector)
        self.assertEqual(collector.issues, [])
        self.assertEqual(stats["tests"], 1)
        self.assertEqual(stats["failures"], 0)
        # Crash without testcases must not silently produce a passing empty suite.
        crash_xml = ET.fromstring(
            cbe.parse_instrumentation_output("FAILURES!!!\nINSTRUMENTATION_CODE: 0\n")
        )
        self.assertEqual(crash_xml.attrib["failures"], "1")

    # ------------------------------------------------------------- junit modes

    def test_junit_mode_copies_gradle_results_and_converts_log(self):
        src_dir = self.tmp / "test-results"
        src_dir.mkdir()
        (src_dir / "TEST-unit.xml").write_text(
            '<testsuite name="u" tests="1" failures="0" errors="0"><testcase name="t"/></testsuite>',
            encoding="utf-8",
        )
        log_path = self.tmp / "device.log"
        log_path.write_text(PASS_INSTRUMENTATION, encoding="utf-8")
        rc = cbe.main(
            [
                "junit",
                "--evidence-dir", str(self.evidence_dir),
                "--test-results-dir", str(src_dir),
                "--from-instrumentation-log", str(log_path),
            ],
            runner=self.fake_adb,
        )
        self.assertEqual(rc, 0)
        self.assertTrue((self.evidence_dir / "junit" / "TEST-unit.xml").is_file())
        converted = list((self.evidence_dir / "junit").glob("TEST-device*.xml"))
        self.assertEqual(len(converted), 1)
        ET.fromstring(converted[0].read_bytes())

    def test_run_instrumentation_mode_writes_log_and_junit(self):
        rc = cbe.main(
            [
                "run-instrumentation",
                "--evidence-dir", str(self.evidence_dir),
                "--serial", "dev-1",
                "--class", "com.xianying.beta.BetaE2ETest",
            ],
            runner=self.fake_adb,
        )
        self.assertEqual(rc, 0)
        self.assertEqual(len(list((self.evidence_dir / "logs").glob("*.log"))), 1)
        xml_files = list((self.evidence_dir / "junit").glob("TEST-*.xml"))
        self.assertEqual(len(xml_files), 1)
        self.assertIn(b'tests="1"', xml_files[0].read_bytes())

    # ------------------------------------------------------------- q09 tests

    def test_q09_ten_success_records_match_schema_and_verifier_fields(self):
        rc, err = self.run_q09("D1", 10)
        self.assertEqual(rc, 0, err)
        records = self.read_q009_records()
        self.assertEqual(len(records), 10)
        for idx, rec in enumerate(records):
            self.assertEqual(list(self.validator.iter_errors(rec)), [])
            self.assertEqual(rec["gate"], "Q0-09")
            self.assertEqual(rec["deviceSlot"], "D1")
            self.assertEqual(rec["caseId"], f"coldstart-{idx}")
            self.assertIs(rec["value"], True)
            self.assertIs(rec["success"], True)
            self.assertIsNone(rec["errorCode"])
            self.assertEqual(rec["metric"], "beta.offline.coldstart")
            self.assertEqual(rec["metricType"], "boolean")
            self.assertEqual(rec["unit"], "boolean")
            self.assertIsNone(rec["participantIdHash"])
        films = list((self.evidence_dir / "films").glob("D1-attempt-*.mp4"))
        self.assertEqual(len(films), 10)
        # Airplane mode was verified as on before attempts started.
        self.assertEqual(self.fake_adb.airplane_on, True)

    def test_q09_two_render_failures_rejected_by_gate_with_insufficient_samples(self):
        self.fake_adb.fail_inst_calls = {2, 5}
        rc, _ = self.run_q09("D1", 10)
        self.assertEqual(rc, 0)  # collection itself completed; gate decides pass/fail
        rc, _ = self.run_q09("D2", 10)
        self.assertEqual(rc, 0)
        records = self.read_q009_records()
        failed = [r for r in records if r["deviceSlot"] == "D1" and not r["value"]]
        self.assertEqual(len(failed), 2)
        for rec in failed:
            self.assertIs(rec["success"], True)
            self.assertEqual(rec["errorCode"], "RENDER_FAILED")
            self.assertEqual(list(self.validator.iter_errors(rec)), [])

        # Complete the remaining evidence to isolate Q0-09 failure.
        self._write_valid_junit()
        trial_path = self.tmp / "trial.jsonl"
        trial_path.write_text(
            "".join(json.dumps(r) + "\n" for r in make_q008_records()), encoding="utf-8"
        )
        manifest_rc = cbe.main([
            "manifest",
            "--evidence-dir", str(self.evidence_dir),
            "--build-sha", BUILD, "--model-sha", MODEL,
            "--corpus-sha", CORPUS, "--config-sha", CONFIG,
            "--trial-jsonl", str(trial_path),
        ])
        self.assertEqual(manifest_rc, 0)
        result = vbe.evaluate_evidence_dir(self.evidence_dir)
        codes = {issue["code"] for issue in result["issues"]}
        self.assertIn("INSUFFICIENT_STABILITY_SAMPLES", codes)
        self.assertNotIn("FAILED_SAMPLES", codes)
        self.assertEqual(result["status"], "INVALID")
        self.assertEqual(vbe.main([str(self.evidence_dir)]), 1)

    def test_q09_playability_pull_and_missing_output_error_codes(self):
        self.fake_film.fail_paths = {"D1-attempt-1.mp4"}
        # Simulate no output file on a specific run by toggling runner flag inside film call? Instead run separate dirs:
        self.run_q09("D1", 2)
        recs = self.read_q009_records()
        self.assertEqual([r["value"] for r in recs], [True, False])
        self.assertEqual(recs[1]["errorCode"], "FILM_NOT_PLAYABLE")

        self.fake_film.fail_paths = set()
        self.fake_adb.fail_pull = True
        self.run_q09("D2", 1)
        d2_rec = [r for r in self.read_q009_records() if r["deviceSlot"] == "D2"][0]
        self.assertEqual(d2_rec["errorCode"], "PULL_FAILED")

        self.fake_adb.fail_pull = False
        self.fake_adb.ls_empty = True
        self.run_q09("D2", 1, extra=["--run-id", "second-d2"])
        d2_recs = [r for r in self.read_q009_records() if r["deviceSlot"] == "D2"]
        self.assertEqual(len(d2_recs), 1)  # replaced by rerun for D2
        self.assertEqual(d2_recs[0]["errorCode"], "NO_OUTPUT_FILE")

    def test_q09_airplane_mode_stuck_off_exits_nonzero_without_q09_file(self):
        self.fake_adb.airplane_broken = True
        rc, err = self.run_q09("D1", 10)
        self.assertNotEqual(rc, 0)
        err_obj = json.loads(err.strip().splitlines()[-1])
        self.assertEqual(err_obj["code"], "AIRPLANE_MODE_NOT_ENABLED")
        self.assertFalse((self.evidence_dir / "gates" / "Q0-09.jsonl").exists())

    def test_q09_restore_network_turns_airplane_mode_back_off(self):
        rc, _ = self.run_q09("D1", 2, extra=["--restore-network"])
        self.assertEqual(rc, 0)
        self.assertFalse(self.fake_adb.airplane_on)

    def test_q09_adb_offline_exits_2_without_records(self):
        self.fake_adb.device_online = False
        rc, err = self.run_q09("D1", 2)
        self.assertEqual(rc, 2)
        self.assertEqual(json.loads(err.strip())["code"], "ADB_UNAVAILABLE")
        self.assertFalse((self.evidence_dir / "gates" / "Q0-09.jsonl").exists())

    def test_q09_d1_d2_merge_and_d1_rerun_replaces_only_d1(self):
        self.assertEqual(self.run_q09("D1", 10)[0], 0)
        self.assertEqual(self.run_q09("D2", 10)[0], 0)
        recs = self.read_q009_records()
        self.assertEqual(len(recs), 20)
        self.assertEqual(sum(1 for r in recs if r["deviceSlot"] == "D1"), 10)
        self.assertEqual(sum(1 for r in recs if r["deviceSlot"] == "D2"), 10)

        next_idx = self.fake_adb.inst_calls
        self.fake_adb.fail_inst_calls = set(range(next_idx, next_idx + 10))
        self.assertEqual(self.run_q09("D1", 10)[0], 0)
        recs = self.read_q009_records()
        self.assertEqual(len(recs), 20)
        d1 = [r for r in recs if r["deviceSlot"] == "D1"]
        self.assertTrue(all(not r["value"] for r in d1))
        d2 = [r for r in recs if r["deviceSlot"] == "D2"]
        self.assertTrue(all(r["value"] for r in d2))

    # ------------------------------------------------------------- manifest tests

    def _write_valid_junit(self):
        junit_dir = self.evidence_dir / "junit"
        junit_dir.mkdir(parents=True, exist_ok=True)
        (junit_dir / "TEST-instrumentation.xml").write_text(
            cbe.parse_instrumentation_output(PASS_INSTRUMENTATION), encoding="utf-8"
        )

    def test_manifest_forward_slash_paths_and_real_sha256(self):
        self._write_valid_junit()
        self.run_q09("D1", 3)
        manifest = cbe.BetaEvidenceCollector(self.evidence_dir).write_manifest(
            build_sha=BUILD, model_sha=MODEL, corpus_sha=CORPUS, config_sha=CONFIG
        )
        self.assertEqual(manifest["schemaVersion"], "1.0.0")
        self.assertIn("gates/Q0-09.jsonl", manifest["files"])
        self.assertIn("junit/TEST-instrumentation.xml", manifest["files"])
        self.assertIn("films/D1-attempt-0.mp4", manifest["files"])
        for rel, digest in manifest["files"].items():
            self.assertNotIn("\\", rel)
            self.assertFalse(rel.startswith("/"))
            actual = hashlib.sha256((self.evidence_dir / rel).read_bytes()).hexdigest()
            self.assertEqual(digest, actual)
        # Q0-08 must NOT be auto-generated when no trial jsonl is provided.
        self.assertFalse((self.evidence_dir / "gates" / "Q0-08.jsonl").exists())

    def test_manifest_config_file_and_trial_jsonl_then_gate_returns_zero(self):
        cfg_file = self.tmp / "policy.json"
        cfg_file.write_text('{"policy":"frozen"}', encoding="utf-8")
        cfg_sha = hashlib.sha256(cfg_file.read_bytes()).hexdigest()

        self.assertEqual(self.run_q09("D1", 10, extra=["--config-sha", cfg_sha])[0], 0)
        self.assertEqual(self.run_q09("D2", 10, extra=["--config-sha", cfg_sha])[0], 0)
        self._write_valid_junit()

        trial_records = make_q008_records()
        for rec in trial_records:
            rec["configSha"] = cfg_sha
        trial_src = self.tmp / "external-trial.jsonl"
        trial_src.write_text(
            "".join(json.dumps(r) + "\n" for r in trial_records), encoding="utf-8"
        )
        with contextlib.redirect_stdout(io.StringIO()):
            rc = cbe.main([
                "manifest",
                "--evidence-dir", str(self.evidence_dir),
                "--build-sha", BUILD, "--model-sha", MODEL, "--corpus-sha", CORPUS,
                "--config-file", str(cfg_file),
                "--trial-jsonl", str(trial_src),
            ])
        self.assertEqual(rc, 0)
        manifest = json.loads((self.evidence_dir / "beta-manifest.json").read_text(encoding="utf-8"))
        self.assertEqual(manifest["configSha"], cfg_sha)
        self.assertIn("gates/Q0-08.jsonl", manifest["files"])
        summary_out = self.evidence_dir / "beta-summary.json"
        with contextlib.redirect_stdout(io.StringIO()):
            gate_rc = vbe.main([str(self.evidence_dir), "--summary-out", str(summary_out)])
        self.assertEqual(gate_rc, 0)
        summary = json.loads(summary_out.read_text(encoding="utf-8"))
        self.assertEqual(summary["verdict"], "BETA_GO")

    def test_build_sha_git_ref_resolution(self):
        sha = cbe.resolve_build_sha("HEAD", runner=self.fake_adb)
        expected = hashlib.sha256(("a" * 40).encode("ascii")).hexdigest()
        self.assertEqual(sha, expected)
        self.assertEqual(cbe.resolve_build_sha(BUILD), BUILD)

    # ------------------------------------------------------------- CLI error & subprocess tests

    def test_missing_serial_exits_2_with_structured_json_stderr(self):
        stderr = io.StringIO()
        with contextlib.redirect_stderr(stderr):
            rc = cbe.main(
                [
                    "q09", "--evidence-dir", str(self.evidence_dir), "--slot", "D1",
                    "--build-sha", BUILD, "--model-sha", MODEL,
                    "--corpus-sha", CORPUS, "--config-sha", CONFIG,
                ],
                runner=self.fake_adb,
            )
        self.assertEqual(rc, 2)
        payload = json.loads(stderr.getvalue().strip())
        self.assertEqual(payload["code"], "INVALID_ARGUMENTS")

    def test_invalid_hash_format_exits_2_without_q09_file(self):
        rc, err = self.run_q09("D1", 2, extra=["--model-sha", "A" * 64])
        self.assertEqual(rc, 2)
        self.assertEqual(json.loads(err.strip())["code"], "INVALID_HASH")
        self.assertFalse((self.evidence_dir / "gates" / "Q0-09.jsonl").exists())

    def test_real_subprocess_help_and_bad_hash_exit_codes(self):
        help_run = subprocess.run(
            [PY, str(SCRIPT), "q09", "--help"], capture_output=True, text=True, check=False
        )
        self.assertEqual(help_run.returncode, 0, help_run.stderr)
        bad_run = subprocess.run(
            [
                PY, str(SCRIPT), "q09",
                "--evidence-dir", str(self.evidence_dir),
                "--serial", "nonexistent-serial", "--slot", "D1",
                "--build-sha", BUILD, "--model-sha", "not-a-sha",
                "--corpus-sha", CORPUS, "--config-sha", CONFIG,
            ],
            capture_output=True, text=True, check=False,
        )
        self.assertEqual(bad_run.returncode, 2, bad_run.stderr)
        err_lines = [line for line in bad_run.stderr.splitlines() if line.strip()]
        self.assertEqual(json.loads(err_lines[-1])["code"], "INVALID_HASH")


if __name__ == "__main__":
    unittest.main()
