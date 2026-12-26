"""Tests for the G0-10 release gate verifier."""

import contextlib
import hashlib
import io
import json
import math
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
sys.path.insert(0, str(HERE))

import verify_g0  # noqa: E402
import verify_retrieval_decision as retrieval  # noqa: E402

FIXTURE_MANIFEST_SOURCE = REPO / "fixtures" / "g0" / "manifest.json"

BUILD = "1" * 64
MODEL = "2" * 64
CONFIG = "4" * 64
FIXTURE = "6" * 64
OUTPUT = "7" * 64
FINGERPRINT = "8" * 64
INSTALL_ID = "9" * 64


def _corpus_assets():
    assets = []
    for index in range(520):
        kind = "PHOTO" if index < 500 else "VIDEO"
        asset_id = f"asset-{index + 1:04d}"
        assets.append({
            "assetId": asset_id,
            "kind": kind,
            "sha256": hashlib.sha256(asset_id.encode("utf-8")).hexdigest(),
            "width": 1080 if kind == "PHOTO" else 720,
            "height": 1920 if kind == "PHOTO" else 1280,
            "durationMs": None if kind == "PHOTO" else 5000,
            "dateAvailable": True,
            "locationAvailable": index % 2 == 0,
            "authorizationId": f"AUTH-{index + 1:04d}",
        })
    return assets


# The corpus context hash must equal the canonical assets hash checked by
# check_input_manifests, so derive it from the deterministic C1 asset list.
CORPUS = hashlib.sha256(
    json.dumps(_corpus_assets(), ensure_ascii=False, sort_keys=True,
               separators=(",", ":")).encode("utf-8")
).hexdigest()


def rec(gate="G0-03", device="D1", metric="query.service.latency",
        metric_type="latency", unit="ms", value=100.0, cache="WARM",
        thermal="NORMAL", case_id="dynamic-0", index=0, run_id="run-1", **overrides):
    item = {
        "schemaVersion": "1.0.0",
        "runId": run_id,
        "sampleIndex": index,
        "gate": gate,
        "deviceSlot": device,
        "buildSha": BUILD,
        "appVersion": "0.1.0-g0",
        "cacheState": cache,
        "thermalState": thermal,
        "caseId": case_id,
        "metric": metric,
        "metricType": metric_type,
        "unit": unit,
        "value": value,
        "success": True,
        "errorCode": None,
        "clockSource": "ANDROID_ELAPSED_REALTIME",
        "startedAtUtc": "2026-12-26T10:00:00.000Z",
        "finishedAtUtc": "2026-12-26T10:00:00.100Z",
    }
    if gate in ("G0-02", "G0-03", "G0-04"):
        item.update({"modelSha": MODEL, "corpusSha": CORPUS, "configSha": CONFIG,
                     "fixtureSha": None, "outputSha": None})
    else:
        item.update({"fixtureSha": FIXTURE, "configSha": CONFIG, "outputSha": OUTPUT,
                     "modelSha": None, "corpusSha": None})
    item.update(overrides)
    return item


def series(count, p95, **overrides):
    """Build a valid latency/offset series whose nearest-rank P95 equals p95."""
    tail = max(2, math.ceil(0.05 * count) + 1)
    items = []
    for index in range(count):
        measured = p95 if index >= count - tail else p95 * 0.8
        item = rec(value=round(float(measured), 3), index=index, **overrides)
        items.append(item)
    return items


def rate_series(count, mean, **overrides):
    return [rec(metric="image.encode.rate", metric_type="rate", unit="items_per_second",
                value=mean, index=index, **overrides) for index in range(count)]


def query_records(gate, device, dynamic_p95=120.0, cached_p95=80.0, cold_p95=900.0,
                  dynamic_count=200, cached_count=200, thermal="NORMAL"):
    items = series(dynamic_count, dynamic_p95, gate=gate, device=device,
                   cache="WARM", thermal=thermal, case_id="dynamic-0",
                   run_id=f"{gate}-{device}-dynamic")
    for index, item in enumerate(items):
        item["caseId"] = f"dynamic-{index}"
    cached = series(cached_count, cached_p95, gate=gate, device=device,
                    cache="WARM", thermal=thermal, case_id="cached-0",
                    run_id=f"{gate}-{device}-cached")
    for index, item in enumerate(cached):
        item["caseId"] = f"cached-{index}"
    cold = series(1, cold_p95, gate=gate, device=device, cache="COLD",
                  thermal=thermal, case_id="cold-cached-query",
                  run_id=f"{gate}-{device}-cold")
    return items + cached + cold


def build_gates(dynamic_hot=120.0, cached_hot=80.0, cold=900.0,
                encode_p95=40.0, encode_rate=20.0, join_offset=10.0,
                photo_count=10, replacement_count=10, replacement_p95=4000.0,
                thermal="NORMAL"):
    gates = {}
    for gate in verify_g0.GATES:
        gates[gate] = []
    for device in ("D1", "D2"):
        gates["G0-02"].append(
            rec(gate="G0-02", device=device, metric="device.baseline.latency",
                cache="NOT_APPLICABLE", thermal="WARM", value=1.0,
                run_id=f"baseline-{device}")
        )
        gates["G0-03"].extend(
            series(100, encode_p95, gate="G0-03", device=device,
                   metric="image.encode.latency", cache="WARM", thermal=thermal,
                   case_id="image-0", run_id=f"encode-{device}")
        )
        gates["G0-03"].extend(
            rate_series(10, encode_rate, gate="G0-03", device=device,
                        cache="WARM", thermal=thermal, case_id="image-rate",
                        run_id=f"rate-{device}")
        )
        gates["G0-03"].extend(query_records("G0-03", device, dynamic_hot, cached_hot, cold,
                                            thermal=thermal))
        gates["G0-05"].extend(
            series(photo_count, 3000.0, gate="G0-05", device=device,
                   metric="render.photo.latency", cache="WARM", thermal=thermal,
                   case_id="photo-render", run_id=f"photo-{device}")
        )
        for token, limit in (("join", join_offset), ("marker", 20.0), ("drift", 15.0)):
            gates["G0-06"].extend(
                series(5, limit, gate="G0-06", device=device,
                       metric=f"av.sync.{token}.offset", metric_type="offset",
                       cache="NOT_APPLICABLE", thermal=thermal, case_id=f"sync-{token}",
                       run_id=f"sync-{device}-{token}")
            )
        gates["G0-07"].extend(
            series(replacement_count, replacement_p95, gate="G0-07", device=device,
                   metric="replace.warm.latency", cache="WARM", thermal=thermal,
                   case_id="replace-warm", run_id=f"replace-{device}")
        )
        gates["G0-07"].extend(
            series(1, 20000.0, gate="G0-07", device=device,
                   metric="replace.cold.latency", cache="COLD", thermal=thermal,
                   case_id="replace-cold", run_id=f"replace-cold-{device}")
        )
    return gates


def jsonl(items):
    return "\n".join(json.dumps(item, ensure_ascii=False) for item in items) + "\n"


def build_corpus(fixture_sha):
    assets = _corpus_assets()
    canonical = json.dumps(assets, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return {
        "schemaVersion": "1.0.0",
        "corpusId": "C1",
        "status": "REGISTERED",
        "modelAssetSha256": MODEL,
        "fixtureManifestSha256": fixture_sha,
        "corpusSha256": hashlib.sha256(canonical.encode("utf-8")).hexdigest(),
        "assets": assets,
    }


def build_devices(fixture_sha):
    return {
        "schemaVersion": "1.0.0",
        "modelAssetSha256": MODEL,
        "fixtureManifestSha256": fixture_sha,
        "devices": [
            {
                "slot": "D1", "status": "REGISTERED", "model": "device-D1",
                "soc": "soc-D1", "ramGb": 6, "androidRelease": "10", "sdk": 29,
                "buildFingerprintSha256": FINGERPRINT, "refreshRateHz": 60,
                "installationIdHash": INSTALL_ID,
            },
            {
                "slot": "D2", "status": "REGISTERED", "model": "device-D2",
                "soc": "soc-D2", "ramGb": 8, "androidRelease": "14", "sdk": 34,
                "buildFingerprintSha256": FINGERPRINT, "refreshRateHz": 60,
                "installationIdHash": INSTALL_ID,
            },
        ],
    }


def write_fixture(root: Path, gates=None, policy=None, mutate=None):
    root.mkdir(parents=True, exist_ok=True)
    gates = build_gates() if gates is None else gates
    gate_dir = root / "gates"
    gate_dir.mkdir(exist_ok=True)
    files = {}
    for gate in verify_g0.GATES:
        raw = jsonl(gates[gate]).encode("utf-8")
        (gate_dir / f"{gate}.jsonl").write_bytes(raw)
        files[f"gates/{gate}.jsonl"] = hashlib.sha256(raw).hexdigest()

    fixture_bytes = FIXTURE_MANIFEST_SOURCE.read_bytes()
    (root / "fixture-manifest.json").write_bytes(fixture_bytes)
    fixture_sha = hashlib.sha256(fixture_bytes).hexdigest()

    corpus_data = build_corpus(fixture_sha)
    manifest = {
        "schemaVersion": "1.0.0",
        "buildSha": BUILD,
        "modelSha": MODEL,
        "corpusSha": corpus_data["corpusSha256"],
        "configSha": CONFIG,
        "files": files,
    }
    (root / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False), encoding="utf-8")
    (root / "device-inventory.json").write_text(
        json.dumps(build_devices(fixture_sha), ensure_ascii=False), encoding="utf-8"
    )
    (root / "corpus-inventory.json").write_text(
        json.dumps(corpus_data, ensure_ascii=False), encoding="utf-8"
    )
    (root / "model-license-review.md").write_text(
        "结论：`APPROVED_RESEARCH_BETA`。\n", encoding="utf-8"
    )
    policy_file = None
    if policy is not None:
        policy_file = root / "policy.json"
        frozen = retrieval.load_policy()
        frozen["policy"] = policy
        policy_file.write_text(json.dumps(frozen, ensure_ascii=False), encoding="utf-8")
    if mutate is not None:
        mutate(root, policy_file)
    return root, policy_file


def read_gate(root: Path, gate: str):
    path = root / "gates" / f"{gate}.jsonl"
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


def rewrite_gate(root: Path, gate: str, records):
    raw = jsonl(records).encode("utf-8")
    (root / "gates" / f"{gate}.jsonl").write_bytes(raw)
    manifest_path = root / "manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    manifest["files"][f"gates/{gate}.jsonl"] = hashlib.sha256(raw).hexdigest()
    manifest_path.write_text(json.dumps(manifest, ensure_ascii=False), encoding="utf-8")


def update_json(path: Path, updater):
    data = json.loads(path.read_text(encoding="utf-8"))
    updater(data)
    path.write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")


def run_cli(root, policy_file=None, summary_out=None):
    args = [str(root)]
    if policy_file is not None:
        args.extend(["--policy", str(policy_file)])
    if summary_out is not None:
        args.extend(["--summary-out", str(summary_out)])
    stdout, stderr = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
        code = verify_g0.main(args)
    out = json.loads(stdout.getvalue()) if stdout.getvalue().strip() else None
    err = json.loads(stderr.getvalue()) if stderr.getvalue().strip() else None
    return code, out, err


def issue_codes(result):
    return [issue["code"] for issue in result["issues"]]


class VerifyG0Tests(unittest.TestCase):
    def test_full_go_writes_summary_only_when_valid(self):
        with tempfile.TemporaryDirectory() as tmp:
            root, _ = write_fixture(Path(tmp) / "evidence")
            self.assertFalse((root / "gates" / "G0-04.jsonl").exists())
            summary = Path(tmp) / "g0-summary.json"
            code, out, err = run_cli(root, summary_out=summary)
            self.assertEqual(code, 0, err)
            self.assertEqual(out["status"], "VERIFIED")
            self.assertEqual(out["verdict"], "GO")
            self.assertEqual(out["retainedScope"], "RETAIN_FULL_G0")
            self.assertEqual(out["issues"], [])
            self.assertTrue(out["gateChecks"]["G0-04"])
            self.assertTrue(summary.is_file())
            self.assertEqual(json.loads(summary.read_text(encoding="utf-8"))["retainedScope"],
                             "RETAIN_FULL_G0")

    def test_conditional_go_cached_retrieval(self):
        gates = build_gates(dynamic_hot=350.0, cached_hot=90.0)
        with tempfile.TemporaryDirectory() as tmp:
            root, policy = write_fixture(Path(tmp) / "evidence", gates=gates,
                                         policy="CACHED_GO")
            code, out, err = run_cli(root, policy_file=policy)
            self.assertEqual(code, 0, err)
            self.assertEqual(out["retainedScope"], "RETAIN_CACHED_RETRIEVAL")
            self.assertEqual(out["retrievalPolicy"], "CACHED_GO")

    def test_limited_semantic_scope(self):
        gates = build_gates(dynamic_hot=350.0, cached_hot=420.0)
        with tempfile.TemporaryDirectory() as tmp:
            root, policy = write_fixture(Path(tmp) / "evidence", gates=gates,
                                         policy="LIMITED_SEMANTIC")
            code, out, err = run_cli(root, policy_file=policy)
            self.assertEqual(code, 0, err)
            self.assertEqual(out["retainedScope"], "RETAIN_LIMITED_SEMANTIC")

    def test_mixed_no_go_falls_back_to_photo_only(self):
        gates = build_gates(join_offset=60.0)
        with tempfile.TemporaryDirectory() as tmp:
            root, _ = write_fixture(Path(tmp) / "evidence", gates=gates)
            code, out, err = run_cli(root)
            self.assertEqual(code, 0, err)
            self.assertEqual(out["retainedScope"], "RETAIN_PHOTO_ONLY")
            self.assertEqual(out["status"], "VERIFIED")
            self.assertEqual(out["issues"], [])
            self.assertFalse(out["gateChecks"]["G0-06"])
            self.assertIn("NO_GO_VIDEO_MIX", out["noGoReasons"])

    def test_g0_07_threshold_exceeded_degrades_to_photo_only_exit_zero(self):
        gates = build_gates(replacement_p95=12000.0)
        with tempfile.TemporaryDirectory() as tmp:
            root, _ = write_fixture(Path(tmp) / "evidence", gates=gates)
            code, out, err = run_cli(root)
            self.assertEqual(code, 0, err)
            self.assertEqual(out["status"], "VERIFIED")
            self.assertEqual(out["verdict"], "GO")
            self.assertEqual(out["retainedScope"], "RETAIN_PHOTO_ONLY")
            self.assertEqual(out["issues"], [])
            self.assertFalse(out["gateChecks"]["G0-07"])
            self.assertIn("NO_GO_REPLACEMENT", out["noGoReasons"])
            self.assertNotIn("THRESHOLD_NOT_MET", issue_codes(out))

    def test_corrupt_evidence_checksum_fails_and_writes_no_summary(self):
        def corrupt(root, _):
            path = root / "gates" / "G0-03.jsonl"
            raw = bytearray(path.read_bytes())
            raw[0] = ord(" ") if raw[0] != ord(" ") else ord("{")
            path.write_bytes(bytes(raw))
        with tempfile.TemporaryDirectory() as tmp:
            root, _ = write_fixture(Path(tmp) / "evidence", mutate=corrupt)
            summary = Path(tmp) / "g0-summary.json"
            code, out, err = run_cli(root, summary_out=summary)
            self.assertEqual(code, 1)
            self.assertEqual(out["status"], "INVALID")
            self.assertTrue(any(i["code"] in ("CHECKSUM_MISMATCH", "INVALID_JSON")
                                for i in out["issues"]))
            self.assertFalse(summary.exists())

    def test_missing_license_review_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            root, _ = write_fixture(Path(tmp) / "evidence",
                                    mutate=lambda r, _: (r / "model-license-review.md").unlink())
            code, out, err = run_cli(root)
            self.assertEqual(code, 1)
            self.assertIn("MISSING_LICENSE_REVIEW", issue_codes(out))
            self.assertEqual(out["retainedScope"], "STOP_PHOTO_RENDER")

    def test_missing_device_slot_fails(self):
        def drop_d2(root, _):
            update_json(root / "device-inventory.json", lambda data: data["devices"].pop(1))
        with tempfile.TemporaryDirectory() as tmp:
            root, _ = write_fixture(Path(tmp) / "evidence", mutate=drop_d2)
            code, out, err = run_cli(root)
            self.assertEqual(code, 1)
            codes = issue_codes(out)
            self.assertIn("MISSING_DEVICE_SLOT", codes)
            self.assertIn("DEVICE_SLOT_INVALID", codes)

    def test_device_manifest_class_invalid_fails(self):
        def wrong_sdk(root, _):
            update_json(root / "device-inventory.json",
                        lambda data: data["devices"][0].update({"sdk": 30}))
        with tempfile.TemporaryDirectory() as tmp:
            root, _ = write_fixture(Path(tmp) / "evidence", mutate=wrong_sdk)
            code, out, err = run_cli(root)
            self.assertEqual(code, 1)
            self.assertIn("DEVICE_CLASS_INVALID", issue_codes(out))
            self.assertEqual(out["status"], "INVALID")

    def test_insufficient_samples_fails(self):
        gates = build_gates()
        dropped = {f"dynamic-{i}" for i in range(180, 200)}
        gates["G0-03"] = [
            item for item in gates["G0-03"]
            if not (item["deviceSlot"] == "D1" and item["caseId"] in dropped)
        ]
        with tempfile.TemporaryDirectory() as tmp:
            root, _ = write_fixture(Path(tmp) / "evidence", gates=gates)
            code, out, err = run_cli(root)
            self.assertEqual(code, 1)
            self.assertIn("INSUFFICIENT_SAMPLES", issue_codes(out))

    def test_g0_07_insufficient_samples_fails(self):
        gates = build_gates(replacement_count=9)
        with tempfile.TemporaryDirectory() as tmp:
            root, _ = write_fixture(Path(tmp) / "evidence", gates=gates)
            code, out, err = run_cli(root)
            self.assertEqual(code, 1)
            self.assertIn("INSUFFICIENT_SAMPLES", issue_codes(out))

    def test_threshold_not_met_encode_and_hot_fails(self):
        with self.subTest("encode"):
            gates = build_gates(encode_p95=95.0)
            with tempfile.TemporaryDirectory() as tmp:
                root, _ = write_fixture(Path(tmp) / "evidence", gates=gates)
                code, out, err = run_cli(root)
                self.assertEqual(code, 1)
                self.assertIn("THRESHOLD_NOT_MET", issue_codes(out))
        with self.subTest("hot"):
            gates = build_gates(dynamic_hot=350.0, cached_hot=80.0)
            with tempfile.TemporaryDirectory() as tmp:
                root, _ = write_fixture(Path(tmp) / "evidence", gates=gates)
                code, out, err = run_cli(root)
                self.assertEqual(code, 1)
                self.assertIn("THRESHOLD_NOT_MET", issue_codes(out))

    def test_all_normal_thermal_labels_are_valid(self):
        gates = build_gates(thermal="NORMAL")
        for gate in gates:
            for item in gates[gate]:
                item["thermalState"] = "NORMAL"
        with tempfile.TemporaryDirectory() as tmp:
            root, _ = write_fixture(Path(tmp) / "evidence", gates=gates)
            code, out, err = run_cli(root)
            self.assertEqual(code, 0, err)
            self.assertEqual(out["issues"], [])
            self.assertEqual(out["retainedScope"], "RETAIN_FULL_G0")
            self.assertNotIn("constantThermalState", out["metricLabelAudit"])
            self.assertEqual(out["metricLabelAudit"]["thermalStates"], ["NORMAL"])
            self.assertEqual(out["metricLabelAudit"]["conflictingRuns"], [])

    def test_conflicting_cache_state_within_run_fails(self):
        def conflict_labels(root, _):
            records = read_gate(root, "G0-05")
            target = next(item for item in records if item["deviceSlot"] == "D1")
            target["cacheState"] = "COLD"
            rewrite_gate(root, "G0-05", records)
        with tempfile.TemporaryDirectory() as tmp:
            root, _ = write_fixture(Path(tmp) / "evidence", mutate=conflict_labels)
            code, out, err = run_cli(root)
            self.assertEqual(code, 1)
            self.assertIn("FALSIFIED_METRIC_LABELS", issue_codes(out))
            conflicting = out["metricLabelAudit"]["conflictingRuns"]
            self.assertTrue(any(item["runId"] == "photo-D1" and item["field"] == "cacheState"
                                for item in conflicting))

    def test_audit_rejects_invalid_and_conflicting_labels(self):
        collector = verify_g0.IssueCollector()
        records = [
            {"runId": "r1", "cacheState": "WARM", "thermalState": "NORMAL",
             "clockSource": "X", "caseId": "c-1"},
            {"runId": "r1", "cacheState": "COLD", "thermalState": "NORMAL",
             "clockSource": "X", "caseId": "c-2"},
        ]
        audit = verify_g0._audit_metric_labels({"G0-03": (b"", records)}, collector)
        self.assertIn("FALSIFIED_METRIC_LABELS", [i["code"] for i in collector.issues])
        self.assertTrue(any(item["runId"] == "r1" and item["field"] == "cacheState"
                            for item in audit["conflictingRuns"]))

        collector = verify_g0.IssueCollector()
        records = [
            {"runId": "r2", "cacheState": "待登记", "thermalState": "TURBO",
             "clockSource": "X", "caseId": "c-3"},
        ]
        audit = verify_g0._audit_metric_labels({"G0-03": (b"", records)}, collector)
        self.assertEqual([i["code"] for i in collector.issues],
                         ["FALSIFIED_METRIC_LABELS", "FALSIFIED_METRIC_LABELS"])
        self.assertEqual(audit["conflictingRuns"], [])

        collector = verify_g0.IssueCollector()
        records = [
            {"runId": "r3", "cacheState": "WARM", "thermalState": "NORMAL",
             "clockSource": "X", "caseId": "c-4"},
            {"runId": "r4", "cacheState": "WARM", "thermalState": "NORMAL",
             "clockSource": "X", "caseId": "c-5"},
        ]
        audit = verify_g0._audit_metric_labels({"G0-03": (b"", records)}, collector)
        self.assertEqual(collector.issues, [])
        self.assertEqual(audit["cacheStates"], ["WARM"])
        self.assertEqual(audit["thermalStates"], ["NORMAL"])

    def test_context_hash_mismatch_g0_02_fails(self):
        def alter_model_sha(root, _):
            records = read_gate(root, "G0-02")
            records[0]["modelSha"] = "a" * 64
            rewrite_gate(root, "G0-02", records)
        with tempfile.TemporaryDirectory() as tmp:
            root, _ = write_fixture(Path(tmp) / "evidence", mutate=alter_model_sha)
            code, out, err = run_cli(root)
            self.assertEqual(code, 1)
            self.assertIn("CONTEXT_HASH_MISMATCH", issue_codes(out))

    def test_inventory_manifest_mismatch_fails(self):
        def alter_manifest(root, _):
            update_json(root / "manifest.json", lambda data: data.update({"corpusSha": "b" * 64}))
        with tempfile.TemporaryDirectory() as tmp:
            root, _ = write_fixture(Path(tmp) / "evidence", mutate=alter_manifest)
            code, out, err = run_cli(root)
            self.assertEqual(code, 1)
            self.assertIn("CONTEXT_HASH_MISMATCH", issue_codes(out))

    def test_empty_gate_file_reports_missing_evidence(self):
        for content in (b"", b"\n\n   \n"):
            with self.subTest(content=content):
                def blank_gate(root, _, content=content):
                    (root / "gates" / "G0-06.jsonl").write_bytes(content)
                    update_json(
                        root / "manifest.json",
                        lambda data: data["files"].update(
                            {"gates/G0-06.jsonl": hashlib.sha256(content).hexdigest()}
                        ),
                    )
                with tempfile.TemporaryDirectory() as tmp:
                    root, _ = write_fixture(Path(tmp) / "evidence", mutate=blank_gate)
                    code, out, err = run_cli(root)
                    self.assertEqual(code, 1)
                    codes = issue_codes(out)
                    self.assertIn("MISSING_GATE_EVIDENCE", codes)
                    self.assertNotIn("EMPTY_INPUT", codes)

    def test_unreadable_gate_file_reports_missing_evidence(self):
        with tempfile.TemporaryDirectory() as tmp:
            root, _ = write_fixture(Path(tmp) / "evidence")
            real_read_bytes = Path.read_bytes

            def failing_read(self):
                if self.name == "G0-06.jsonl":
                    raise OSError("simulated read failure")
                return real_read_bytes(self)

            with mock.patch.object(Path, "read_bytes", failing_read):
                code, out, err = run_cli(root)
            self.assertEqual(code, 1)
            self.assertIn("MISSING_GATE_EVIDENCE", issue_codes(out))

    def test_corpus_inventory_wrong_type_is_structured_error(self):
        def make_list(root, _):
            (root / "corpus-inventory.json").write_text("[]", encoding="utf-8")
        with tempfile.TemporaryDirectory() as tmp:
            root, _ = write_fixture(Path(tmp) / "evidence", mutate=make_list)
            code, out, err = run_cli(root)
            self.assertEqual(code, 1)
            self.assertIsNone(err)
            self.assertEqual(out["status"], "INVALID")
            self.assertIn("INVALID_CORPUS_INVENTORY", issue_codes(out))

    def test_device_inventory_wrong_type_is_structured_error(self):
        def make_list(root, _):
            (root / "device-inventory.json").write_text("[]", encoding="utf-8")
        with tempfile.TemporaryDirectory() as tmp:
            root, _ = write_fixture(Path(tmp) / "evidence", mutate=make_list)
            code, out, err = run_cli(root)
            self.assertEqual(code, 1)
            self.assertIsNone(err)
            self.assertIn("INVALID_DEVICE_INVENTORY", issue_codes(out))

    def test_missing_fixture_manifest_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            root, _ = write_fixture(Path(tmp) / "evidence",
                                    mutate=lambda r, _: (r / "fixture-manifest.json").unlink())
            code, out, err = run_cli(root)
            self.assertEqual(code, 1)
            self.assertIn("MISSING_FIXTURE_MANIFEST", issue_codes(out))

    def test_photo_render_insufficient_stops_photo_render(self):
        gates = build_gates(photo_count=9)
        with tempfile.TemporaryDirectory() as tmp:
            root, _ = write_fixture(Path(tmp) / "evidence", gates=gates)
            code, out, err = run_cli(root)
            self.assertEqual(code, 1)
            self.assertEqual(out["retainedScope"], "STOP_PHOTO_RENDER")
            self.assertIn("INSUFFICIENT_SAMPLES", issue_codes(out))


    def test_g0_03_all_failed_image_encode_is_structured_not_gate_error(self):
        def fail_image_encode(root, _):
            records = read_gate(root, "G0-03")
            for item in records:
                if item["metric"] in ("image.encode.latency", "image.encode.rate"):
                    item.update({"success": False, "value": None, "errorCode": "ENCODE_FAILED"})
            for device in ("D1", "D2"):
                for index in range(3):
                    records.append(rec(
                        gate="G0-03", device=device, metric="ui.visible.latency",
                        metric_type="latency", unit="ms", value=None, cache="WARM",
                        thermal="NORMAL", case_id="visible-0", index=index,
                        run_id=f"visible-{device}", success=False,
                        errorCode="VISIBLE_TIMEOUT",
                    ))
            rewrite_gate(root, "G0-03", records)

        with tempfile.TemporaryDirectory() as tmp:
            root, _ = write_fixture(Path(tmp) / "evidence", mutate=fail_image_encode)
            summary = Path(tmp) / "g0-summary.json"
            code, out, err = run_cli(root, summary_out=summary)
            self.assertEqual(code, 1)
            self.assertIsNone(err)
            self.assertIsNotNone(out)
            self.assertEqual(out["status"], "INVALID")
            self.assertEqual(out["verdict"], "NO_GO")
            codes = issue_codes(out)
            self.assertIn("FAILED_SAMPLES", codes)
            self.assertIn("INSUFFICIENT_SAMPLES", codes)
            self.assertNotIn("GATE_ERROR", codes)
            self.assertNotIn("THRESHOLD_NOT_MET", codes)
            self.assertFalse(summary.exists())

    def test_g0_06_all_failed_sync_is_structured_not_gate_error(self):
        def fail_sync(root, _):
            records = read_gate(root, "G0-06")
            for item in records:
                item.update({"success": False, "value": None, "errorCode": "SYNC_TIMEOUT"})
            rewrite_gate(root, "G0-06", records)

        with tempfile.TemporaryDirectory() as tmp:
            root, _ = write_fixture(Path(tmp) / "evidence", mutate=fail_sync)
            summary = Path(tmp) / "g0-summary.json"
            code, out, err = run_cli(root, summary_out=summary)
            self.assertEqual(code, 1)
            self.assertIsNone(err)
            self.assertIsNotNone(out)
            self.assertEqual(out["status"], "INVALID")
            codes = issue_codes(out)
            self.assertIn("FAILED_SAMPLES", codes)
            self.assertNotIn("GATE_ERROR", codes)
            self.assertNotIn("THRESHOLD_NOT_MET", codes)
            self.assertFalse(out["gateChecks"]["G0-06"])
            self.assertEqual(out["retainedScope"], "RETAIN_PHOTO_ONLY")
            self.assertIn("NO_GO_VIDEO_MIX", out["noGoReasons"])
            self.assertFalse(summary.exists())

    def test_g0_05_and_g0_07_all_failed_samples_are_structured(self):
        for gate, metric in (("G0-05", "render.photo.latency"),
                             ("G0-07", "replace.warm.latency")):
            with self.subTest(gate=gate):
                def fail_gate(root, _, gate=gate):
                    records = read_gate(root, gate)
                    for item in records:
                        if item["metric"] == metric:
                            item.update({"success": False, "value": None,
                                         "errorCode": "RENDER_FAILED"})
                    rewrite_gate(root, gate, records)

                with tempfile.TemporaryDirectory() as tmp:
                    root, _ = write_fixture(Path(tmp) / "evidence", mutate=fail_gate)
                    summary = Path(tmp) / "g0-summary.json"
                    code, out, err = run_cli(root, summary_out=summary)
                    self.assertEqual(code, 1)
                    self.assertIsNone(err)
                    self.assertIsNotNone(out)
                    self.assertEqual(out["status"], "INVALID")
                    codes = issue_codes(out)
                    self.assertIn("FAILED_SAMPLES", codes)
                    self.assertIn("INSUFFICIENT_SAMPLES", codes)
                    self.assertNotIn("GATE_ERROR", codes)
                    self.assertFalse(summary.exists())


if __name__ == "__main__":
    unittest.main()
