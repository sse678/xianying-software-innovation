"""Verify the Xianying Beta release gate (Q0-08 / Q0-09) from raw evidence.

Scope:
  * ``beta-manifest.json`` context hashes and SHA-256 bindings for every listed file.
  * ``junit/TEST-*.xml`` JUnit results (tests > 0, failures == 0, errors == 0).
  * ``gates/Q0-09.jsonl`` offline cold-start stability: D1 and D2 each need at
    least 10 attempts with at least 9 successful renders (value == true).
  * ``gates/Q0-08.jsonl`` six-participant real-material trial: every distinct
    participant (>= 6) must record the film / replacement / caption tasks
    (value == true, success == true) and one rating in 1..5.
  * Every gate record must carry buildSha/modelSha/corpusSha/configSha equal to
    the manifest context.

Earlier G0 gates (G0-02..G0-07) and their raw evidence remain the
responsibility of ``verify_g0.py``; this verifier intentionally ignores them.

Exit codes:
  0  evidence verified (status VERIFIED, verdict BETA_GO)
  1  evidence present but insufficient/invalid (status INVALID, verdict BETA_NO_GO)
  2  CLI usage, IO, schema loading or summary-write error (structured JSON on stderr)
"""

from __future__ import annotations

import argparse
import fnmatch
import hashlib
import json
import os
import re
import sys
import tempfile
import xml.etree.ElementTree as ET
from collections import defaultdict
from datetime import datetime, timezone
from pathlib import Path, PurePosixPath

from jsonschema import Draft202012Validator
from jsonschema.exceptions import SchemaError

HERE = Path(__file__).resolve().parent
SCHEMA_PATH = HERE / "beta_evidence_schema.json"
MANIFEST_NAME = "beta-manifest.json"
MANIFEST_SCHEMA_VERSION = "1.0.0"

SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
CONTEXT_HASHES = ("buildSha", "modelSha", "corpusSha", "configSha")

Q008_FILE = "gates/Q0-08.jsonl"
Q009_FILE = "gates/Q0-09.jsonl"
JUNIT_PREFIX = "junit/"
JUNIT_PATTERN = "junit/TEST-*.xml"
JUNIT_GLOB = "TEST-*.xml"

Q009_METRIC = "beta.offline.coldstart"
Q009_DEVICE_SLOTS = ("D1", "D2")
Q009_MIN_ATTEMPTS = 10
Q009_MIN_SUCCESSES = 9

TRIAL_TASK_METRICS = (
    "beta.trial.film",
    "beta.trial.replacement",
    "beta.trial.caption",
)
TRIAL_RATING_METRIC = "beta.trial.rating"
TRIAL_KNOWN_METRICS = TRIAL_TASK_METRICS + (TRIAL_RATING_METRIC,)
TRIAL_MIN_PARTICIPANTS = 6
TRIAL_RATING_MIN = 1
TRIAL_RATING_MAX = 5

DEFAULT_EVIDENCE_DIR = "evidence/beta"
THRESHOLDS = {
    "q009MinAttemptsPerDevice": Q009_MIN_ATTEMPTS,
    "q009MinSuccessesPerDevice": Q009_MIN_SUCCESSES,
    "q008MinParticipants": TRIAL_MIN_PARTICIPANTS,
    "trialRatingMin": TRIAL_RATING_MIN,
    "trialRatingMax": TRIAL_RATING_MAX,
}


class CliError(Exception):
    """Argument, IO or schema problem that maps to exit code 2."""

    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code


class _JUnitAttributeError(Exception):
    pass


class IssueCollector:
    """Collects structured issues; exact duplicates are collapsed by code."""

    def __init__(self):
        self.issues: list[dict] = []
        self._seen: set[tuple[str, str, str]] = set()

    def add(self, code: str, message: str, details: dict | None = None):
        details = details or {}
        fingerprint = json.dumps(details, ensure_ascii=False, sort_keys=True, default=str)
        key = (code, message, fingerprint)
        if key in self._seen:
            return
        self._seen.add(key)
        self.issues.append({"code": code, "message": message, "details": details})

    def mark(self) -> int:
        return len(self.issues)

    def has(self, code: str) -> bool:
        return any(item["code"] == code for item in self.issues)


class _StrictArgumentParser(argparse.ArgumentParser):
    def error(self, message):
        raise CliError("INVALID_ARGUMENTS", message)


def _utc_now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def _valid_sha(value) -> bool:
    return isinstance(value, str) and bool(SHA256_RE.fullmatch(value))


def _reject_non_finite(token: str):
    raise ValueError(f"non-finite number: {token}")


def _load_validator() -> Draft202012Validator:
    try:
        schema = json.loads(SCHEMA_PATH.read_text(encoding="utf-8"))
    except (OSError, UnicodeError, ValueError) as error:
        raise CliError("SCHEMA_UNAVAILABLE", f"unable to load {SCHEMA_PATH.name}: {error}") from error
    try:
        Draft202012Validator.check_schema(schema)
    except SchemaError as error:
        raise CliError("SCHEMA_INVALID", f"{SCHEMA_PATH.name} is not a valid schema: {error.message}") from error
    return Draft202012Validator(schema)


def _safe_rel(rel) -> bool:
    """Accept only plain relative POSIX paths that stay inside the evidence dir."""
    if not isinstance(rel, str) or not rel:
        return False
    if "\\" in rel or "\x00" in rel or ":" in rel or rel.startswith("/"):
        return False
    pure = PurePosixPath(rel)
    if pure.is_absolute() or str(pure) != rel:
        return False
    return all(part not in ("", ".", "..") for part in pure.parts)


def _load_manifest(root: Path, collector: IssueCollector):
    path = root / MANIFEST_NAME
    if not path.is_file():
        collector.add("INVALID_MANIFEST", f"{MANIFEST_NAME} is missing",
                      {"file": MANIFEST_NAME, "reason": "MISSING"})
        return None
    try:
        manifest = json.loads(path.read_text(encoding="utf-8"), parse_constant=_reject_non_finite)
    except (OSError, UnicodeError, ValueError) as error:
        collector.add("INVALID_MANIFEST", f"unable to read {MANIFEST_NAME}: {error}",
                      {"file": MANIFEST_NAME, "reason": "UNREADABLE"})
        return None
    if not isinstance(manifest, dict):
        collector.add("INVALID_MANIFEST", f"{MANIFEST_NAME} must be a JSON object",
                      {"file": MANIFEST_NAME, "reason": "NOT_OBJECT"})
        return None
    if manifest.get("schemaVersion") != MANIFEST_SCHEMA_VERSION:
        collector.add("INVALID_MANIFEST",
                      f"{MANIFEST_NAME} schemaVersion must be {MANIFEST_SCHEMA_VERSION}",
                      {"field": "schemaVersion"})
    for field in CONTEXT_HASHES:
        if not _valid_sha(manifest.get(field)):
            collector.add("INVALID_MANIFEST",
                          f"{MANIFEST_NAME} {field} is not a 64 lowercase hex sha256",
                          {"field": field})
    if not isinstance(manifest.get("files"), dict):
        collector.add("INVALID_MANIFEST", f"{MANIFEST_NAME} files must be an object",
                      {"field": "files"})
    return manifest


def _check_manifest_files(root: Path, manifest, collector: IssueCollector) -> dict[str, bytes]:
    """Verify every manifest.files entry; return raw bytes of files with matching SHA-256."""
    loaded: dict[str, bytes] = {}
    files = manifest.get("files") if isinstance(manifest, dict) else None
    if not isinstance(files, dict):
        return loaded
    for rel in sorted(files, key=str):
        expected = files[rel]
        if not _safe_rel(rel):
            collector.add("INVALID_MANIFEST",
                          f"manifest lists unsafe relative path: {rel!r}",
                          {"file": str(rel), "reason": "UNSAFE_PATH"})
            continue
        if not _valid_sha(expected):
            collector.add("INVALID_MANIFEST",
                          f"manifest hash for {rel} is not a 64 lowercase hex sha256",
                          {"file": rel, "reason": "MALFORMED_HASH"})
            continue
        path = root / rel
        if not path.is_file():
            collector.add("CHECKSUM_MISMATCH", f"manifest lists missing file: {rel}",
                          {"file": rel, "reason": "MISSING_FILE"})
            continue
        try:
            raw = path.read_bytes()
        except OSError as error:
            collector.add("CHECKSUM_MISMATCH", f"unable to read {rel}: {error}",
                          {"file": rel, "reason": "UNREADABLE"})
            continue
        actual = hashlib.sha256(raw).hexdigest()
        if actual != expected:
            collector.add("CHECKSUM_MISMATCH", f"SHA-256 mismatch for {rel}",
                          {"file": rel, "expected": expected, "actual": actual})
            continue
        loaded[rel] = raw
    return loaded


def _load_unbound(root: Path, rel: str, collector: IssueCollector):
    path = root / rel
    if not path.is_file():
        collector.add("MISSING_EVIDENCE", f"missing required evidence file {rel}",
                      {"file": rel, "reason": "MISSING_FILE"})
        return None
    try:
        return path.read_bytes()
    except OSError as error:
        collector.add("MISSING_EVIDENCE", f"unable to read required evidence file {rel}: {error}",
                      {"file": rel, "reason": "UNREADABLE"})
        return None


def _manifest_junit_rels(files: dict) -> list[str]:
    return sorted(
        rel for rel in files
        if isinstance(rel, str)
        and _safe_rel(rel)
        and rel.startswith(JUNIT_PREFIX)
        and rel.endswith(".xml")
    )


def _has_required_junit(junit_rels: list[str]) -> bool:
    for rel in junit_rels:
        pure = PurePosixPath(rel)
        if pure.parent == PurePosixPath("junit") and fnmatch.fnmatchcase(pure.name, JUNIT_GLOB):
            return True
    return False


def _collect_evidence(root: Path, manifest, loaded: dict[str, bytes], collector: IssueCollector):
    """Return (gate_raws, junit_raws, required_junit_ok, required_files_ok)."""
    gate_raws: dict[str, bytes] = {}
    junit_raws: dict[str, bytes] = {}
    required_junit_ok = False
    files = manifest.get("files") if isinstance(manifest, dict) else None

    if not isinstance(files, dict):
        # No usable manifest: fall back to on-disk discovery so gate checks can still run.
        for rel in (Q008_FILE, Q009_FILE):
            raw = _load_unbound(root, rel, collector)
            if raw is not None:
                gate_raws[rel] = raw
        junit_dir = root / "junit"
        candidates = sorted(path for path in junit_dir.glob(JUNIT_GLOB) if path.is_file()) if junit_dir.is_dir() else []
        if not candidates:
            collector.add("MISSING_EVIDENCE",
                          f"missing required evidence matching {JUNIT_PATTERN}",
                          {"pattern": JUNIT_PATTERN, "reason": "MISSING_FILE"})
        else:
            required_junit_ok = True
        for path in candidates:
            rel = f"junit/{path.name}"
            try:
                junit_raws[rel] = path.read_bytes()
            except OSError as error:
                collector.add("INVALID_JUNIT_XML", f"unable to read {rel}: {error}", {"file": rel})
        return gate_raws, junit_raws, required_junit_ok

    for rel in (Q008_FILE, Q009_FILE):
        if rel not in files:
            collector.add("MISSING_EVIDENCE",
                          f"manifest does not list required evidence file {rel}",
                          {"file": rel, "reason": "NOT_IN_MANIFEST"})
        elif rel in loaded:
            gate_raws[rel] = loaded[rel]

    junit_rels = _manifest_junit_rels(files)
    required_junit_ok = _has_required_junit(junit_rels)
    if not required_junit_ok:
        collector.add("MISSING_EVIDENCE",
                      f"manifest does not list required evidence matching {JUNIT_PATTERN}",
                      {"pattern": JUNIT_PATTERN, "reason": "NOT_IN_MANIFEST"})
    for rel in junit_rels:
        if rel in loaded:
            junit_raws[rel] = loaded[rel]
    return gate_raws, junit_raws, required_junit_ok


# --------------------------------------------------------------------------- JUnit


def _junit_int_attr(element: ET.Element, name: str) -> int:
    raw = element.get(name)
    if raw is None:
        return 0
    try:
        value = int(raw.strip())
    except (TypeError, ValueError) as error:
        raise _JUnitAttributeError(f"{name}={raw!r} is not an integer") from error
    if value < 0:
        raise _JUnitAttributeError(f"{name}={raw!r} is negative")
    return value


def _local_tag(element: ET.Element) -> str:
    tag = element.tag
    if not isinstance(tag, str):
        return ""
    return tag.rsplit("}", 1)[-1]


def _parse_junit(raw: bytes, rel: str, collector: IssueCollector):
    try:
        root = ET.fromstring(raw)
    except (ET.ParseError, ValueError) as error:
        collector.add("INVALID_JUNIT_XML", f"{rel} is not valid XML: {error}", {"file": rel})
        return None
    name = _local_tag(root)
    if name == "testsuite":
        suites = [root]
    elif name == "testsuites":
        suites = [child for child in list(root) if _local_tag(child) == "testsuite"]
        if not suites:
            suites = [root]
    else:
        collector.add("INVALID_JUNIT_XML",
                      f"{rel} root element must be testsuite or testsuites",
                      {"file": rel, "root": name})
        return None
    stats = {"tests": 0, "failures": 0, "errors": 0, "skipped": 0}
    try:
        for suite in suites:
            for key in stats:
                stats[key] += _junit_int_attr(suite, key)
    except _JUnitAttributeError as error:
        collector.add("INVALID_JUNIT_XML", f"{rel} has an invalid JUnit attribute: {error}",
                      {"file": rel})
        return None
    return stats


def _check_junit(junit_raws: dict[str, bytes], required_junit_ok: bool,
                 collector: IssueCollector) -> tuple[bool, dict]:
    before = collector.mark()
    totals = {"files": [], "tests": 0, "failures": 0, "errors": 0, "skipped": 0}
    for rel in sorted(junit_raws):
        stats = _parse_junit(junit_raws[rel], rel, collector)
        if stats is None:
            continue
        totals["files"].append(rel)
        for key in ("tests", "failures", "errors", "skipped"):
            totals[key] += stats[key]
    if totals["files"]:
        if totals["tests"] <= 0:
            collector.add("NO_JUNIT_TESTS", "JUnit evidence contains zero tests",
                          {"tests": totals["tests"], "files": totals["files"]})
        if totals["failures"] > 0 or totals["errors"] > 0:
            collector.add("JUNIT_FAILURES",
                          "JUnit evidence reports failures or errors",
                          {"failures": totals["failures"], "errors": totals["errors"],
                           "skipped": totals["skipped"], "tests": totals["tests"],
                           "files": totals["files"]})
    passed = bool(totals["files"]) and collector.mark() == before
    if not required_junit_ok:
        passed = False
    return passed, totals


# --------------------------------------------------------------------------- JSONL


def _load_gate_records(raw: bytes, rel: str, validator: Draft202012Validator,
                       collector: IssueCollector) -> tuple[list[tuple[int, dict]], bool]:
    records: list[tuple[int, dict]] = []
    had_errors = False
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError as error:
        collector.add("INVALID_JSON", f"{rel} is not valid UTF-8: {error}", {"file": rel})
        return records, True
    for line_number, line in enumerate(text.splitlines(), start=1):
        if not line.strip():
            collector.add("INVALID_JSON", f"{rel} line {line_number} is blank",
                          {"file": rel, "line": line_number, "reason": "BLANK_LINE"})
            had_errors = True
            continue
        try:
            record = json.loads(line, parse_constant=_reject_non_finite)
        except (json.JSONDecodeError, ValueError) as error:
            collector.add("INVALID_JSON",
                          f"{rel} line {line_number} is not valid JSON: {error}",
                          {"file": rel, "line": line_number})
            had_errors = True
            continue
        if not isinstance(record, dict):
            collector.add("SCHEMA_VALIDATION",
                          f"{rel} line {line_number} is not a JSON object",
                          {"file": rel, "line": line_number, "path": "$"})
            had_errors = True
            continue
        errors = sorted(
            validator.iter_errors(record),
            key=lambda error: (tuple(str(part) for part in error.absolute_path), str(error.validator)),
        )
        if errors:
            first = errors[0]
            path = ".".join(str(part) for part in first.absolute_path) or "$"
            collector.add("SCHEMA_VALIDATION",
                          f"{rel} line {line_number} failed {first.validator} at {path}: {first.message}",
                          {"file": rel, "line": line_number, "path": path,
                           "validator": str(first.validator)})
            had_errors = True
            continue
        records.append((line_number, record))
    return records, had_errors


def _check_context_binding(gate_records: dict[str, list[tuple[int, dict]]],
                           manifest, collector: IssueCollector) -> bool:
    if manifest is None:
        return False
    before = collector.mark()
    for rel in sorted(gate_records):
        for line_number, record in gate_records[rel]:
            for field in CONTEXT_HASHES:
                if record.get(field) != manifest.get(field):
                    collector.add("CONTEXT_HASH_MISMATCH",
                                  f"{rel} line {line_number} {field} differs from manifest",
                                  {"file": rel, "line": line_number, "field": field,
                                   "runId": record.get("runId"), "caseId": record.get("caseId")})
    return collector.mark() == before


# --------------------------------------------------------------------------- Q0-09


def _check_q009(records: list[tuple[int, dict]], had_errors: bool,
                collector: IssueCollector, counts: dict) -> bool:
    before = collector.mark()
    buckets = {
        slot: {"attempts": 0, "successes": 0, "failedSamples": 0, "valueFalse": 0}
        for slot in Q009_DEVICE_SLOTS
    }
    for line_number, record in records:
        if record["gate"] != "Q0-09":
            collector.add("GATE_MISMATCH",
                          f"{Q009_FILE} line {line_number} has gate {record['gate']} instead of Q0-09",
                          {"file": Q009_FILE, "line": line_number, "gate": record["gate"],
                           "expectedGate": "Q0-09"})
            continue
        if record["success"] is not True:
            collector.add("FAILED_SAMPLES",
                          f"Q0-09 line {line_number} records a failed sample",
                          {"gate": "Q0-09", "file": Q009_FILE, "line": line_number,
                           "runId": record["runId"], "caseId": record["caseId"],
                           "deviceSlot": record["deviceSlot"], "errorCode": record["errorCode"]})
        if (record["metric"] != Q009_METRIC
                or record["metricType"] != "boolean"
                or record["unit"] != "boolean"):
            collector.add("UNEXPECTED_METRIC",
                          f"Q0-09 line {line_number} must be a boolean {Q009_METRIC} record",
                          {"gate": "Q0-09", "file": Q009_FILE, "line": line_number,
                           "metric": record["metric"], "metricType": record["metricType"],
                           "unit": record["unit"]})
            continue
        slot = record["deviceSlot"]
        if slot not in Q009_DEVICE_SLOTS:
            collector.add("UNEXPECTED_DEVICE_SLOT",
                          f"Q0-09 line {line_number} deviceSlot {slot} is not D1 or D2",
                          {"gate": "Q0-09", "file": Q009_FILE, "line": line_number,
                           "deviceSlot": slot})
            continue
        bucket = buckets[slot]
        bucket["attempts"] += 1
        if record["success"] is True and record["value"] is True:
            bucket["successes"] += 1
        elif record["value"] is False:
            bucket["valueFalse"] += 1
        if record["success"] is not True:
            bucket["failedSamples"] += 1

    for slot in Q009_DEVICE_SLOTS:
        bucket = buckets[slot]
        if bucket["attempts"] == 0:
            collector.add("MISSING_DEVICE_SLOT",
                          f"Q0-09 has no {Q009_METRIC} samples for {slot}",
                          {"gate": "Q0-09", "deviceSlot": slot})
            continue
        if bucket["attempts"] < Q009_MIN_ATTEMPTS or bucket["successes"] < Q009_MIN_SUCCESSES:
            collector.add("INSUFFICIENT_STABILITY_SAMPLES",
                          f"Q0-09 {slot} needs at least {Q009_MIN_ATTEMPTS} attempts and "
                          f"{Q009_MIN_SUCCESSES} successful cold-start renders",
                          {"gate": "Q0-09", "deviceSlot": slot,
                           "attempts": bucket["attempts"], "successes": bucket["successes"],
                           "requiredAttempts": Q009_MIN_ATTEMPTS,
                           "requiredSuccesses": Q009_MIN_SUCCESSES})

    counts["q009"] = {"devices": buckets}
    return not had_errors and collector.mark() == before


# --------------------------------------------------------------------------- Q0-08


def _check_q008(records: list[tuple[int, dict]], had_errors: bool,
                collector: IssueCollector, counts: dict) -> bool:
    before = collector.mark()
    participants: dict[str, dict[str, list[tuple[int, dict]]]] = defaultdict(lambda: defaultdict(list))
    for line_number, record in records:
        if record["gate"] != "Q0-08":
            collector.add("GATE_MISMATCH",
                          f"{Q008_FILE} line {line_number} has gate {record['gate']} instead of Q0-08",
                          {"file": Q008_FILE, "line": line_number, "gate": record["gate"],
                           "expectedGate": "Q0-08"})
            continue
        if record["success"] is not True:
            collector.add("FAILED_SAMPLES",
                          f"Q0-08 line {line_number} records a failed sample",
                          {"gate": "Q0-08", "file": Q008_FILE, "line": line_number,
                           "runId": record["runId"], "caseId": record["caseId"],
                           "participantIdHash": record["participantIdHash"],
                           "metric": record["metric"], "errorCode": record["errorCode"]})
        if record["deviceSlot"] != "NA":
            collector.add("UNEXPECTED_DEVICE_SLOT",
                          f"Q0-08 line {line_number} deviceSlot must be NA",
                          {"gate": "Q0-08", "file": Q008_FILE, "line": line_number,
                           "deviceSlot": record["deviceSlot"]})
        if record["metric"] not in TRIAL_KNOWN_METRICS:
            collector.add("UNEXPECTED_METRIC",
                          f"Q0-08 line {line_number} has unknown trial metric {record['metric']}",
                          {"gate": "Q0-08", "file": Q008_FILE, "line": line_number,
                           "metric": record["metric"]})
            continue
        participants[record["participantIdHash"]][record["metric"]].append((line_number, record))

    complete = 0
    for participant in sorted(participants):
        participant_before = collector.mark()
        metrics = participants[participant]

        for metric in TRIAL_TASK_METRICS:
            entries = metrics.get(metric, [])
            if not entries:
                collector.add("INCOMPLETE_TRIAL",
                              f"Q0-08 participant {participant} is missing {metric}",
                              {"participantIdHash": participant, "metric": metric,
                               "reason": "MISSING"})
                continue
            wrong_type = any(record["metricType"] != "boolean" or record["unit"] != "boolean"
                             for _, record in entries)
            value_false = any(record["value"] is False for _, record in entries)
            not_success = any(record["success"] is not True for _, record in entries)
            if wrong_type:
                reason = "METRIC_TYPE_MISMATCH"
            elif value_false:
                reason = "VALUE_FALSE"
            elif not_success:
                reason = "NOT_SUCCESS"
            else:
                reason = None
            if reason:
                lines = [line for line, _ in entries]
                collector.add("INCOMPLETE_TRIAL",
                              f"Q0-08 participant {participant} has an incomplete {metric} task ({reason})",
                              {"participantIdHash": participant, "metric": metric,
                               "reason": reason, "lines": lines})

        rating_entries = metrics.get(TRIAL_RATING_METRIC, [])
        if not rating_entries:
            collector.add("INCOMPLETE_TRIAL",
                          f"Q0-08 participant {participant} is missing {TRIAL_RATING_METRIC}",
                          {"participantIdHash": participant, "metric": TRIAL_RATING_METRIC,
                           "reason": "MISSING"})
        else:
            wrong_type = any(record["metricType"] != "number" or record["unit"] != "score"
                             for _, record in rating_entries)
            bad_value = any(
                not (isinstance(record["value"], (int, float))
                     and not isinstance(record["value"], bool)
                     and TRIAL_RATING_MIN <= record["value"] <= TRIAL_RATING_MAX)
                for _, record in rating_entries
            )
            not_success = any(record["success"] is not True for _, record in rating_entries)
            if wrong_type:
                reason = "METRIC_TYPE_MISMATCH"
            elif bad_value:
                reason = "OUT_OF_RANGE"
            elif not_success:
                reason = "NOT_SUCCESS"
            else:
                reason = None
            if reason:
                lines = [line for line, _ in rating_entries]
                collector.add("INCOMPLETE_TRIAL",
                              f"Q0-08 participant {participant} has an invalid {TRIAL_RATING_METRIC} ({reason})",
                              {"participantIdHash": participant, "metric": TRIAL_RATING_METRIC,
                               "reason": reason, "lines": lines})

        if collector.mark() == participant_before:
            complete += 1

    if len(participants) < TRIAL_MIN_PARTICIPANTS:
        collector.add("INSUFFICIENT_TRIAL_PARTICIPANTS",
                      f"Q0-08 needs at least {TRIAL_MIN_PARTICIPANTS} distinct trial participants",
                      {"gate": "Q0-08", "participants": len(participants),
                       "required": TRIAL_MIN_PARTICIPANTS})

    counts["q008"] = {
        "participants": len(participants),
        "completeParticipants": complete,
        "records": len(records),
    }
    return not had_errors and collector.mark() == before


# --------------------------------------------------------------------------- driver


def evaluate_evidence_dir(evidence_dir) -> dict:
    root = Path(evidence_dir)
    if not root.exists():
        raise CliError("EVIDENCE_DIR_NOT_FOUND", f"evidence directory does not exist: {root}")
    if not root.is_dir():
        raise CliError("INVALID_EVIDENCE_DIR", f"evidence path is not a directory: {root}")

    validator = _load_validator()
    collector = IssueCollector()
    manifest = _load_manifest(root, collector)
    loaded = _check_manifest_files(root, manifest, collector)
    gate_raws, junit_raws, required_junit_ok = _collect_evidence(root, manifest, loaded, collector)

    junit_passed, junit_totals = _check_junit(junit_raws, required_junit_ok, collector)

    gate_records: dict[str, list[tuple[int, dict]]] = {}
    parse_errors: dict[str, bool] = {}
    for rel in (Q008_FILE, Q009_FILE):
        raw = gate_raws.get(rel)
        if raw is None:
            continue
        records, had_errors = _load_gate_records(raw, rel, validator, collector)
        gate_records[rel] = records
        parse_errors[rel] = had_errors

    context_passed = _check_context_binding(gate_records, manifest, collector)

    manifest_files = manifest.get("files") if isinstance(manifest, dict) else None
    counts = {
        "manifestFiles": len(manifest_files) if isinstance(manifest_files, dict) else 0,
        "junit": junit_totals,
        "q008": None,
        "q009": None,
    }
    q008_passed = False
    q009_passed = False
    if Q008_FILE in gate_records:
        q008_passed = _check_q008(gate_records[Q008_FILE], parse_errors[Q008_FILE],
                                  collector, counts)
    if Q009_FILE in gate_records:
        q009_passed = _check_q009(gate_records[Q009_FILE], parse_errors[Q009_FILE],
                                  collector, counts)

    checks = {
        "manifest": manifest is not None and not collector.has("INVALID_MANIFEST"),
        "checksums": manifest is not None and not collector.has("CHECKSUM_MISMATCH"),
        "requiredEvidence": required_junit_ok
        and not collector.has("MISSING_EVIDENCE"),
        "junit": junit_passed,
        "contextHashes": context_passed,
        "q008Trials": q008_passed,
        "q009Stability": q009_passed,
    }

    valid = not collector.issues and all(checks.values())
    return {
        "schemaVersion": "1.0.0",
        "status": "VERIFIED" if valid else "INVALID",
        "verdict": "BETA_GO" if valid else "BETA_NO_GO",
        "issues": collector.issues,
        "checks": checks,
        "counts": counts,
        "thresholds": THRESHOLDS,
        "evidenceDir": str(root),
        "manifestContextSha256": (
            {field: manifest.get(field) for field in CONTEXT_HASHES}
            if isinstance(manifest, dict) else {}
        ),
        "generatedAtUtc": _utc_now(),
    }


def _write_summary_atomic(path: Path, text: str):
    parent = path.parent if str(path.parent) else Path(".")
    parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=f".{path.name}.", suffix=".tmp", dir=str(parent))
    tmp_path = Path(tmp_name)
    try:
        with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as handle:
            handle.write(text)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp_path, path)
    except BaseException:
        try:
            tmp_path.unlink()
        except OSError:
            pass
        raise


def _emit_error(code: str, message: str):
    payload = {"code": code, "message": message}
    print(json.dumps(payload, ensure_ascii=False, sort_keys=True), file=sys.stderr)


def main(argv=None) -> int:
    parser = _StrictArgumentParser(
        description="Verify Xianying Beta release gate (Q0-08 / Q0-09 evidence)"
    )
    parser.add_argument("evidence_dir", nargs="?", default=Path(DEFAULT_EVIDENCE_DIR), type=Path)
    parser.add_argument("--summary-out", type=Path, default=None,
                        help="write beta-summary.json atomically only when evidence is verified")
    try:
        try:
            args = parser.parse_args(argv)
        except CliError as error:
            _emit_error(error.code, str(error))
            return 2
        except SystemExit as error:
            return 0 if error.code == 0 else 2

        try:
            result = evaluate_evidence_dir(args.evidence_dir)
        except CliError as error:
            _emit_error(error.code, str(error))
            return 2
        except (OSError, UnicodeError, ValueError, TypeError, KeyError,
                json.JSONDecodeError) as error:
            _emit_error("VERIFY_ERROR", f"{type(error).__name__}: {error}")
            return 2
        except Exception as error:  # defensive: never print a traceback
            _emit_error("VERIFY_ERROR", f"{type(error).__name__}: {error}")
            return 2

        text = json.dumps(result, ensure_ascii=False, indent=2) + "\n"
        if result["status"] == "VERIFIED" and args.summary_out is not None:
            try:
                _write_summary_atomic(args.summary_out, text)
            except OSError as error:
                _emit_error("SUMMARY_WRITE_FAILED", str(error))
                return 2

        sys.stdout.write(text)
        return 0 if result["status"] == "VERIFIED" else 1
    except SystemExit:
        raise
    except KeyboardInterrupt:
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
