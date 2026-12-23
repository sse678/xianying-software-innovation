import argparse
import hashlib
import json
import math
import sys
from datetime import datetime
from pathlib import Path

from jsonschema import Draft202012Validator


SCHEMA_PATH = Path(__file__).resolve().parents[2] / "models" / "model-manifest.schema.json"

EXIT_DECISIONS = {
    0: "APPROVED_RESEARCH_BETA",
    2: "CLI_USAGE",
    10: "ASSET_MISSING",
    20: "LICENSE_BLOCKED",
    30: "MANIFEST_INVALID",
    40: "REQUIRED_FILE_MISSING",
    50: "INTEGRITY_MISMATCH",
    60: "INTERNAL_ERROR",
}

EXIT_PRIORITY = (2, 30, 10, 40, 20, 50, 0)

ISSUE_PRIORITY = {
    "ASSET_MISSING": 10,
    "LICENSE_BLOCKED": 20,
    "MANIFEST_INVALID": 30,
    "REQUIRED_FILE_MISSING": 40,
    "INTEGRITY_MISMATCH": 50,
}

REQUIRED_FILE_PATHS = {
    "CODE_LICENSE": "licenses/MobileCLIP-Code-MIT.txt",
    "MODEL_LICENSE": "licenses/Apple-ML-Research-Model-License.txt",
    "SOURCE_NOTICE": "notices/MobileCLIP-Source-Notice.txt",
    "DERIVATIVE_NOTICE": "notices/MobileCLIP-ONNX-Derivative-Notice.txt",
}

REQUIRED_RIGHTS = {
    "USE",
    "COPY",
    "MODIFY",
    "DISTRIBUTE_MODEL_DERIVATIVE",
}

REQUIRED_CONDITIONS = {
    "INCLUDE_CODE_LICENSE",
    "INCLUDE_MODEL_LICENSE",
    "ATTRIBUTION",
    "IDENTIFY_DERIVATIVE",
}


def _sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _sha256_file(path: Path):
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        while True:
            chunk = handle.read(1024 * 1024)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def _reject_constant(token: str):
    raise ValueError(f"non-finite value: {token}")


def _issue(code: str, subject: str, message: str) -> dict:
    return {"code": code, "subject": subject, "message": message}


def _is_valid_utc(value: str) -> bool:
    try:
        datetime.fromisoformat(value.replace("Z", "+00:00"))
        return value.endswith("Z")
    except (OverflowError, ValueError):
        return False


def _result(exit_code: int, issues: list[dict], manifest_hash) -> dict:
    ordered = sorted(
        issues,
        key=lambda item: (
            ISSUE_PRIORITY.get(item["code"], 60),
            item["code"],
            item["subject"],
        ),
    )
    return {
        "decision": EXIT_DECISIONS[exit_code],
        "exitCode": exit_code,
        "issues": ordered,
        "manifestSha256": manifest_hash,
    }


def _validate_schema(manifest: dict) -> bool:
    schema = json.loads(SCHEMA_PATH.read_text(encoding="utf-8"))
    validator = Draft202012Validator(schema)
    return next(validator.iter_errors(manifest), None) is None


def _check_license_review(review: dict) -> list[dict]:
    issues = []
    if review.get("conclusion") != "APPROVED_RESEARCH_BETA":
        issues.append(
            _issue(
                "LICENSE_BLOCKED",
                "licenseReview.conclusion",
                "manual review did not approve research Beta distribution",
            )
        )
        return issues

    required_text = ("reviewId", "reviewedAtUtc", "licenseUrl", "licenseRevision")
    for field in required_text:
        value = review.get(field)
        if not isinstance(value, str) or not value.strip():
            issues.append(
                _issue(
                    "LICENSE_BLOCKED",
                    f"licenseReview.{field}",
                    "required manual review evidence is missing",
                )
            )

    reviewed_at = review.get("reviewedAtUtc")
    if isinstance(reviewed_at, str) and reviewed_at and not _is_valid_utc(reviewed_at):
        issues.append(
            _issue(
                "LICENSE_BLOCKED",
                "licenseReview.reviewedAtUtc",
                "review timestamp is not a valid UTC date",
            )
        )

    if set(review.get("rightsObserved", [])) != REQUIRED_RIGHTS:
        issues.append(
            _issue(
                "LICENSE_BLOCKED",
                "licenseReview.rightsObserved",
                "not all required rights were explicitly recorded",
            )
        )
    if set(review.get("conditions", [])) != REQUIRED_CONDITIONS:
        issues.append(
            _issue(
                "LICENSE_BLOCKED",
                "licenseReview.conditions",
                "not all required licence conditions were explicitly recorded",
            )
        )
    return issues


def check_manifest(root: Path, manifest_path: Path, model_path: Path) -> dict:
    try:
        root = root.resolve()
        manifest_raw = manifest_path.read_bytes()
    except OSError:
        return _result(
            30,
            [_issue("MANIFEST_INVALID", "manifest", "manifest could not be read")],
            None,
        )

    manifest_hash = _sha256_bytes(manifest_raw)
    try:
        manifest = json.loads(
            manifest_raw.decode("utf-8"),
            parse_constant=_reject_constant,
        )
    except (UnicodeError, ValueError, json.JSONDecodeError):
        return _result(
            30,
            [_issue("MANIFEST_INVALID", "manifest", "manifest is not valid UTF-8 JSON")],
            manifest_hash,
        )

    if not isinstance(manifest, dict) or not _validate_schema(manifest):
        return _result(
            30,
            [_issue("MANIFEST_INVALID", "manifest", "manifest does not match schema")],
            manifest_hash,
        )

    issues = []

    if model_path.name != manifest["fileName"]:
        issues.append(
            _issue(
                "MANIFEST_INVALID",
                "fileName",
                "manifest fileName does not match supplied model asset",
            )
        )
    try:
        is_model_file = model_path.is_file()
    except OSError:
        is_model_file = False
    if not is_model_file:
        issues.append(
            _issue("ASSET_MISSING", "model", "model asset is missing or unreadable")
        )
        model_exists = False
    else:
        model_exists = True

    required_entries = {}
    role_path_issue = False
    for entry in manifest["requiredFiles"]:
        role = entry["role"]
        if role in required_entries:
            role_path_issue = True
            issues.append(
                _issue(
                    "REQUIRED_FILE_MISSING",
                    f"requiredFiles.{role}",
                    "duplicate required-file role",
                )
            )
            continue
        required_entries[role] = entry
        if REQUIRED_FILE_PATHS[role] != entry["path"]:
            role_path_issue = True
            issues.append(
                _issue(
                    "REQUIRED_FILE_MISSING",
                    f"requiredFiles.{role}",
                    "required-file role does not match its canonical path",
                )
            )

    for role, expected_path in REQUIRED_FILE_PATHS.items():
        entry = required_entries.get(role)
        if entry is None:
            role_path_issue = True
            issues.append(
                _issue(
                    "REQUIRED_FILE_MISSING",
                    f"requiredFiles.{role}",
                    "required-file declaration is missing",
                )
            )
            continue
        candidate = root / expected_path
        try:
            resolved = candidate.resolve()
            inside_root = resolved.is_relative_to(root)
        except OSError:
            inside_root = False
            resolved = candidate
        if not inside_root:
            issues.append(
                _issue(
                    "MANIFEST_INVALID",
                    f"requiredFiles.{role}",
                    "required-file path escapes repository root",
                )
            )
            continue
        if not resolved.is_file():
            issues.append(
                _issue(
                    "REQUIRED_FILE_MISSING",
                    f"requiredFiles.{role}",
                    "required notice or licence file is missing",
                )
            )
            continue
        try:
            size = resolved.stat().st_size
            actual_hash = _sha256_file(resolved)
        except OSError:
            issues.append(
                _issue(
                    "REQUIRED_FILE_MISSING",
                    f"requiredFiles.{role}",
                    "required notice or licence file is unreadable",
                )
            )
            continue
        if size == 0:
            issues.append(
                _issue(
                    "REQUIRED_FILE_MISSING",
                    f"requiredFiles.{role}",
                    "required notice or licence file is empty",
                )
            )
            continue
        if (
            not role_path_issue
            and entry["path"] == expected_path
            and (size != entry["fileSize"] or actual_hash != entry["sha256"])
        ):
            issues.append(
                _issue(
                    "INTEGRITY_MISMATCH",
                    f"requiredFiles.{role}",
                    "required file size or SHA-256 differs from manifest",
                )
            )

    issues.extend(_check_license_review(manifest["licenseReview"]))

    if model_exists:
        try:
            model_size = model_path.stat().st_size
            model_hash = _sha256_file(model_path)
            if model_size != manifest["fileSize"] or model_hash != manifest["sha256"]:
                issues.append(
                    _issue(
                        "INTEGRITY_MISMATCH",
                        "model",
                        "model size or SHA-256 differs from manifest",
                    )
                )
        except OSError:
            issues.append(
                _issue("ASSET_MISSING", "model", "model asset became unreadable")
            )

    codes = {issue["code"] for issue in issues}
    if not codes:
        return _result(0, [], manifest_hash)
    for code in EXIT_PRIORITY:
        if code in (2, 30, 10, 40, 20, 50) and EXIT_DECISIONS[code] in codes:
            return _result(code, issues, manifest_hash)
    return _result(60, issues, manifest_hash)


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Check Xianying G0 model manifest")
    parser.add_argument("--root", required=True, type=Path)
    parser.add_argument("manifest", type=Path)
    parser.add_argument("model", type=Path)
    try:
        args = parser.parse_args(argv)
    except SystemExit as error:
        return 2 if error.code != 0 else 0
    try:
        result = check_manifest(args.root, args.manifest, args.model)
    except Exception:
        result = _result(
            60,
            [_issue("INTERNAL_ERROR", "checker", "unexpected checker failure")],
            None,
        )
    print(json.dumps(result, ensure_ascii=False, indent=2, sort_keys=False))
    return result["exitCode"]


if __name__ == "__main__":
    raise SystemExit(main())
