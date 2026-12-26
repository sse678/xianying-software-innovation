import argparse
import hashlib
import json
import re
import sys
from pathlib import Path


SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
ANON_ID_RE = re.compile(r"^[A-Za-z0-9._-]{1,64}$")

DEVICE_TOP_FIELDS = {
    "schemaVersion",
    "modelAssetSha256",
    "fixtureManifestSha256",
    "devices",
}
DEVICE_FIELDS = {
    "slot",
    "status",
    "model",
    "soc",
    "ramGb",
    "androidRelease",
    "sdk",
    "buildFingerprintSha256",
    "refreshRateHz",
    "installationIdHash",
}
CORPUS_TOP_FIELDS = {
    "schemaVersion",
    "corpusId",
    "status",
    "modelAssetSha256",
    "fixtureManifestSha256",
    "corpusSha256",
    "assets",
}
ASSET_FIELDS = {
    "assetId",
    "kind",
    "sha256",
    "width",
    "height",
    "durationMs",
    "dateAvailable",
    "locationAvailable",
    "authorizationId",
}


def _issue(code: str, subject: str, message: str) -> dict:
    return {"code": code, "subject": subject, "message": message}


def _is_hash(value) -> bool:
    return isinstance(value, str) and SHA256_RE.fullmatch(value) is not None


def _looks_private(value: str) -> bool:
    lowered = value.lower()
    if "\\" in value or value.startswith("/") or re.match(r"^[a-z]:", lowered):
        return True
    return any(
        lowered.endswith(extension)
        for extension in (
            ".jpg",
            ".jpeg",
            ".png",
            ".heic",
            ".mp4",
            ".mov",
            ".mkv",
        )
    )


def validate_input_manifests(
    device_data: dict,
    corpus_data: dict,
    fixture_manifest_path: Path,
) -> dict:
    issues = []
    try:
        fixture_sha = hashlib.sha256(Path(fixture_manifest_path).read_bytes()).hexdigest()
    except OSError:
        fixture_sha = None
        issues.append(
            _issue("FIXTURE_MANIFEST_MISSING", "fixture", "fixture manifest is unreadable")
        )

    if not isinstance(device_data, dict):
        issues.append(_issue("MANIFEST_INVALID", "device", "device manifest is not an object"))
        device_data = {}
    if not isinstance(corpus_data, dict):
        issues.append(_issue("MANIFEST_INVALID", "corpus", "corpus manifest is not an object"))
        corpus_data = {}

    if set(device_data) - DEVICE_TOP_FIELDS:
        issues.append(
            _issue("PRIVATE_OR_UNKNOWN_FIELD", "device", "unknown device manifest field")
        )
    if set(corpus_data) - CORPUS_TOP_FIELDS:
        issues.append(
            _issue("PRIVATE_OR_UNKNOWN_FIELD", "corpus", "unknown corpus manifest field")
        )

    for label, data in (("device", device_data), ("corpus", corpus_data)):
        if data.get("schemaVersion") != "1.0.0":
            issues.append(_issue("SCHEMA_VERSION_INVALID", label, "schemaVersion must be 1.0.0"))

    device_model_sha = device_data.get("modelAssetSha256")
    corpus_model_sha = corpus_data.get("modelAssetSha256")
    if not _is_hash(device_model_sha) or not _is_hash(corpus_model_sha):
        issues.append(
            _issue("HASH_MISSING_OR_INVALID", "modelAssetSha256", "model hash is missing or invalid")
        )
    if not _is_hash(device_data.get("fixtureManifestSha256")) or not _is_hash(
        corpus_data.get("fixtureManifestSha256")
    ):
        issues.append(
            _issue(
                "HASH_MISSING_OR_INVALID",
                "fixtureManifestSha256",
                "fixture manifest hash is missing or invalid",
            )
        )
    if (
        fixture_sha is not None
        and (
            device_data.get("fixtureManifestSha256") != fixture_sha
            or corpus_data.get("fixtureManifestSha256") != fixture_sha
        )
    ):
        issues.append(
            _issue(
                "CROSS_MANIFEST_MISMATCH",
                "fixtureManifestSha256",
                "fixture manifest hash does not match checked-in fixture",
            )
        )
    if device_model_sha != corpus_model_sha:
        issues.append(
            _issue(
                "CROSS_MANIFEST_MISMATCH",
                "modelAssetSha256",
                "device and corpus manifests reference different model assets",
            )
        )

    devices = device_data.get("devices")
    slots = []
    if not isinstance(devices, list):
        devices = []
        issues.append(_issue("DEVICE_SLOT_INVALID", "devices", "devices must be a list"))
    for index, device in enumerate(devices):
        subject = f"devices[{index}]"
        if not isinstance(device, dict):
            issues.append(_issue("MANIFEST_INVALID", subject, "device record is not an object"))
            continue
        if set(device) - DEVICE_FIELDS:
            issues.append(
                _issue("PRIVATE_OR_UNKNOWN_FIELD", subject, "unknown or private device field")
            )
        slot = device.get("slot")
        slots.append(slot)
        if device.get("status") != "REGISTERED":
            issues.append(_issue("DEVICE_NOT_REGISTERED", subject, "device is not registered"))
        for field in ("buildFingerprintSha256", "installationIdHash"):
            if not _is_hash(device.get(field)):
                issues.append(
                    _issue("HASH_MISSING_OR_INVALID", subject, f"{field} is missing or invalid")
                )
        for field in ("model", "soc", "androidRelease"):
            value = device.get(field)
            if not isinstance(value, str) or not value.strip() or _looks_private(value):
                issues.append(
                    _issue(
                        "PRIVATE_PATH_OR_FILENAME",
                        subject,
                        f"{field} is empty, private-looking or invalid",
                    )
                )
        sdk = device.get("sdk")
        ram = device.get("ramGb")
        if slot == "D1" and (sdk != 29 or not isinstance(ram, (int, float)) or not 4 <= ram <= 6):
            issues.append(_issue("DEVICE_CLASS_INVALID", subject, "D1 must be API29 with 4-6GB"))
        if slot == "D2" and (sdk != 34 or not isinstance(ram, (int, float)) or not 6 <= ram <= 8):
            issues.append(_issue("DEVICE_CLASS_INVALID", subject, "D2 must be API34 with 6-8GB"))

    if len(slots) != 2 or set(slots) != {"D1", "D2"}:
        issues.append(
            _issue("DEVICE_SLOT_INVALID", "devices", "exactly one D1 and one D2 are required")
        )

    if corpus_data.get("corpusId") != "C1" or corpus_data.get("status") != "REGISTERED":
        issues.append(
            _issue("CORPUS_NOT_REGISTERED", "corpus", "corpus must be registered C1")
        )

    assets = corpus_data.get("assets")
    if not isinstance(assets, list):
        assets = []
        issues.append(_issue("MANIFEST_INVALID", "assets", "assets must be a list"))

    photo_count = 0
    video_count = 0
    asset_ids = set()
    normalized_assets = []
    for index, asset in enumerate(assets):
        subject = f"assets[{index}]"
        if not isinstance(asset, dict):
            issues.append(_issue("MANIFEST_INVALID", subject, "asset record is not an object"))
            continue
        if set(asset) != ASSET_FIELDS:
            issues.append(
                _issue(
                    "PRIVATE_OR_UNKNOWN_FIELD",
                    subject,
                    "unknown, missing or private asset field",
                )
            )
            continue
        asset_id = asset["assetId"]
        if not isinstance(asset_id, str) or not ANON_ID_RE.fullmatch(asset_id):
            issues.append(
                _issue(
                    "PRIVATE_PATH_OR_FILENAME",
                    subject,
                    "assetId must be an anonymous identifier",
                )
            )
        elif asset_id in asset_ids:
            issues.append(_issue("ASSET_ID_DUPLICATE", subject, "assetId is duplicated"))
        else:
            asset_ids.add(asset_id)
        kind = asset["kind"]
        if kind == "PHOTO":
            photo_count += 1
            if asset["durationMs"] is not None:
                issues.append(
                    _issue("ASSET_SPEC_INVALID", subject, "photo durationMs must be null")
                )
        elif kind == "VIDEO":
            video_count += 1
            if not isinstance(asset["durationMs"], int) or asset["durationMs"] <= 0:
                issues.append(
                    _issue("ASSET_SPEC_INVALID", subject, "video durationMs must be positive")
                )
        else:
            issues.append(_issue("ASSET_SPEC_INVALID", subject, "kind must be PHOTO or VIDEO"))
        if not _is_hash(asset["sha256"]):
            issues.append(
                _issue("HASH_MISSING_OR_INVALID", subject, "asset sha256 is invalid")
            )
        if not isinstance(asset["width"], int) or not isinstance(asset["height"], int):
            issues.append(_issue("ASSET_SPEC_INVALID", subject, "dimensions must be integers"))
        if not isinstance(asset["dateAvailable"], bool) or not isinstance(
            asset["locationAvailable"], bool
        ):
            issues.append(_issue("ASSET_SPEC_INVALID", subject, "availability must be boolean"))
        auth = asset["authorizationId"]
        if not isinstance(auth, str) or not ANON_ID_RE.fullmatch(auth):
            issues.append(
                _issue("ASSET_SPEC_INVALID", subject, "authorizationId is invalid")
            )
        normalized_assets.append(asset)

    counts = {"photos": photo_count, "videos": video_count, "total": len(assets)}
    if counts != {"photos": 500, "videos": 20, "total": 520}:
        issues.append(
            _issue("CORPUS_COUNTS_INVALID", "assets", "C1 must contain 500 photos and 20 videos")
        )

    canonical = json.dumps(
        normalized_assets,
        ensure_ascii=False,
        sort_keys=True,
        separators=(",", ":"),
    ).encode("utf-8")
    expected_corpus_hash = hashlib.sha256(canonical).hexdigest()
    if corpus_data.get("corpusSha256") != expected_corpus_hash:
        issues.append(
            _issue("CORPUS_HASH_MISMATCH", "corpusSha256", "corpus hash does not match assets")
        )

    return {
        "valid": not issues,
        "issues": issues,
        "counts": counts,
        "fixtureManifestSha256": fixture_sha,
    }


_READ_FAILED = object()


def _read_json_input(path: Path, label: str):
    try:
        return json.loads(Path(path).read_text(encoding="utf-8"))
    except (OSError, UnicodeError, json.JSONDecodeError) as error:
        print(
            json.dumps(
                {"code": "CLI_ERROR", "message": f"unable to read {label}: {error}"},
                ensure_ascii=False,
                sort_keys=True,
            ),
            file=sys.stderr,
        )
        return _READ_FAILED


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(
        description="Validate Xianying G0 device, corpus and fixture input manifests"
    )
    parser.add_argument("device_manifest", type=Path)
    parser.add_argument("corpus_manifest", type=Path)
    parser.add_argument("fixture_manifest", type=Path)
    try:
        args = parser.parse_args(argv)
    except SystemExit as error:
        return 2 if error.code != 0 else 0

    device_data = _read_json_input(args.device_manifest, "device manifest")
    if device_data is _READ_FAILED:
        return 2
    corpus_data = _read_json_input(args.corpus_manifest, "corpus manifest")
    if corpus_data is _READ_FAILED:
        return 2
    try:
        args.fixture_manifest.read_bytes()
    except OSError as error:
        print(
            json.dumps(
                {"code": "CLI_ERROR", "message": f"unable to read fixture manifest: {error}"},
                ensure_ascii=False,
                sort_keys=True,
            ),
            file=sys.stderr,
        )
        return 2

    result = validate_input_manifests(device_data, corpus_data, args.fixture_manifest)
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0 if result["valid"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
