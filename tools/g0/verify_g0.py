"""Verify the G0 release gate from raw JSONL evidence and produce a retained scope."""

import argparse
import hashlib
import json
import re
import sys
from collections import defaultdict
from datetime import datetime, timezone
from pathlib import Path

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from summarize_evidence import (  # noqa: E402
    EvidenceError,
    _nearest_rank,
    summarize_bytes,
)
import check_input_manifests  # noqa: E402
import verify_retrieval_decision as retrieval  # noqa: E402

SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
GATES = ("G0-02", "G0-03", "G0-05", "G0-06", "G0-07")
DEVICE_SLOTS = ("D1", "D2")
SCOPES = (
    "RETAIN_FULL_G0",
    "RETAIN_CACHED_RETRIEVAL",
    "RETAIN_LIMITED_SEMANTIC",
    "RETAIN_PHOTO_ONLY",
    "STOP_PHOTO_RENDER",
)
PLACEHOLDERS = ("待登记", "TBD", "BLOCKED", "UNVERIFIED", "PENDING", "N/A", "TODO")
CONTEXT_HASHES = ("buildSha", "modelSha", "corpusSha", "configSha")
VALID_CACHE_STATES = ("COLD", "WARM", "NOT_APPLICABLE")
VALID_THERMAL_STATES = ("NORMAL", "WARM", "THROTTLED", "NOT_APPLICABLE")
_READ_FAILED = object()

THRESHOLDS = {
    "hotQueryP95MaxMs": 300,
    "coldQueryP95MaxMs": 1500,
    "minHotSamplesPerMode": 200,
    "minColdSamplesPerDevice": 1,
    "imageEncodeP95MaxMs": 70,
    "imageEncodeNoGoP95MaxMs": 150,
    "imageEncodeThroughputMin": 15,
    "minImageSamplesPerDevice": 100,
    "uiVisibleP95MaxMs": 200,
    "minPhotoRenderSamplesPerDevice": 10,
    "minReplacementSamplesPerDevice": 10,
    "replacementWarmP95MaxMs": 10000,
    "syncJoinMaxMs": 33,
    "syncMarkerMaxMs": 50,
    "syncDriftMaxMs": 40,
}


class IssueCollector:
    def __init__(self):
        self.issues = []

    def add(self, code: str, message: str, details: dict | None = None):
        self.issues.append({"code": code, "message": message, "details": details or {}})

    def has(self, code: str) -> bool:
        return any(item["code"] == code for item in self.issues)


def _read_json(path: Path, code: str, collector: IssueCollector):
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (OSError, UnicodeError, json.JSONDecodeError) as error:
        collector.add(code, f"unable to read {path.name}: {error}")
        return _READ_FAILED


def _valid_sha(value) -> bool:
    return isinstance(value, str) and bool(SHA256_RE.fullmatch(value))


def _contains_placeholder(value) -> bool:
    return any(token in str(value) for token in PLACEHOLDERS)


def _load_manifest(root: Path, collector: IssueCollector):
    manifest = _read_json(root / "manifest.json", "INVALID_MANIFEST", collector)
    if manifest is _READ_FAILED:
        return None
    if not isinstance(manifest, dict) or manifest.get("schemaVersion") != "1.0.0":
        collector.add("INVALID_MANIFEST", "manifest schemaVersion must be 1.0.0")
        return None
    for field in CONTEXT_HASHES:
        if not _valid_sha(manifest.get(field)):
            collector.add("INVALID_MANIFEST", f"manifest {field} is not a 64 lowercase hex sha256",
                          {"field": field})
    if not isinstance(manifest.get("files"), dict):
        collector.add("INVALID_MANIFEST", "manifest files must be an object")
        return None
    return manifest


def _check_license(root: Path, collector: IssueCollector) -> bool:
    path = root / "model-license-review.md"
    if not path.is_file():
        collector.add("MISSING_LICENSE_REVIEW", "model-license-review.md is missing")
        return False
    try:
        text = path.read_text(encoding="utf-8")
    except (OSError, UnicodeError) as error:
        collector.add("MISSING_LICENSE_REVIEW", f"cannot read license review: {error}")
        return False
    approved = "APPROVED_RESEARCH_BETA" in text or "APPROVED_BUNDLE" in text
    blocked = "BLOCKED_LICENSE" in text or "待复核" in text
    if not approved or blocked:
        collector.add("LICENSE_NOT_APPROVED", "model license review does not carry an approved conclusion")
        return False
    return True


def _check_manifests(root: Path, manifest, collector: IssueCollector):
    """Validate the unified device/corpus/fixture manifests and bind them to manifest.json."""
    device_data = _read_json(root / "device-inventory.json", "INVALID_DEVICE_INVENTORY", collector)
    if device_data is _READ_FAILED:
        device_data = None
    elif not isinstance(device_data, dict):
        collector.add("INVALID_DEVICE_INVENTORY", "device-inventory.json must be a JSON object")
        device_data = None

    corpus_data = _read_json(root / "corpus-inventory.json", "INVALID_CORPUS_INVENTORY", collector)
    if corpus_data is _READ_FAILED:
        corpus_data = None
    elif not isinstance(corpus_data, dict):
        collector.add("INVALID_CORPUS_INVENTORY", "corpus-inventory.json must be a JSON object")
        corpus_data = None

    fixture_path = root / "fixture-manifest.json"
    fixture_ok = True
    if not fixture_path.is_file():
        collector.add("MISSING_FIXTURE_MANIFEST", "fixture-manifest.json is missing")
        fixture_ok = False
    else:
        fixture_data = _read_json(fixture_path, "MISSING_FIXTURE_MANIFEST", collector)
        if fixture_data is _READ_FAILED:
            fixture_ok = False
        elif not isinstance(fixture_data, dict):
            collector.add("INVALID_FIXTURE_MANIFEST", "fixture-manifest.json must be a JSON object")
            fixture_ok = False

    if device_data is not None:
        devices = device_data.get("devices")
        present = (
            {item.get("slot") for item in devices if isinstance(item, dict)}
            if isinstance(devices, list)
            else set()
        )
        for slot in DEVICE_SLOTS:
            if slot not in present:
                collector.add("MISSING_DEVICE_SLOT", f"device slot {slot} is missing", {"device": slot})

    if device_data is None or corpus_data is None or not fixture_ok:
        return

    result = check_input_manifests.validate_input_manifests(device_data, corpus_data, fixture_path)
    for issue in result.get("issues", []):
        collector.add(issue["code"], issue["message"],
                      {"subject": issue.get("subject"), "source": "check_input_manifests"})

    if manifest:
        if device_data.get("modelAssetSha256") != manifest.get("modelSha"):
            collector.add("CONTEXT_HASH_MISMATCH",
                          "device manifest modelAssetSha256 differs from manifest.modelSha",
                          {"field": "modelAssetSha256", "source": "device-inventory.json"})
        if corpus_data.get("modelAssetSha256") != manifest.get("modelSha"):
            collector.add("CONTEXT_HASH_MISMATCH",
                          "corpus manifest modelAssetSha256 differs from manifest.modelSha",
                          {"field": "modelAssetSha256", "source": "corpus-inventory.json"})
        if corpus_data.get("corpusSha256") != manifest.get("corpusSha"):
            collector.add("CONTEXT_HASH_MISMATCH",
                          "corpus manifest corpusSha256 differs from manifest.corpusSha",
                          {"field": "corpusSha256", "source": "corpus-inventory.json"})


def _load_gates(root: Path, manifest, collector: IssueCollector) -> dict:
    files = manifest.get("files", {}) if manifest else {}
    raw_by_gate = {}
    for gate in GATES:
        rel = f"gates/{gate}.jsonl"
        path = root / rel
        if not path.is_file():
            collector.add("MISSING_GATE_EVIDENCE", f"missing raw evidence for {gate}",
                          {"gate": gate, "file": rel})
            continue
        try:
            raw = path.read_bytes()
        except OSError as error:
            collector.add("MISSING_GATE_EVIDENCE",
                          f"unable to read raw evidence for {gate}: {error}",
                          {"gate": gate, "file": rel})
            continue
        if not raw.strip():
            collector.add("MISSING_GATE_EVIDENCE", f"raw evidence for {gate} is empty",
                          {"gate": gate, "file": rel})
            continue
        expected = files.get(rel)
        if not _valid_sha(expected) or hashlib.sha256(raw).hexdigest() != expected:
            collector.add("CHECKSUM_MISMATCH", f"SHA-256 binding failed for {rel}",
                          {"gate": gate, "file": rel})
            continue
        try:
            summarize_bytes(raw)
        except EvidenceError as error:
            collector.add(error.code, f"{gate} raw evidence rejected: {error}", {"gate": gate})
            continue
        try:
            records = [json.loads(line) for line in raw.decode("utf-8").splitlines() if line.strip()]
        except (UnicodeError, json.JSONDecodeError) as error:
            collector.add("INVALID_JSON", f"{gate} cannot parse raw records: {error}", {"gate": gate})
            continue
        raw_by_gate[gate] = (raw, records)
    for rel in files:
        if not (root / rel).is_file():
            collector.add("CHECKSUM_MISMATCH", f"manifest lists missing file: {rel}", {"file": rel})
    return raw_by_gate


def _check_context_binding(raw_by_gate: dict, manifest, collector: IssueCollector):
    if not manifest:
        return
    for gate, (_, records) in raw_by_gate.items():
        for record in records:
            for field in ("buildSha", "configSha"):
                value = record.get(field)
                if not _valid_sha(value):
                    collector.add("CONTEXT_HASH_MISMATCH",
                                  f"{gate} record {field} is not a 64 lowercase hex sha256",
                                  {"gate": gate, "field": field})
                elif value != manifest.get(field):
                    collector.add("CONTEXT_HASH_MISMATCH",
                                  f"{gate} record {field} differs from manifest",
                                  {"gate": gate, "field": field})
            if gate in ("G0-02", "G0-03"):
                for field in ("modelSha", "corpusSha"):
                    value = record.get(field)
                    if not _valid_sha(value):
                        collector.add("CONTEXT_HASH_MISMATCH",
                                      f"{gate} record {field} is not a 64 lowercase hex sha256",
                                      {"gate": gate, "field": field})
                    elif value != manifest.get(field):
                        collector.add("CONTEXT_HASH_MISMATCH",
                                      f"{gate} record {field} differs from manifest",
                                      {"gate": gate, "field": field})
            elif gate in ("G0-05", "G0-06", "G0-07"):
                for field in ("fixtureSha", "outputSha"):
                    if not _valid_sha(record.get(field)):
                        collector.add("CONTEXT_HASH_MISMATCH",
                                      f"{gate} record {field} is missing or malformed",
                                      {"gate": gate, "field": field})
                for field in ("modelSha", "corpusSha"):
                    value = record.get(field)
                    if value is None:
                        continue
                    if not _valid_sha(value):
                        collector.add("CONTEXT_HASH_MISMATCH",
                                      f"{gate} record {field} is not a 64 lowercase hex sha256",
                                      {"gate": gate, "field": field})
                    elif value != manifest.get(field):
                        collector.add("CONTEXT_HASH_MISMATCH",
                                      f"{gate} record {field} differs from manifest",
                                      {"gate": gate, "field": field})
            if record.get("success") is False:
                collector.add("FAILED_SAMPLES", f"{gate} contains a failed measurement",
                              {"gate": gate, "errorCode": record.get("errorCode")})


def _audit_metric_labels(raw_by_gate: dict, collector: IssueCollector) -> dict:
    cache_states = set()
    thermal_states = set()
    clock_sources = set()
    case_ids = set()
    cache_by_run = defaultdict(set)
    thermal_by_run = defaultdict(set)
    for gate, (_, records) in raw_by_gate.items():
        for record in records:
            run_id = record.get("runId")
            cache = record.get("cacheState")
            thermal = record.get("thermalState")
            cache_states.add(str(cache))
            thermal_states.add(str(thermal))
            clock_sources.add(record.get("clockSource"))
            case_ids.add(str(record.get("caseId", "")).split("-")[0])
            cache_by_run[run_id].add(cache)
            thermal_by_run[run_id].add(thermal)
            if cache not in VALID_CACHE_STATES or _contains_placeholder(cache):
                collector.add("FALSIFIED_METRIC_LABELS",
                              f"{gate} record has invalid cacheState label: {cache!r}",
                              {"gate": gate, "runId": run_id, "field": "cacheState"})
            if thermal not in VALID_THERMAL_STATES or _contains_placeholder(thermal):
                collector.add("FALSIFIED_METRIC_LABELS",
                              f"{gate} record has invalid thermalState label: {thermal!r}",
                              {"gate": gate, "runId": run_id, "field": "thermalState"})
    conflicting_runs = []
    for run_id in sorted(cache_by_run, key=str):
        if len(cache_by_run[run_id]) > 1:
            values = sorted(str(value) for value in cache_by_run[run_id])
            conflicting_runs.append({"runId": run_id, "field": "cacheState", "values": values})
            collector.add("FALSIFIED_METRIC_LABELS",
                          f"conflicting cacheState labels within runId {run_id}",
                          {"runId": run_id, "field": "cacheState", "values": values})
        if len(thermal_by_run[run_id]) > 1:
            values = sorted(str(value) for value in thermal_by_run[run_id])
            conflicting_runs.append({"runId": run_id, "field": "thermalState", "values": values})
            collector.add("FALSIFIED_METRIC_LABELS",
                          f"conflicting thermalState labels within runId {run_id}",
                          {"runId": run_id, "field": "thermalState", "values": values})
    return {
        "cacheStates": sorted(cache_states),
        "thermalStates": sorted(thermal_states),
        "clockSources": sorted(str(value) for value in clock_sources),
        "caseIdPrefixes": sorted(case_ids),
        "conflictingRuns": conflicting_runs,
    }


def _buckets(records: list[dict]) -> dict:
    grouped = defaultdict(list)
    for record in records:
        prefix = str(record.get("caseId", "")).lower().split("-")[0]
        grouped[(record.get("deviceSlot"), record.get("cacheState"), record.get("metric"),
                 record.get("metricType"), prefix)].append(record)
    result = {}
    for key, items in grouped.items():
        successful = [item for item in items if item.get("success")]
        metric_type = key[3]
        bucket = {
            "key": key,
            "successCount": len(successful),
            "failureCount": len(items) - len(successful),
            "casePrefixes": [key[4]],
        }
        if metric_type in ("latency", "offset"):
            values = sorted(float(item["value"]) for item in successful)
            bucket["values"] = values
            bucket["stats"] = {"p50Ms": _nearest_rank(values, 0.50),
                               "p95Ms": _nearest_rank(values, 0.95),
                               "maxMs": values[-1] if values else None,
                               "successCount": len(values)}
        elif metric_type in ("rate", "count"):
            values = [float(item["value"]) for item in successful]
            bucket["stats"] = {"mean": sum(values) / len(values) if values else None,
                               "successCount": len(values)}
        else:
            bools = [bool(item["value"]) for item in successful]
            bucket["stats"] = {"trueCount": sum(1 for v in bools if v),
                               "successCount": len(bools)}
        result[key] = bucket
    return result


def _select(device, cache, metric_tokens, buckets, case_tokens=()):
    selected = []
    for (dev, state, metric, _, prefix), bucket in buckets.items():
        if dev != device or (cache is not None and state != cache):
            continue
        if not any(token in str(metric).lower() for token in metric_tokens):
            continue
        if case_tokens and not any(token in prefix for token in case_tokens):
            continue
        selected.append(bucket)
    return selected


def _combined(selected: list[dict]) -> dict:
    values = sorted(value for bucket in selected for value in bucket.get("values", []))
    total = sum(bucket["successCount"] for bucket in selected)
    rates = [bucket["stats"]["mean"] for bucket in selected if bucket["stats"].get("mean") is not None]
    return {
        "successCount": total,
        "p50Ms": _nearest_rank(values, 0.50) if values else None,
        "p95Ms": _nearest_rank(values, 0.95) if values else None,
        "maxMs": values[-1] if values else None,
        "mean": sum(rates) / len(rates) if rates else None,
    }


def _check_g0_02(records, collector: IssueCollector):
    buckets = _buckets(records)
    for device in ("D1", "D2"):
        if not any(key[0] == device for key in buckets):
            collector.add("MISSING_GATE_EVIDENCE", f"G0-02 has no successful record for {device}",
                          {"gate": "G0-02", "device": device})


def _check_g0_03(records, policy: dict, collector: IssueCollector):
    buckets = _buckets(records)
    for device in ("D1", "D2"):
        encode = _select(device, None, ("image.encode.latency",), buckets)
        if not encode:
            collector.add("MISSING_GATE_EVIDENCE", f"G0-03 missing image encode metric for {device}",
                          {"gate": "G0-03", "device": device, "metric": "image.encode.latency"})
        else:
            stats = _combined(encode)
            if stats["successCount"] < THRESHOLDS["minImageSamplesPerDevice"]:
                collector.add("INSUFFICIENT_SAMPLES",
                              f"G0-03 image encode samples below {THRESHOLDS['minImageSamplesPerDevice']} for {device}",
                              {"gate": "G0-03", "device": device, "successCount": stats["successCount"]})
            # p95Ms is None when every encode sample failed; INSUFFICIENT_SAMPLES
            # and FAILED_SAMPLES already report that case, so never compare None.
            if stats["p95Ms"] is not None and stats["p95Ms"] > THRESHOLDS["imageEncodeP95MaxMs"]:
                collector.add("THRESHOLD_NOT_MET",
                              f"G0-03 image encode P95 above {THRESHOLDS['imageEncodeP95MaxMs']}ms for {device}",
                              {"gate": "G0-03", "device": device, "p95Ms": stats["p95Ms"]})
        rates = _select(device, None, ("image.encode.rate", "image.encode.throughput"), buckets)
        if not rates:
            collector.add("MISSING_GATE_EVIDENCE", f"G0-03 missing image encode throughput for {device}",
                          {"gate": "G0-03", "device": device})
        else:
            # mean is None when every throughput sample failed (covered by FAILED_SAMPLES).
            rates_mean = _combined(rates)["mean"]
            if rates_mean is not None and rates_mean < THRESHOLDS["imageEncodeThroughputMin"]:
                collector.add("THRESHOLD_NOT_MET",
                              f"G0-03 image encode throughput below {THRESHOLDS['imageEncodeThroughputMin']}/s for {device}",
                              {"gate": "G0-03", "device": device, "mean": rates_mean})
        visible = _select(device, None, ("ui.visible",), buckets)
        visible_p95 = _combined(visible)["p95Ms"]
        # visible_p95 is None when no visible sample succeeded; never compare None.
        if visible_p95 is not None and visible_p95 > THRESHOLDS["uiVisibleP95MaxMs"]:
            collector.add("THRESHOLD_NOT_MET", f"G0-03 UI visible P95 above 200ms for {device}",
                          {"gate": "G0-03", "device": device})
        frozen = policy["policy"]
        for mode, token in (("DYNAMIC_PROMPT", "dynamic"), ("CACHED_PROMPT", "cached")):
            hot = _select(device, "WARM", ("query",), buckets, case_tokens=(token,))
            if not hot:
                collector.add("MISSING_GATE_EVIDENCE", f"G0-03 missing {mode} hot samples for {device}",
                              {"gate": "G0-03", "device": device, "mode": mode})
                continue
            stats = _combined(hot)
            if stats["successCount"] < THRESHOLDS["minHotSamplesPerMode"]:
                collector.add("INSUFFICIENT_SAMPLES",
                              f"G0-03 {mode} hot samples below {THRESHOLDS['minHotSamplesPerMode']} for {device}",
                              {"gate": "G0-03", "device": device, "mode": mode,
                               "successCount": stats["successCount"]})
            elif (frozen != "LIMITED_SEMANTIC"
                  and not (frozen == "CACHED_GO" and mode == "DYNAMIC_PROMPT")
                  and stats["p95Ms"] is not None
                  and stats["p95Ms"] > THRESHOLDS["hotQueryP95MaxMs"]):
                collector.add("THRESHOLD_NOT_MET",
                              f"G0-03 {mode} hot query P95 above {THRESHOLDS['hotQueryP95MaxMs']}ms for {device}",
                              {"gate": "G0-03", "device": device, "mode": mode,
                               "p95Ms": stats["p95Ms"]})
        cold = _select(device, "COLD", ("query",), buckets)
        cold_stats = _combined(cold)
        if not cold or cold_stats["successCount"] < THRESHOLDS["minColdSamplesPerDevice"]:
            collector.add("INSUFFICIENT_SAMPLES", f"G0-03 cold samples insufficient for {device}",
                          {"gate": "G0-03", "device": device})
        elif cold_stats["p95Ms"] is not None and cold_stats["p95Ms"] > THRESHOLDS["coldQueryP95MaxMs"]:
            collector.add("THRESHOLD_NOT_MET", f"G0-03 cold query P95 above 1500ms for {device}",
                          {"gate": "G0-03", "device": device, "p95Ms": cold_stats["p95Ms"]})


def _retrieval_candidates(raw: bytes):
    """Yield the whole raw JSONL first, then a latency/offset-only view as a fallback.

    G0-03 also carries non-latency metrics (for example image encode throughput),
    while the retrieval-decision verifier only accepts latency/offset evidence.
    """
    yield raw
    try:
        records = [json.loads(line) for line in raw.decode("utf-8").splitlines() if line.strip()]
    except (UnicodeError, json.JSONDecodeError):
        return
    filtered = [
        record for record in records
        if isinstance(record, dict) and record.get("metricType") in ("latency", "offset")
    ]
    if not filtered or len(filtered) == len(records):
        return
    text = "\n".join(
        json.dumps(record, ensure_ascii=False, separators=(",", ":")) for record in filtered
    ) + "\n"
    yield text.encode("utf-8")


def _check_g0_04(raw: bytes, policy: dict, collector: IssueCollector) -> str | None:
    result = None
    failure = None
    for candidate in _retrieval_candidates(raw):
        try:
            result = retrieval.evaluate_bytes(candidate, policy=policy)
            break
        except retrieval.DecisionError as error:
            failure = error
            if error.code == "INVALID_METRIC_TYPE":
                continue
            break
        except (EvidenceError, UnicodeError, ValueError, KeyError, TypeError,
                json.JSONDecodeError) as error:
            failure = error
            break
    if result is None:
        code = getattr(failure, "code", "INVALID_EVIDENCE")
        collector.add("RETRIEVAL_DECISION_FAILED",
                      f"G0-04 verification failed: {failure}",
                      {"gate": "G0-04", "code": code})
        return None
    if result["policy"] != policy["policy"]:
        collector.add("POLICY_MISMATCH", "G0-04 policy differs from frozen retrieval policy",
                      {"recomputed": result["policy"], "policy": policy["policy"]})
        return None
    return result["policy"]


def _check_g0_05(records, collector: IssueCollector) -> bool:
    buckets = _buckets(records)
    ok = True
    for device in ("D1", "D2"):
        photo = _select(device, None, ("render.photo", "photo.render"), buckets)
        count = _combined(photo)["successCount"]
        if count < THRESHOLDS["minPhotoRenderSamplesPerDevice"]:
            collector.add("INSUFFICIENT_SAMPLES",
                          f"G0-05 photo render samples below {THRESHOLDS['minPhotoRenderSamplesPerDevice']} for {device}",
                          {"gate": "G0-05", "device": device, "successCount": count})
            ok = False
    return ok


def _check_g0_06(records, collector: IssueCollector) -> bool:
    buckets = _buckets(records)
    checks = (("join", THRESHOLDS["syncJoinMaxMs"]),
              ("marker", THRESHOLDS["syncMarkerMaxMs"]),
              ("drift", THRESHOLDS["syncDriftMaxMs"]))
    ok = True
    for device in ("D1", "D2"):
        for token, limit in checks:
            selected = _select(device, None, (token,), buckets)
            if not selected:
                collector.add("MISSING_GATE_EVIDENCE",
                              f"G0-06 missing {token} sync metric for {device}",
                              {"gate": "G0-06", "device": device, "metric": token})
                ok = False
                continue
            # p95Ms is None when every sample failed: FAILED_SAMPLES already reports the
            # failure, and a gate with zero successful samples cannot pass.
            p95 = _combined(selected)["p95Ms"]
            if p95 is None or p95 > limit:
                ok = False
    return ok


def _check_g0_07(records, collector: IssueCollector) -> bool:
    buckets = _buckets(records)
    ok = True
    for device in ("D1", "D2"):
        warm = _select(device, "WARM", ("replace",), buckets)
        stats = _combined(warm)
        if stats["successCount"] < THRESHOLDS["minReplacementSamplesPerDevice"]:
            collector.add("INSUFFICIENT_SAMPLES",
                          f"G0-07 warm replacement samples below {THRESHOLDS['minReplacementSamplesPerDevice']} for {device}",
                          {"gate": "G0-07", "device": device, "successCount": stats["successCount"]})
            ok = False
        elif stats["p95Ms"] is not None and stats["p95Ms"] > THRESHOLDS["replacementWarmP95MaxMs"]:
            # Threshold breach degrades to RETAIN_PHOTO_ONLY (exit 0), it is not a blocking issue.
            ok = False
    return ok


def evaluate_evidence_dir(evidence_dir: Path, policy_path: Path | None = None) -> dict:
    root = Path(evidence_dir)
    collector = IssueCollector()
    policy = retrieval.load_policy(policy_path)
    manifest = _load_manifest(root, collector)
    license_ok = _check_license(root, collector)
    _check_manifests(root, manifest, collector)
    raw_by_gate = _load_gates(root, manifest, collector)
    _check_context_binding(raw_by_gate, manifest, collector)
    audit = _audit_metric_labels(raw_by_gate, collector)

    retrieval_policy = None
    photo_ok = sync_ok = replacement_ok = False
    if "G0-02" in raw_by_gate:
        _check_g0_02(raw_by_gate["G0-02"][1], collector)
    if "G0-03" in raw_by_gate:
        _check_g0_03(raw_by_gate["G0-03"][1], policy, collector)
        retrieval_policy = _check_g0_04(raw_by_gate["G0-03"][0], policy, collector)
    if "G0-05" in raw_by_gate:
        photo_ok = _check_g0_05(raw_by_gate["G0-05"][1], collector)
    if "G0-06" in raw_by_gate:
        sync_ok = _check_g0_06(raw_by_gate["G0-06"][1], collector)
    if "G0-07" in raw_by_gate:
        replacement_ok = _check_g0_07(raw_by_gate["G0-07"][1], collector)

    no_go_reasons = []
    if not photo_ok or not license_ok:
        scope = "STOP_PHOTO_RENDER"
        if license_ok:
            no_go_reasons.append("NO_GO_PHOTO_RENDER")
    elif retrieval_policy == "LIMITED_SEMANTIC":
        scope = "RETAIN_LIMITED_SEMANTIC"
    elif not sync_ok or not replacement_ok:
        scope = "RETAIN_PHOTO_ONLY"
        if not sync_ok:
            no_go_reasons.append("NO_GO_VIDEO_MIX")
        if not replacement_ok:
            no_go_reasons.append("NO_GO_REPLACEMENT")
    elif retrieval_policy == "CACHED_GO":
        scope = "RETAIN_CACHED_RETRIEVAL"
    elif retrieval_policy == "DYNAMIC_GO":
        scope = "RETAIN_FULL_G0"
    else:
        scope = "STOP_PHOTO_RENDER"

    valid = not collector.issues and scope != "STOP_PHOTO_RENDER"
    return {
        "status": "VERIFIED" if valid else "INVALID",
        "verdict": "GO" if valid else "NO_GO",
        "retainedScope": scope,
        "noGoReasons": no_go_reasons,
        "issues": collector.issues,
        "evidenceDir": str(root),
        "thresholds": THRESHOLDS,
        "manifestContextSha256": {field: manifest.get(field) for field in CONTEXT_HASHES} if manifest else {},
        "licenseReviewed": license_ok,
        "retrievalPolicy": retrieval_policy,
        "frozenPolicy": policy["policy"],
        "policyHash": retrieval.policy_hash(policy),
        "gateChecks": {
            "G0-02": "G0-02" in raw_by_gate,
            "G0-03": "G0-03" in raw_by_gate,
            "G0-04": retrieval_policy is not None,
            "G0-05": photo_ok,
            "G0-06": sync_ok,
            "G0-07": replacement_ok,
        },
        "metricLabelAudit": audit,
        "generatedAtUtc": datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z"),
    }


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Verify Xianying G0 release gate")
    parser.add_argument("evidence_dir", nargs="?", default="evidence/g0", type=Path)
    parser.add_argument("--summary-out", type=Path, help="write g0-summary.json only when evidence is valid")
    parser.add_argument("--policy", type=Path, default=retrieval.POLICY_PATH,
                        help="frozen retrieval policy JSON path")
    try:
        args = parser.parse_args(argv)
    except SystemExit as error:
        return 2 if error.code != 0 else 0

    try:
        result = evaluate_evidence_dir(args.evidence_dir, policy_path=args.policy)
    except (retrieval.DecisionError, EvidenceError, OSError, UnicodeError,
            ValueError, TypeError, KeyError, json.JSONDecodeError) as error:
        payload = {"code": getattr(error, "code", "GATE_ERROR"), "message": str(error)}
        print(json.dumps(payload, ensure_ascii=False, sort_keys=True), file=sys.stderr)
        return 2

    if result["status"] == "VERIFIED" and args.summary_out is not None:
        try:
            args.summary_out.parent.mkdir(parents=True, exist_ok=True)
            args.summary_out.write_text(
                json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
            )
        except OSError as error:
            print(json.dumps({"code": "SUMMARY_WRITE_FAILED", "message": str(error)},
                             ensure_ascii=False, sort_keys=True), file=sys.stderr)
            return 2

    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0 if result["status"] == "VERIFIED" else 1


if __name__ == "__main__":
    raise SystemExit(main())
