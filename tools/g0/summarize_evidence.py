import argparse
import hashlib
import json
import math
import sys
from collections import defaultdict
from datetime import datetime, timezone
from pathlib import Path

from jsonschema import Draft202012Validator, FormatChecker


TOOL_VERSION = "1.0.0"
SCHEMA_PATH = Path(__file__).with_name("evidence_schema.json")
GROUP_FIELDS = (
    "gate",
    "deviceSlot",
    "buildSha",
    "appVersion",
    "modelSha",
    "corpusSha",
    "fixtureSha",
    "configSha",
    "metric",
    "metricType",
    "unit",
    "cacheState",
    "thermalState",
)


class EvidenceError(Exception):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code


def _reject_non_finite(token: str):
    raise EvidenceError("INVALID_JSON", f"non-finite number: {token}")


def _parse_utc(value: str) -> datetime:
    try:
        return datetime.fromisoformat(value.replace("Z", "+00:00"))
    except (OverflowError, ValueError) as error:
        raise EvidenceError(
            "SEMANTIC_VALIDATION",
            "timestamp is not a valid UTC calendar date",
        ) from error


def _validate_record(validator: Draft202012Validator, record: dict):
    errors = sorted(
        validator.iter_errors(record),
        key=lambda error: (tuple(str(p) for p in error.absolute_path), error.validator),
    )
    if errors:
        first = errors[0]
        path = ".".join(str(part) for part in first.absolute_path) or "$"
        raise EvidenceError(
            "SCHEMA_VALIDATION",
            f"{path} failed {first.validator}",
        )

    value = record["value"]
    if (
        isinstance(value, (int, float))
        and not isinstance(value, bool)
        and not math.isfinite(float(value))
    ):
        raise EvidenceError(
            "SEMANTIC_VALIDATION",
            "numeric value must be finite",
        )

    started = _parse_utc(record["startedAtUtc"])
    finished = _parse_utc(record["finishedAtUtc"])
    if finished < started:
        raise EvidenceError(
            "SEMANTIC_VALIDATION",
            "finishedAtUtc earlier than startedAtUtc",
        )


def _nearest_rank(sorted_values, percentile: float):
    if not sorted_values:
        return None
    rank = max(1, math.ceil(percentile * len(sorted_values)))
    return sorted_values[rank - 1]


def _stats(metric_type: str, records: list[dict]) -> dict:
    successful = [record for record in records if record["success"]]
    if metric_type in ("latency", "offset"):
        values = sorted(float(record["value"]) for record in successful)
        return {
            "minMs": values[0] if values else None,
            "p50Ms": _nearest_rank(values, 0.50),
            "p95Ms": _nearest_rank(values, 0.95),
            "maxMs": values[-1] if values else None,
        }
    if metric_type in ("rate", "count"):
        values = [float(record["value"]) for record in successful]
        return {
            "min": min(values) if values else None,
            "mean": sum(values) / len(values) if values else None,
            "max": max(values) if values else None,
        }
    values = [bool(record["value"]) for record in successful]
    return {
        "trueCount": sum(1 for value in values if value),
        "falseCount": sum(1 for value in values if not value),
    }


def _summarize(text: str, input_bytes: bytes) -> dict:
    schema = json.loads(SCHEMA_PATH.read_text(encoding="utf-8"))
    validator = Draft202012Validator(schema, format_checker=FormatChecker())
    records = []
    seen_samples = set()

    if not text.strip():
        raise EvidenceError("EMPTY_INPUT", "input contains no records")

    for line_number, raw_line in enumerate(text.splitlines(), start=1):
        if not raw_line.strip():
            raise EvidenceError("INVALID_JSON", f"blank line at {line_number}")
        try:
            record = json.loads(raw_line, parse_constant=_reject_non_finite)
        except EvidenceError:
            raise
        except (json.JSONDecodeError, UnicodeError) as error:
            raise EvidenceError(
                "INVALID_JSON",
                f"invalid JSON at line {line_number}: {error.msg}",
            ) from error
        if not isinstance(record, dict):
            raise EvidenceError(
                "SCHEMA_VALIDATION",
                f"line {line_number} is not an object",
            )
        _validate_record(validator, record)
        identity = (record["runId"], record["metric"], record["sampleIndex"])
        if identity in seen_samples:
            raise EvidenceError(
                "DUPLICATE_SAMPLE",
                f"duplicate sample at line {line_number}",
            )
        seen_samples.add(identity)
        records.append(record)

    grouped = defaultdict(list)
    for record in records:
        key = tuple(record.get(field) for field in GROUP_FIELDS)
        grouped[key].append(record)

    groups = []
    for key_values in sorted(
        grouped,
        key=lambda values: tuple("" if value is None else str(value) for value in values),
    ):
        group_records = grouped[key_values]
        success_count = sum(1 for record in group_records if record["success"])
        key = {
            field: value
            for field, value in zip(GROUP_FIELDS, key_values)
        }
        groups.append(
            {
                "key": key,
                "sampleCount": len(group_records),
                "successCount": success_count,
                "failureCount": len(group_records) - success_count,
                "successRatio": success_count / len(group_records),
                "runIds": sorted({record["runId"] for record in group_records}),
                "stats": _stats(group_records[0]["metricType"], group_records),
            }
        )

    return {
        "schemaVersion": "1.0.0",
        "toolVersion": TOOL_VERSION,
        "inputSha256": hashlib.sha256(input_bytes).hexdigest(),
        "generatedAtUtc": datetime.now(timezone.utc)
        .isoformat(timespec="milliseconds")
        .replace("+00:00", "Z"),
        "recordCount": len(records),
        "invalidCount": 0,
        "groups": groups,
        "errors": [],
    }


def summarize_jsonl(text: str) -> dict:
    return _summarize(text, text.encode("utf-8"))


def summarize_bytes(raw: bytes) -> dict:
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError as error:
        raise EvidenceError("INVALID_UTF8", "input is not valid UTF-8") from error
    return _summarize(text, raw)


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Summarize Xianying G0 JSONL evidence")
    parser.add_argument("input", type=Path)
    try:
        args = parser.parse_args(argv)
    except SystemExit as error:
        return 2 if error.code != 0 else 0

    try:
        raw = args.input.read_bytes()
    except (OSError, UnicodeError) as error:
        print(f"CLI_ERROR: {type(error).__name__}", file=sys.stderr)
        return 2

    try:
        result = summarize_bytes(raw)
    except EvidenceError as error:
        print(
            json.dumps(
                {"code": error.code, "message": str(error)},
                ensure_ascii=False,
                sort_keys=True,
            ),
            file=sys.stderr,
        )
        return 1

    print(json.dumps(result, ensure_ascii=False, indent=2, sort_keys=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
