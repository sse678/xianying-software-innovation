"""Verify the G0-04 retrieval decision from raw JSONL or a summary JSON."""

import argparse
import hashlib
import json
import math
import os
import re
import sys
import tempfile
from collections import defaultdict
from datetime import datetime, timezone
from pathlib import Path

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from summarize_evidence import (  # noqa: E402
    GROUP_FIELDS,
    EvidenceError,
    _nearest_rank,
    summarize_bytes,
)

POLICY_PATH = Path(__file__).resolve().parents[2] / "config" / "g0" / "retrieval-policy.json"
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
ALLOWED_POLICIES = ("DYNAMIC_GO", "CACHED_GO", "LIMITED_SEMANTIC")
STATUS_UNVERIFIED = "UNVERIFIED_PENDING_REAL_DEVICE_EVIDENCE"
STATUS_FROZEN_VERIFIED = "FROZEN_VERIFIED"
ALLOWED_STATUSES = (STATUS_UNVERIFIED, STATUS_FROZEN_VERIFIED)
LATENCY_METRIC_TYPES = ("latency", "offset")
ISO_UTC_Z_RE = re.compile(
    r"^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:\.(\d{1,9}))?Z$"
)
SUMMARY_ENVELOPE = (
    "schemaVersion",
    "toolVersion",
    "inputSha256",
    "generatedAtUtc",
    "recordCount",
    "invalidCount",
    "groups",
    "errors",
)


class DecisionError(Exception):
    def __init__(self, code: str, message: str, details: dict | None = None):
        super().__init__(message)
        self.code = code
        self.message = message
        self.details = details or {}


def _parse_utc_z(value) -> datetime:
    if not isinstance(value, str):
        raise ValueError("timestamp must be a string")
    match = ISO_UTC_Z_RE.fullmatch(value)
    if not match:
        raise ValueError("timestamp must be ISO-8601 UTC ending in Z")
    fraction = (match.group(2) or "") + "000000"
    parsed = datetime.fromisoformat(f"{match.group(1)}.{fraction[:6]}+00:00")
    return parsed.astimezone(timezone.utc)


def policy_hash(policy: dict) -> str:
    """SHA-256 of the canonical policy JSON with ``verification`` excluded."""
    body = {key: value for key, value in policy.items() if key != "verification"}
    canonical = json.dumps(body, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def _validate_verification(policy: dict) -> dict | None:
    status = policy.get("status")
    verification = policy.get("verification")
    if status == STATUS_UNVERIFIED:
        if verification is not None:
            raise DecisionError("POLICY_INVALID", "unverified policy must not carry verification")
        return None
    if status != STATUS_FROZEN_VERIFIED:
        raise DecisionError("POLICY_INVALID", "policy status is not allowed")
    if not isinstance(verification, dict):
        raise DecisionError("POLICY_INVALID", "FROZEN_VERIFIED policy requires a verification object")
    try:
        verified_at = _parse_utc_z(verification.get("verifiedAtUtc"))
    except (TypeError, ValueError) as error:
        raise DecisionError("POLICY_INVALID",
                            "verification.verifiedAtUtc is not a valid UTC timestamp") from error
    if verified_at > datetime.now(timezone.utc):
        raise DecisionError("POLICY_INVALID", "verification.verifiedAtUtc is in the future")
    for field in ("inputSha256", "policyHash"):
        value = verification.get(field)
        if not isinstance(value, str) or not SHA256_RE.fullmatch(value):
            raise DecisionError("POLICY_INVALID",
                                f"verification.{field} is not a 64 lowercase hex sha256")
    if verification["policyHash"] != policy_hash(policy):
        raise DecisionError("POLICY_INVALID",
                            "verification.policyHash does not match policy content")
    return verification


def _validate_policy(policy) -> dict:
    if not isinstance(policy, dict):
        raise DecisionError("POLICY_INVALID", "policy must be a JSON object")
    if policy.get("policy") not in ALLOWED_POLICIES:
        raise DecisionError("POLICY_INVALID", "policy value is not allowed")
    allowed = policy.get("allowedStatuses")
    if allowed is not None and (
        not isinstance(allowed, list) or set(allowed) != set(ALLOWED_STATUSES)
    ):
        raise DecisionError("POLICY_INVALID", "allowedStatuses does not match supported statuses")
    if policy.get("status") not in ALLOWED_STATUSES:
        raise DecisionError("POLICY_INVALID", "policy status is not allowed")
    for key in ("hotP95MaxMs", "coldP95MaxMs", "noGoScanP95MaxMs", "noGoEncodeP95MaxMs",
                "minSuccessfulSamplesPerMode", "minColdSamplesPerDevice"):
        value = policy.get(key)
        if not isinstance(value, (int, float)) or isinstance(value, bool) or value <= 0:
            raise DecisionError("POLICY_INVALID", f"invalid policy threshold: {key}")
    _validate_verification(policy)
    return policy


def load_policy(path: Path | None = None) -> dict:
    target = POLICY_PATH if path is None else Path(path)
    try:
        policy = json.loads(target.read_text(encoding="utf-8"))
    except (OSError, UnicodeError, json.JSONDecodeError) as error:
        raise DecisionError("POLICY_LOAD_FAILED", f"unable to load policy: {error}") from error
    return _validate_policy(policy)


def _now_utc_z() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def _frozen_policy_document(policy: dict, input_sha: str, verified_at: str) -> dict:
    frozen = json.loads(json.dumps(policy, ensure_ascii=False))
    frozen.pop("verification", None)
    frozen["status"] = STATUS_FROZEN_VERIFIED
    frozen["verification"] = {
        "verifiedAtUtc": verified_at,
        "inputSha256": input_sha,
        "policyHash": policy_hash(frozen),
    }
    return frozen


def _atomic_write_json(path: Path, payload: dict) -> None:
    target = Path(path)
    target.parent.mkdir(parents=True, exist_ok=True)
    handle = tempfile.NamedTemporaryFile(
        "w", encoding="utf-8", dir=str(target.parent),
        prefix=f".{target.name}.", suffix=".tmp", delete=False,
    )
    temp_path = Path(handle.name)
    try:
        with handle:
            json.dump(payload, handle, ensure_ascii=False, indent=2)
            handle.write("\n")
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temp_path, target)
    except BaseException:
        try:
            temp_path.unlink()
        except OSError:
            pass
        raise


def is_summary_text(text: str) -> bool:
    stripped = text.lstrip()
    if not stripped or stripped[0] not in "[{":
        return False
    if '"groups"' not in stripped:
        return False
    try:
        parsed = json.loads(stripped)
    except (json.JSONDecodeError, UnicodeError):
        return False
    return isinstance(parsed, dict) and isinstance(parsed.get("groups"), list)


def _reject_non_finite(token: str):
    raise EvidenceError("INVALID_JSON", f"non-finite number: {token}")


def _parse_records(text: str) -> list[dict]:
    records = []
    for number, line in enumerate(text.splitlines(), start=1):
        if not line.strip():
            raise EvidenceError("INVALID_JSON", f"blank line at {number}")
        try:
            record = json.loads(line, parse_constant=_reject_non_finite)
        except EvidenceError:
            raise
        except (json.JSONDecodeError, UnicodeError) as error:
            raise EvidenceError("INVALID_JSON", f"invalid JSON at line {number}") from error
        if not isinstance(record, dict):
            raise EvidenceError("SCHEMA_VALIDATION", f"line {number} is not an object")
        records.append(record)
    if not records:
        raise EvidenceError("EMPTY_INPUT", "input contains no records")
    return records


def _require_sha(value, field: str) -> str:
    if value is None or value == "":
        raise DecisionError("MISSING_HASH", f"{field} is missing", {"field": field})
    if not isinstance(value, str) or not SHA256_RE.fullmatch(value):
        raise DecisionError("INVALID_HASH", f"{field} is not a 64 lowercase hex sha256", {"field": field})
    return value


def _mode_and_kind(entry: dict) -> tuple[str, str, str | None]:
    key = entry["key"]
    cache = str(key.get("cacheState") or "")
    metric = str(key.get("metric") or "")
    case = str(key.get("caseId") or "")
    mode_hint = str(key.get("mode") or "")
    token = f"{mode_hint} {metric} {case}".lower()
    if "scan" in token:
        kind = "scan"
    elif "encode" in token:
        kind = "encode"
    else:
        kind = "query"
    if cache == "COLD" or "cold" in token:
        state = "cold"
    elif cache == "WARM" or "hot" in token or "warm" in token:
        state = "hot"
    else:
        state = "other"
    mode = None
    if kind == "query":
        if "dynamic" in token and "cached" not in token:
            mode = "DYNAMIC_PROMPT"
        elif "cached" in token or state == "cold":
            mode = "CACHED_PROMPT"
    return kind, state, mode


def _require_latency_entry(entry: dict) -> None:
    key = entry.get("key") if isinstance(entry, dict) else None
    key = key if isinstance(key, dict) else {}
    metric_type = key.get("metricType")
    if metric_type not in LATENCY_METRIC_TYPES:
        raise DecisionError(
            "INVALID_METRIC_TYPE",
            "only latency or offset metrics can be aggregated as milliseconds",
            {"metric": key.get("metric"), "metricType": metric_type},
        )
    stats = entry.get("stats")
    if not isinstance(stats, dict):
        raise DecisionError("MISSING_P95", "latency entry has no stats object",
                            {"metric": key.get("metric")})
    for field in ("p50Ms", "p95Ms", "maxMs"):
        if stats.get(field) is None:
            raise DecisionError("MISSING_P95", f"{field} is null for latency evidence",
                                {"metric": key.get("metric"), "field": field})


def _weighted_percentile(entries: list[dict], percentile: float, field: str) -> float | None:
    for entry in entries:
        _require_latency_entry(entry)
    total = sum(entry["successCount"] for entry in entries)
    if total <= 0:
        return None
    rank = max(1, math.ceil(percentile * total))
    cumulative = 0
    for entry in sorted(entries, key=lambda item: float(item["stats"][field])):
        cumulative += entry["successCount"]
        if cumulative >= rank:
            return float(entry["stats"][field])
    return float(entries[-1]["stats"][field])


def _stats_from_entries(entries: list[dict]) -> dict:
    for entry in entries:
        _require_latency_entry(entry)
    if not entries:
        return {"p50Ms": None, "p95Ms": None, "maxMs": None, "successCount": 0}
    return {
        "p50Ms": _weighted_percentile(entries, 0.50, "p50Ms"),
        "p95Ms": _weighted_percentile(entries, 0.95, "p95Ms"),
        "maxMs": max(float(entry["stats"]["maxMs"]) for entry in entries),
        "successCount": sum(entry["successCount"] for entry in entries),
    }


def _entries_from_raw(records: list[dict], raw: bytes) -> tuple[list[dict], list[dict]]:
    summary = summarize_bytes(raw)
    grouped = defaultdict(list)
    for record in records:
        _, _, mode = _mode_and_kind({"key": record})
        coarse = tuple(record.get(field) for field in GROUP_FIELDS)
        # Keep query modes separate: summarize_evidence groups by GROUP_FIELDS only,
        # which does not include caseId, so dynamic and cached samples can share a group.
        grouped[coarse + (mode, record.get("caseId"))].append(record)

    entries = []
    for key_values, group_records in grouped.items():
        successful = [record for record in group_records if record["success"]]
        metric_type = group_records[0]["metricType"]
        if metric_type in ("latency", "offset"):
            values = sorted(float(record["value"]) for record in successful)
            stats = {
                "minMs": values[0] if values else None,
                "p50Ms": _nearest_rank(values, 0.50),
                "p95Ms": _nearest_rank(values, 0.95),
                "maxMs": values[-1] if values else None,
            }
        elif metric_type in ("rate", "count"):
            values = [float(record["value"]) for record in successful]
            stats = {"min": min(values) if values else None,
                     "mean": sum(values) / len(values) if values else None,
                     "max": max(values) if values else None}
        else:
            bools = [bool(record["value"]) for record in successful]
            stats = {"trueCount": sum(1 for v in bools if v),
                     "falseCount": sum(1 for v in bools if not v)}
        key = dict(zip(GROUP_FIELDS, key_values[:len(GROUP_FIELDS)]))
        key["mode"] = key_values[len(GROUP_FIELDS)]
        key["caseId"] = key_values[len(GROUP_FIELDS) + 1]
        entries.append(
            {
                "key": key,
                "sampleCount": len(group_records),
                "successCount": len(successful),
                "failureCount": len(group_records) - len(successful),
                "runIds": sorted({record["runId"] for record in group_records}),
                "stats": stats,
            }
        )

    coarse_totals = defaultdict(lambda: [0, 0])
    for entry in entries:
        coarse = tuple(entry["key"].get(field) for field in GROUP_FIELDS)
        coarse_totals[coarse][0] += entry["sampleCount"]
        coarse_totals[coarse][1] += entry["successCount"]
    if len(coarse_totals) != len(summary["groups"]):
        raise DecisionError("SUMMARY_MISMATCH", "recomputed group count differs from summarize_evidence")
    for group in summary["groups"]:
        coarse = tuple(group["key"].get(field) for field in GROUP_FIELDS)
        totals = coarse_totals.get(coarse)
        if totals is None or totals[0] != group["sampleCount"] or totals[1] != group["successCount"]:
            raise DecisionError("SUMMARY_MISMATCH", "recomputed counts differ from summarize_evidence")
    return entries, records


def _entries_from_summary(summary: dict) -> list[dict]:
    for field in SUMMARY_ENVELOPE:
        if field not in summary:
            raise DecisionError("INVALID_SUMMARY", f"summary missing field: {field}")
    if summary["schemaVersion"] != "1.0.0" or summary["toolVersion"] != "1.0.0":
        raise DecisionError("INVALID_SUMMARY", "unsupported summary version")
    _require_sha(summary["inputSha256"], "inputSha256")
    try:
        datetime.fromisoformat(str(summary["generatedAtUtc"]).replace("Z", "+00:00"))
    except (TypeError, ValueError) as error:
        raise DecisionError("INVALID_SUMMARY", "invalid generatedAtUtc") from error
    if summary["invalidCount"] != 0 or summary["errors"]:
        raise DecisionError("INVALID_SUMMARY", "summary contains validation errors")
    entries = []
    total = 0
    for index, group in enumerate(summary["groups"]):
        if not isinstance(group, dict) or not isinstance(group.get("key"), dict):
            raise DecisionError("INVALID_SUMMARY", f"group {index} is malformed")
        key = group["key"]
        for field in GROUP_FIELDS:
            if field not in key:
                raise DecisionError("INVALID_SUMMARY", f"group {index} missing key field: {field}")
        sample_count = group.get("sampleCount")
        success_count = group.get("successCount")
        failure_count = group.get("failureCount")
        run_ids = group.get("runIds")
        stats = group.get("stats")
        if (not all(isinstance(v, int) and v >= 0 for v in (sample_count, success_count, failure_count))
                or sample_count != success_count + failure_count):
            raise DecisionError("INVALID_SUMMARY", f"group {index} sample counts are inconsistent")
        if not isinstance(run_ids, list) or not run_ids or not all(isinstance(v, str) for v in run_ids):
            raise DecisionError("INVALID_SUMMARY", f"group {index} runIds are invalid")
        if not isinstance(stats, dict):
            raise DecisionError("INVALID_SUMMARY", f"group {index} stats are invalid")
        if key.get("metricType") in ("latency", "offset") and any(
            stats.get(f) is None for f in ("p50Ms", "p95Ms", "maxMs")
        ):
            raise DecisionError("MISSING_P95", f"group {index} has no latency percentiles")
        entries.append(
            {
                "key": key,
                "sampleCount": sample_count,
                "successCount": success_count,
                "failureCount": failure_count,
                "runIds": sorted(run_ids),
                "stats": stats,
            }
        )
        total += sample_count
    if total != summary["recordCount"]:
        raise DecisionError("INVALID_SUMMARY", "recordCount differs from group sample totals")
    return entries


def _validate_entries(entries: list[dict], policy: dict) -> dict:
    hashes = {field: set() for field in policy["requiredHashes"]}
    build_by_bucket = defaultdict(set)
    for entry in entries:
        key = entry["key"]
        metric_type = key.get("metricType")
        if metric_type not in LATENCY_METRIC_TYPES:
            raise DecisionError(
                "INVALID_METRIC_TYPE",
                "evidence metricType is not latency or offset",
                {"metric": key.get("metric"), "metricType": metric_type},
            )
        if entry["failureCount"] > 0:
            raise DecisionError("FAILED_SAMPLES", "failed samples present in evidence",
                                {"metric": key.get("metric"), "failureCount": entry["failureCount"]})
        if entry["stats"].get("p95Ms") is None:
            raise DecisionError("MISSING_P95", "p95Ms is null for latency evidence", {"metric": key.get("metric")})
        if len(set(entry["runIds"])) != 1:
            raise DecisionError("MIXED_RUN_ID", "multiple runId values in one group", {"runIds": entry["runIds"]})
        for field in policy["requiredHashes"]:
            value = _require_sha(key.get(field), field)
            hashes[field].add(value)
        bucket = (key.get("gate"), key.get("deviceSlot"), key.get("metric"),
                  key.get("cacheState"), key.get("caseId"))
        build_by_bucket[bucket].add(key.get("buildSha"))

    for bucket, values in build_by_bucket.items():
        if len(values) > 1:
            raise DecisionError("MIXED_BUILD_SHA", "mixed buildSha within one measurement bucket",
                                {"bucket": list(bucket), "buildSha": sorted(values)})
    if len(hashes["buildSha"]) > 1:
        raise DecisionError("MIXED_BUILD_SHA", "inconsistent buildSha across groups",
                            {"buildSha": sorted(hashes["buildSha"])})
    for field in ("modelSha", "corpusSha", "configSha"):
        if len(hashes[field]) > 1:
            raise DecisionError("MIXED_CONTEXT_HASH", f"inconsistent {field} across groups",
                                {field: sorted(hashes[field])})
    return {field: next(iter(values)) for field, values in hashes.items()}


def _precheck_raw_hashes(records: list[dict], policy: dict):
    """Report explicit hash errors before schema validation rejects the record."""
    for record in records:
        if record.get("gate") not in ("G0-03", "G0-04"):
            continue
        for field in policy["requiredHashes"]:
            value = record.get(field)
            if value is None or value == "":
                raise DecisionError("MISSING_HASH", f"{field} is missing", {"field": field})
            if not isinstance(value, str) or not SHA256_RE.fullmatch(value):
                raise DecisionError("INVALID_HASH",
                                    f"{field} is not a 64 lowercase hex sha256", {"field": field})


def evaluate_bytes(raw: bytes, policy: dict | None = None, policy_path: Path | None = None) -> dict:
    active_policy = load_policy(policy_path) if policy is None else _validate_policy(policy)
    if not raw or not raw.strip():
        raise EvidenceError("EMPTY_INPUT", "input contains no records")
    text = raw.decode("utf-8")
    records = []
    if is_summary_text(text):
        input_kind = "summary"
        parsed = json.loads(text)
        entries = _entries_from_summary(parsed)
        input_sha = parsed["inputSha256"]
    else:
        input_kind = "jsonl"
        records = _parse_records(text)
        _precheck_raw_hashes(records, active_policy)
        entries, records = _entries_from_raw(records, raw)
        input_sha = hashlib.sha256(raw).hexdigest()

    verification = _validate_verification(active_policy)
    if active_policy["status"] == STATUS_FROZEN_VERIFIED and input_sha != verification["inputSha256"]:
        raise DecisionError(
            "POLICY_VERIFICATION_MISMATCH",
            "input sha256 differs from frozen policy verification.inputSha256",
            {"inputSha256": input_sha, "expectedInputSha256": verification["inputSha256"]},
        )

    present_devices = {entry["key"].get("deviceSlot") for entry in entries}
    for device in active_policy.get("requiredDevices", ("D1", "D2")):
        if device not in present_devices:
            raise DecisionError("MISSING_DEVICE_SLOT", f"missing required device slot: {device}",
                                {"device": device})
    context_hashes = _validate_entries(entries, active_policy)
    buckets = defaultdict(list)
    scan_entries = []
    encode_entries = []
    for entry in entries:
        kind, state, mode = _mode_and_kind(entry)
        device = entry["key"].get("deviceSlot")
        if kind == "scan":
            scan_entries.append(entry)
        elif kind == "encode":
            encode_entries.append(entry)
        elif mode is not None and state in ("hot", "cold") and device in ("D1", "D2"):
            buckets[(device, mode, state)].append(entry)
        elif kind == "query" and mode is None:
            raise DecisionError("MODE_UNRESOLVABLE",
                                "cannot distinguish DYNAMIC_PROMPT from CACHED_PROMPT; "
                                "use raw JSONL with caseId or distinct mode metrics",
                                {"metric": entry["key"].get("metric")})

    required_devices = tuple(active_policy.get("requiredDevices", ("D1", "D2")))
    required_modes = tuple(active_policy.get("requiredModes", ("DYNAMIC_PROMPT", "CACHED_PROMPT")))
    min_samples = active_policy["minSuccessfulSamplesPerMode"]
    min_cold = active_policy["minColdSamplesPerDevice"]
    hot_max = active_policy["hotP95MaxMs"]
    cold_max = active_policy["coldP95MaxMs"]

    modes_report = {}
    for device in required_devices:
        modes_report[device] = {}
        for mode in required_modes:
            hot = buckets.get((device, mode, "hot"), [])
            cold = buckets.get((device, mode, "cold"), [])
            if not hot:
                raise DecisionError("MISSING_HOT_EVIDENCE", f"missing hot evidence for {device}/{mode}")
            if sum(entry["successCount"] for entry in hot) < min_samples:
                raise DecisionError("INSUFFICIENT_SAMPLES",
                                    f"{device}/{mode} hot success samples below {min_samples}",
                                    {"device": device, "mode": mode,
                                     "successCount": sum(entry["successCount"] for entry in hot),
                                     "minimum": min_samples})
            hot_stats = _stats_from_entries(hot)
            cold_stats = _stats_from_entries(cold) if cold else None
            modes_report[device][mode] = {"hot": hot_stats, "cold": cold_stats}

    cold_by_device = {}
    for device in required_devices:
        cold_parts = [modes_report[device][mode]["cold"] for mode in required_modes
                      if modes_report[device][mode]["cold"] is not None]
        if not cold_parts:
            raise DecisionError("MISSING_COLD_EVIDENCE", f"missing cold evidence for {device}")
        cold_total = sum(part["successCount"] for part in cold_parts)
        if cold_total < min_cold:
            raise DecisionError("INSUFFICIENT_SAMPLES", f"{device} cold success samples below {min_cold}",
                                {"device": device, "successCount": cold_total, "minimum": min_cold})
        cold_by_device[device] = max(float(part["p95Ms"]) for part in cold_parts)

    no_go_reasons = []
    if scan_entries:
        scan_p95 = _stats_from_entries(scan_entries)["p95Ms"]
        if scan_p95 > active_policy["noGoScanP95MaxMs"]:
            no_go_reasons.append("NO_GO_SCAN_EXCEEDS_300MS")
    else:
        scan_p95 = None
    if encode_entries:
        encode_p95 = _stats_from_entries(encode_entries)["p95Ms"]
        if encode_p95 > active_policy["noGoEncodeP95MaxMs"]:
            no_go_reasons.append("NO_GO_ENCODE_EXCEEDS_150MS")
    else:
        encode_p95 = None

    dynamic_hot_ok = all(
        float(modes_report[device][mode]["hot"]["p95Ms"]) <= hot_max
        for device in required_devices for mode in required_modes
    )
    cached_hot_ok = all(
        float(modes_report[device]["CACHED_PROMPT"]["hot"]["p95Ms"]) <= hot_max
        for device in required_devices
    )
    cold_ok = all(cold_by_device[device] <= cold_max for device in required_devices)
    if not cached_hot_ok:
        no_go_reasons.append("NO_GO_CACHED_SCAN_EXCEEDS_300MS")

    if no_go_reasons or not cold_ok:
        decision = "LIMITED_SEMANTIC"
    elif dynamic_hot_ok:
        decision = "DYNAMIC_GO"
    else:
        decision = "CACHED_GO"

    if decision != active_policy["policy"]:
        raise DecisionError("POLICY_MISMATCH",
                            f"recomputed decision {decision} differs from frozen policy {active_policy['policy']}",
                            {"recomputed": decision, "policy": active_policy["policy"]})

    return {
        "status": "VERIFIED",
        "policy": decision,
        "policyHash": policy_hash(active_policy),
        "policyStatus": active_policy["status"],
        "policyFrozen": active_policy["status"] == STATUS_FROZEN_VERIFIED,
        "verifiedAtUtc": verification["verifiedAtUtc"] if verification is not None else None,
        "inputKind": input_kind,
        "inputSha256": input_sha,
        "recordCount": len(records) if records else sum(e["sampleCount"] for e in entries),
        "groups": len(entries),
        "thresholds": {
            "hotP95MaxMs": hot_max,
            "coldP95MaxMs": cold_max,
            "minSuccessfulSamplesPerMode": min_samples,
            "noGoScanP95MaxMs": active_policy["noGoScanP95MaxMs"],
            "noGoEncodeP95MaxMs": active_policy["noGoEncodeP95MaxMs"],
        },
        "contextSha256": context_hashes,
        "coldP95ByDevice": cold_by_device,
        "modes": modes_report,
        "noGo": {"scanP95Ms": scan_p95, "encodeP95Ms": encode_p95,
                 "triggered": bool(no_go_reasons), "reasons": no_go_reasons},
        "generatedAtUtc": _now_utc_z(),
    }


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Verify Xianying G0-04 retrieval decision")
    parser.add_argument("input", type=Path, help="summary JSON or raw JSONL evidence")
    parser.add_argument("--policy", type=Path, default=POLICY_PATH, help="frozen policy JSON path")
    parser.add_argument("--write-frozen-policy", type=Path, default=None,
                        help="on success, atomically write a FROZEN_VERIFIED policy bound to this input")
    try:
        args = parser.parse_args(argv)
    except SystemExit as error:
        return 2 if error.code != 0 else 0

    try:
        raw = args.input.read_bytes()
    except OSError as error:
        print(json.dumps({"code": "CLI_ERROR", "message": f"cannot read input: {error}"},
                         ensure_ascii=False, sort_keys=True), file=sys.stderr)
        return 2

    try:
        result = evaluate_bytes(raw, policy_path=args.policy)
    except (DecisionError, EvidenceError, UnicodeError, ValueError,
            json.JSONDecodeError, KeyError, TypeError) as error:
        code = getattr(error, "code", "INVALID_EVIDENCE")
        payload = {"code": code, "message": str(error), "details": getattr(error, "details", {})}
        print(json.dumps(payload, ensure_ascii=False, sort_keys=True), file=sys.stderr)
        return 1

    if args.write_frozen_policy is not None:
        try:
            frozen = _frozen_policy_document(
                load_policy(args.policy), result["inputSha256"], _now_utc_z()
            )
            _atomic_write_json(args.write_frozen_policy, frozen)
        except (DecisionError, EvidenceError) as error:
            payload = {"code": getattr(error, "code", "POLICY_WRITE_FAILED"),
                       "message": str(error), "details": getattr(error, "details", {})}
            print(json.dumps(payload, ensure_ascii=False, sort_keys=True), file=sys.stderr)
            return 2
        except OSError as error:
            payload = {"code": "POLICY_WRITE_FAILED",
                       "message": f"cannot write frozen policy: {error}", "details": {}}
            print(json.dumps(payload, ensure_ascii=False, sort_keys=True), file=sys.stderr)
            return 2

    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
