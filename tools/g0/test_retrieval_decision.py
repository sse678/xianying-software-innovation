"""Tests for the G0-04 retrieval decision verifier."""

import contextlib
import hashlib
import io
import json
import math
import sys
import tempfile
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import verify_retrieval_decision as verifier  # noqa: E402
from summarize_evidence import summarize_jsonl  # noqa: E402

BUILD = "1" * 64
BUILD_B = "5" * 64
MODEL = "2" * 64
CORPUS = "3" * 64
CONFIG = "4" * 64
POLICY_PATH = verifier.POLICY_PATH


def record(**overrides):
    value = {
        "schemaVersion": "1.0.0",
        "runId": "run-D1-dynamic",
        "sampleIndex": 0,
        "gate": "G0-04",
        "deviceSlot": "D1",
        "buildSha": BUILD,
        "appVersion": "0.1.0-g0",
        "cacheState": "WARM",
        "thermalState": "NORMAL",
        "caseId": "dynamic-0",
        "metric": "query.service.latency",
        "metricType": "latency",
        "unit": "ms",
        "value": 120.0,
        "success": True,
        "errorCode": None,
        "clockSource": "ANDROID_ELAPSED_REALTIME",
        "startedAtUtc": "2026-12-26T10:00:00.000Z",
        "finishedAtUtc": "2026-12-26T10:00:00.120Z",
        "modelSha": MODEL,
        "corpusSha": CORPUS,
        "fixtureSha": None,
        "configSha": CONFIG,
        "outputSha": None,
    }
    value.update(overrides)
    return value


def jsonl(items):
    return "\n".join(json.dumps(item, ensure_ascii=False) for item in items) + "\n"


def series(device, mode, cache, p95, count=200, run_id=None, **overrides):
    """Build a valid latency series whose nearest-rank P95 equals p95."""
    run_id = run_id or f"run-{device}-{mode}-{cache}"
    case = "cold-cached-query" if cache == "COLD" else f"{mode.lower().split('_')[0]}-{{}}"
    case_id = overrides.pop("caseId", None)
    tail = max(2, math.ceil(0.05 * count) + 1)
    items = []
    for index in range(count):
        measured = p95 if index >= count - tail else p95 * 0.8
        items.append(
            record(
                runId=run_id,
                sampleIndex=index,
                deviceSlot=device,
                cacheState=cache,
                caseId=case_id if case_id is not None else (case.format(index) if "{}" in case else case),
                value=round(float(measured), 3),
                **overrides,
            )
        )
    return items


def make_evidence(dynamic_hot=120.0, cached_hot=80.0, cold=900.0,
                  devices=("D1", "D2"), extra=()):
    items = []
    for device in devices:
        items.extend(series(device, "DYNAMIC_PROMPT", "WARM", dynamic_hot))
        items.extend(series(device, "CACHED_PROMPT", "WARM", cached_hot))
        items.extend(series(device, "CACHED_PROMPT", "COLD", cold, count=1))
    items.extend(extra)
    return jsonl(items)


def custom_policy(policy_name):
    policy = verifier.load_policy(POLICY_PATH)
    policy["policy"] = policy_name
    return policy


def now_utc_z(delta: timedelta | None = None):
    moment = datetime.now(timezone.utc) + (delta or timedelta())
    return moment.isoformat(timespec="milliseconds").replace("+00:00", "Z")


def frozen_policy(evidence_text, base=None, verified_at=None, input_sha=None):
    policy = json.loads(json.dumps(base if base is not None else verifier.load_policy(POLICY_PATH),
                                  ensure_ascii=False))
    policy["status"] = "FROZEN_VERIFIED"
    policy["verification"] = {
        "verifiedAtUtc": verified_at or now_utc_z(),
        "inputSha256": input_sha or hashlib.sha256(evidence_text.encode("utf-8")).hexdigest(),
        "policyHash": "",
    }
    policy["verification"]["policyHash"] = verifier.policy_hash(policy)
    return policy


def run_cli(text, policy=None, extra_args=None):
    with tempfile.TemporaryDirectory() as tmp:
        evidence = Path(tmp) / "evidence.jsonl"
        evidence.write_bytes(text.encode("utf-8"))
        args = [str(evidence)]
        if policy is not None:
            policy_file = Path(tmp) / "policy.json"
            policy_file.write_text(json.dumps(policy, ensure_ascii=False), encoding="utf-8")
            args.extend(["--policy", str(policy_file)])
        if extra_args:
            args.extend(extra_args)
        stdout, stderr = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            code = verifier.main(args)
        out = json.loads(stdout.getvalue()) if stdout.getvalue().strip() else None
        err = json.loads(stderr.getvalue()) if stderr.getvalue().strip() else None
        return code, out, err


class RetrievalDecisionTests(unittest.TestCase):
    def test_dynamic_go_returns_zero_and_recomputed_percentiles(self):
        code, out, err = run_cli(make_evidence())
        self.assertEqual(code, 0, err)
        self.assertIsNone(err)
        self.assertEqual(out["policy"], "DYNAMIC_GO")
        self.assertEqual(out["policyHash"], verifier.policy_hash(verifier.load_policy()))
        self.assertEqual(out["status"], "VERIFIED")
        self.assertEqual(out["policyStatus"], "UNVERIFIED_PENDING_REAL_DEVICE_EVIDENCE")
        self.assertFalse(out["policyFrozen"])
        self.assertIsNone(out["verifiedAtUtc"])
        for device in ("D1", "D2"):
            self.assertEqual(out["modes"][device]["DYNAMIC_PROMPT"]["hot"]["p95Ms"], 120.0)
            self.assertEqual(out["modes"][device]["CACHED_PROMPT"]["hot"]["p95Ms"], 80.0)
            self.assertEqual(out["coldP95ByDevice"][device], 900.0)
            self.assertEqual(out["modes"][device]["DYNAMIC_PROMPT"]["hot"]["successCount"], 200)
        self.assertFalse(out["noGo"]["triggered"])

    def test_cached_go_when_dynamic_hot_exceeds_threshold(self):
        policy = custom_policy("CACHED_GO")
        code, out, err = run_cli(make_evidence(dynamic_hot=350.0, cached_hot=90.0), policy=policy)
        self.assertEqual(code, 0, err)
        self.assertEqual(out["policy"], "CACHED_GO")
        self.assertEqual(out["modes"]["D1"]["DYNAMIC_PROMPT"]["hot"]["p95Ms"], 350.0)

    def test_limited_semantic_when_cached_scan_exceeds_threshold(self):
        policy = custom_policy("LIMITED_SEMANTIC")
        code, out, err = run_cli(make_evidence(dynamic_hot=350.0, cached_hot=420.0), policy=policy)
        self.assertEqual(code, 0, err)
        self.assertEqual(out["policy"], "LIMITED_SEMANTIC")
        self.assertIn("NO_GO_CACHED_SCAN_EXCEEDS_300MS", out["noGo"]["reasons"])

    def test_limited_semantic_when_no_go_encode_triggered(self):
        policy = custom_policy("LIMITED_SEMANTIC")
        extra = series("D1", "CACHED_PROMPT", "WARM", 180.0, count=10,
                       run_id="run-encode", metric="image.encode.latency",
                       caseId="image-0")
        text = make_evidence(extra=extra)
        code, out, err = run_cli(text, policy=policy)
        self.assertEqual(code, 0, err)
        self.assertIn("NO_GO_ENCODE_EXCEEDS_150MS", out["noGo"]["reasons"])

    def test_missing_device_slot_rejected(self):
        code, out, err = run_cli(make_evidence(devices=("D1",)))
        self.assertNotEqual(code, 0)
        self.assertIsNone(out)
        self.assertEqual(err["code"], "MISSING_DEVICE_SLOT")

    def test_insufficient_samples_rejected(self):
        items = series("D1", "DYNAMIC_PROMPT", "WARM", 120.0, count=199)
        items.extend(series("D1", "CACHED_PROMPT", "WARM", 80.0))
        items.extend(series("D1", "CACHED_PROMPT", "COLD", 900.0, count=1))
        items.extend(series("D2", "DYNAMIC_PROMPT", "WARM", 120.0))
        items.extend(series("D2", "CACHED_PROMPT", "WARM", 80.0))
        items.extend(series("D2", "CACHED_PROMPT", "COLD", 900.0, count=1))
        code, out, err = run_cli(jsonl(items))
        self.assertNotEqual(code, 0)
        self.assertEqual(err["code"], "INSUFFICIENT_SAMPLES")

    def test_mixed_build_sha_rejected(self):
        items = []
        for device in ("D1", "D2"):
            items.extend(series(device, "DYNAMIC_PROMPT", "WARM", 120.0))
            items.extend(series(device, "CACHED_PROMPT", "WARM", 80.0))
            items.extend(series(device, "CACHED_PROMPT", "COLD", 900.0, count=1))
        items[0]["buildSha"] = BUILD_B
        code, out, err = run_cli(jsonl(items))
        self.assertNotEqual(code, 0)
        self.assertEqual(err["code"], "MIXED_BUILD_SHA")

    def test_missing_and_invalid_hashes_rejected(self):
        for field, expected in (("modelSha", "MISSING_HASH"),
                                ("corpusSha", "MISSING_HASH"),
                                ("configSha", "INVALID_HASH")):
            with self.subTest(field=field):
                text = make_evidence()
                lines = [json.loads(line) for line in text.splitlines()]
                lines[0][field] = None if expected == "MISSING_HASH" else "ABC"
                code, out, err = run_cli(jsonl(lines))
                self.assertNotEqual(code, 0)
                self.assertEqual(err["code"], expected)

    def test_policy_conflict_rejected(self):
        code, out, err = run_cli(make_evidence(dynamic_hot=350.0, cached_hot=90.0))
        self.assertNotEqual(code, 0)
        self.assertEqual(err["code"], "POLICY_MISMATCH")
        self.assertEqual(err["details"]["recomputed"], "CACHED_GO")
        self.assertEqual(err["details"]["policy"], "DYNAMIC_GO")

    def test_mixed_run_ids_in_one_group_rejected(self):
        first = series("D1", "DYNAMIC_PROMPT", "WARM", 120.0, count=100,
                       run_id="run-A", caseId="dynamic-shared")
        for item in first:
            item["sampleIndex"] += 0
        second = series("D1", "DYNAMIC_PROMPT", "WARM", 120.0, count=100,
                        run_id="run-B", caseId="dynamic-shared")
        items = first + second
        items.extend(series("D1", "CACHED_PROMPT", "WARM", 80.0))
        items.extend(series("D1", "CACHED_PROMPT", "COLD", 900.0, count=1))
        items.extend(series("D2", "DYNAMIC_PROMPT", "WARM", 120.0))
        items.extend(series("D2", "CACHED_PROMPT", "WARM", 80.0))
        items.extend(series("D2", "CACHED_PROMPT", "COLD", 900.0, count=1))
        code, out, err = run_cli(jsonl(items))
        self.assertNotEqual(code, 0)
        self.assertEqual(err["code"], "MIXED_RUN_ID")

    def test_failed_samples_rejected(self):
        items = [json.loads(line) for line in make_evidence().splitlines()]
        items[0]["success"] = False
        items[0]["value"] = None
        items[0]["errorCode"] = "QUERY_FAILED"
        code, out, err = run_cli(jsonl(items))
        self.assertNotEqual(code, 0)
        self.assertEqual(err["code"], "FAILED_SAMPLES")

    def test_summary_input_recomputes_and_rejects_hand_filled_p95(self):
        uniform = []
        for index, item in enumerate(json.loads(line) for line in make_evidence().splitlines()):
            item["runId"] = "run-uniform"
            item["sampleIndex"] = index
            uniform.append(item)
        summary = summarize_jsonl(jsonl(uniform))
        code, out, err = run_cli(json.dumps(summary, ensure_ascii=False))
        # Coarse summary groups merge dynamic and cached modes sharing a metric name.
        self.assertNotEqual(code, 0)
        self.assertEqual(err["code"], "MODE_UNRESOLVABLE")

        distinct = []
        for item in uniform:
            if item["cacheState"] == "COLD":
                item["metric"] = "query.cold.latency"
            elif item["caseId"].startswith("dynamic"):
                item["metric"] = "query.dynamic.latency"
            else:
                item["metric"] = "query.cached.latency"
            distinct.append(item)
        summary = summarize_jsonl(jsonl(distinct))
        summary["p95Ms"] = 1.0  # hand-filled value must be ignored
        code, out, err = run_cli(json.dumps(summary, ensure_ascii=False))
        self.assertEqual(code, 0, err)
        self.assertEqual(out["inputKind"], "summary")
        self.assertEqual(out["modes"]["D1"]["DYNAMIC_PROMPT"]["hot"]["p95Ms"], 120.0)

    # --- P5: two-state policy status -------------------------------------
    def test_unverified_policy_passes_and_reports_unfrozen(self):
        policy = verifier.load_policy(POLICY_PATH)
        self.assertEqual(policy["status"], "UNVERIFIED_PENDING_REAL_DEVICE_EVIDENCE")
        self.assertIn("FROZEN_VERIFIED", policy["allowedStatuses"])
        self.assertIsNone(policy["verification"])
        code, out, err = run_cli(make_evidence(), policy=policy)
        self.assertEqual(code, 0, err)
        self.assertEqual(out["policyStatus"], "UNVERIFIED_PENDING_REAL_DEVICE_EVIDENCE")
        self.assertFalse(out["policyFrozen"])
        self.assertIsNone(out["verifiedAtUtc"])
        self.assertEqual(out["policyHash"], verifier.policy_hash(policy))

    def test_unverified_policy_without_verification_key_is_accepted(self):
        policy = verifier.load_policy(POLICY_PATH)
        policy.pop("verification", None)
        code, out, err = run_cli(make_evidence(), policy=policy)
        self.assertEqual(code, 0, err)
        self.assertFalse(out["policyFrozen"])

    def test_frozen_verified_policy_with_matching_verification_passes(self):
        evidence = make_evidence()
        policy = frozen_policy(evidence)
        code, out, err = run_cli(evidence, policy=policy)
        self.assertEqual(code, 0, err)
        self.assertIsNone(err)
        self.assertEqual(out["policyStatus"], "FROZEN_VERIFIED")
        self.assertTrue(out["policyFrozen"])
        self.assertEqual(out["verifiedAtUtc"], policy["verification"]["verifiedAtUtc"])
        self.assertEqual(out["policyHash"], policy["verification"]["policyHash"])
        self.assertEqual(out["policyHash"], verifier.policy_hash(policy))
        self.assertEqual(out["policy"], "DYNAMIC_GO")

    def test_frozen_verified_policy_with_mismatched_input_sha_rejected(self):
        evidence = make_evidence()
        policy = frozen_policy(evidence, input_sha="a" * 64)
        code, out, err = run_cli(evidence, policy=policy)
        self.assertEqual(code, 1)
        self.assertIsNone(out)
        self.assertEqual(err["code"], "POLICY_VERIFICATION_MISMATCH")

    def test_frozen_verified_policy_tampering_rejected(self):
        evidence = make_evidence()
        base = frozen_policy(evidence)

        tampered_hash = json.loads(json.dumps(base))
        tampered_hash["verification"]["policyHash"] = "0" * 64
        no_verification = json.loads(json.dumps(base))
        no_verification.pop("verification")
        tampered_threshold = json.loads(json.dumps(base))
        tampered_threshold["hotP95MaxMs"] = 301
        for label, policy in (("hash", tampered_hash),
                              ("missing", no_verification),
                              ("threshold", tampered_threshold)):
            with self.subTest(tamper=label):
                code, out, err = run_cli(evidence, policy=policy)
                self.assertEqual(code, 1)
                self.assertIsNone(out)
                self.assertEqual(err["code"], "POLICY_INVALID")

    def test_frozen_verified_policy_future_or_malformed_timestamp_rejected(self):
        evidence = make_evidence()
        cases = {
            "future": now_utc_z(timedelta(days=1)),
            "noZ": "2026-12-26T10:00:00",
            "garbage": "not-a-timestamp",
        }
        for label, stamp in cases.items():
            with self.subTest(stamp=label):
                policy = frozen_policy(evidence, verified_at=stamp)
                code, out, err = run_cli(evidence, policy=policy)
                self.assertEqual(code, 1)
                self.assertIsNone(out)
                self.assertEqual(err["code"], "POLICY_INVALID")

    def test_write_frozen_policy_roundtrip(self):
        evidence_text = make_evidence()
        evidence_bytes = evidence_text.encode("utf-8")
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            evidence = root / "evidence.jsonl"
            evidence.write_bytes(evidence_bytes)
            base = verifier.load_policy(POLICY_PATH)
            policy_file = root / "policy.json"
            policy_file.write_text(json.dumps(base, ensure_ascii=False), encoding="utf-8")
            frozen_path = root / "nested" / "frozen-policy.json"

            stdout, stderr = io.StringIO(), io.StringIO()
            with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
                code = verifier.main([str(evidence), "--policy", str(policy_file),
                                      "--write-frozen-policy", str(frozen_path)])
            self.assertEqual(code, 0, stderr.getvalue())
            self.assertTrue(frozen_path.is_file())
            frozen = json.loads(frozen_path.read_text(encoding="utf-8"))
            self.assertEqual(frozen["status"], "FROZEN_VERIFIED")
            self.assertEqual(frozen["policy"], base["policy"])
            self.assertEqual(frozen["allowedStatuses"], base["allowedStatuses"])
            verification = frozen["verification"]
            self.assertEqual(set(verification), {"verifiedAtUtc", "inputSha256", "policyHash"})
            self.assertEqual(verification["inputSha256"], hashlib.sha256(evidence_bytes).hexdigest())
            self.assertRegex(verification["verifiedAtUtc"],
                             r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$")
            self.assertEqual(verification["policyHash"], verifier.policy_hash(frozen))
            self.assertEqual(sorted(p.name for p in frozen_path.parent.iterdir()),
                             ["frozen-policy.json"])

            stdout, stderr = io.StringIO(), io.StringIO()
            with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
                code = verifier.main([str(evidence), "--policy", str(frozen_path)])
            self.assertEqual(code, 0, stderr.getvalue())
            out = json.loads(stdout.getvalue())
            self.assertEqual(out["policyStatus"], "FROZEN_VERIFIED")
            self.assertTrue(out["policyFrozen"])
            self.assertEqual(out["verifiedAtUtc"], verification["verifiedAtUtc"])
            self.assertEqual(out["policyHash"], verification["policyHash"])
            self.assertEqual(out["policy"], "DYNAMIC_GO")

    def test_write_frozen_policy_not_written_on_failure(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            evidence = root / "evidence.jsonl"
            evidence.write_bytes(make_evidence(devices=("D1",)).encode("utf-8"))
            frozen_path = root / "frozen-policy.json"
            stdout, stderr = io.StringIO(), io.StringIO()
            with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
                code = verifier.main([str(evidence), "--write-frozen-policy", str(frozen_path)])
            self.assertEqual(code, 1)
            self.assertFalse(frozen_path.exists())
            self.assertEqual(json.loads(stderr.getvalue())["code"], "MISSING_DEVICE_SLOT")

    # --- HX-R03: non-latency metric types --------------------------------
    def test_non_latency_metric_record_rejected_without_traceback(self):
        cases = (
            ("rate", "scan.rate", "rate", "items_per_second", 42.0),
            ("count", "scan.count", "count", "count", 3.0),
            ("boolean", "scan.flag", "boolean", "boolean", True),
        )
        for label, metric, metric_type, unit, value in cases:
            with self.subTest(metricType=label):
                extra = [record(runId=f"run-scan-{label}", sampleIndex=0, metric=metric,
                                metricType=metric_type, unit=unit, value=value,
                                caseId=f"scan-{label}")]
                code, out, err = run_cli(make_evidence(extra=extra))
                self.assertEqual(code, 1)
                self.assertIsNone(out)
                self.assertEqual(err["code"], "INVALID_METRIC_TYPE")
                self.assertEqual(err["details"]["metric"], metric)
                self.assertEqual(err["details"]["metricType"], metric_type)

    def test_stats_helpers_reject_non_latency_and_missing_stats(self):
        rate_entry = {
            "key": {"metric": "scan.rate", "metricType": "rate", "unit": "items_per_second"},
            "sampleCount": 5,
            "successCount": 5,
            "failureCount": 0,
            "runIds": ["run-rate"],
            "stats": {"min": 1.0, "mean": 2.0, "max": 3.0},
        }
        with self.assertRaises(verifier.DecisionError) as caught:
            verifier._stats_from_entries([rate_entry])
        self.assertEqual(caught.exception.code, "INVALID_METRIC_TYPE")
        with self.assertRaises(verifier.DecisionError) as caught:
            verifier._weighted_percentile([rate_entry], 0.95, "p95Ms")
        self.assertEqual(caught.exception.code, "INVALID_METRIC_TYPE")

        missing_p95 = {
            "key": {"metric": "query.latency", "metricType": "latency", "unit": "ms"},
            "sampleCount": 5,
            "successCount": 5,
            "failureCount": 0,
            "runIds": ["run-latency"],
            "stats": {"p50Ms": 1.0, "maxMs": 2.0},
        }
        with self.assertRaises(verifier.DecisionError) as caught:
            verifier._stats_from_entries([missing_p95])
        self.assertEqual(caught.exception.code, "MISSING_P95")


if __name__ == "__main__":
    unittest.main()
