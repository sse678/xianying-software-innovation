#!/usr/bin/env python3
"""Verify runtime component and model license traceability (Q0-05 / Q0-10).

Checks:
1. `licenses/component-inventory.json` structure and pinned SHA-256 of every license text.
2. License texts contain their canonical markers (Apache-2.0 / MIT).
3. Every resolved coordinate in the runtime classpath snapshot (`group:artifact:version`)
   is covered by an inventory component entry with matching version and licenseFile.
4. No stale component entry claims a component absent from the snapshot.
5. Model license/notice files exist and are non-empty.
6. With `--apk <path>`: APK ZIP contains the 4 model legal files under `assets/mobileclip/`
   and the component license texts under `assets/mobileclip/licenses/`.

Exit codes: 0 = OK, 1 = verification violations (JSON on stdout), 2 = usage/IO error.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
import zipfile
from pathlib import Path

LICENSE_MARKERS = {
    "Apache-2.0": ["Apache License", "Version 2.0", "END OF TERMS AND CONDITIONS"],
    "MIT": ["MIT License", "Permission is hereby granted", 'THE SOFTWARE IS PROVIDED "AS IS"'],
}

MODEL_APK_PATHS = {
    "licenses/MobileCLIP-Code-MIT.txt": "assets/mobileclip/licenses/MobileCLIP-Code-MIT.txt",
    "licenses/Apple-ML-Research-Model-License.txt": "assets/mobileclip/licenses/Apple-ML-Research-Model-License.txt",
    "notices/MobileCLIP-Source-Notice.txt": "assets/mobileclip/notices/MobileCLIP-Source-Notice.txt",
    "notices/MobileCLIP-ONNX-Derivative-Notice.txt": "assets/mobileclip/notices/MobileCLIP-ONNX-Derivative-Notice.txt",
}


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def load_coordinates(snapshot_path: Path) -> list[str]:
    coords: list[str] = []
    for raw in snapshot_path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        coords.append(line)
    return coords


def verify(repo_root: Path, inventory_path: Path, snapshot_path: Path, apk_path: Path | None) -> dict:
    issues: list[dict] = []

    def add(code: str, message: str, **details) -> None:
        issues.append({"code": code, "message": message, "details": details})

    try:
        inventory = json.loads(inventory_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        return {"status": "ERROR", "issues": [{"code": "INVENTORY_UNREADABLE", "message": str(exc), "details": {}}]}
    if not isinstance(inventory, dict):
        return {"status": "ERROR", "issues": [{"code": "INVENTORY_INVALID", "message": "inventory must be object", "details": {}}]}

    license_texts = inventory.get("licenseTexts", {})
    components = inventory.get("components", {})
    if not isinstance(license_texts, dict) or not isinstance(components, dict):
        return {"status": "ERROR", "issues": [{"code": "INVENTORY_INVALID", "message": "licenseTexts/components must be objects", "details": {}}]}

    for lic_key, meta in license_texts.items():
        if not isinstance(meta, dict) or "path" not in meta or "sha256" not in meta:
            add("INVENTORY_INVALID", f"invalid licenseTexts entry {lic_key}")
            continue
        target = (repo_root / meta["path"]).resolve()
        if not target.is_file():
            add("LICENSE_FILE_MISSING", f"missing license text {meta['path']}", path=meta["path"])
            continue
        content = target.read_bytes()
        if sha256_bytes(content) != meta["sha256"]:
            add("LICENSE_HASH_MISMATCH", f"license text sha256 mismatch: {meta['path']}", path=meta["path"])
        text = content.decode("utf-8", errors="ignore")
        for marker in LICENSE_MARKERS.get(lic_key, []):
            if marker not in text:
                add("LICENSE_TEXT_NONSTANDARD", f"{meta['path']} missing marker: {marker}", path=meta["path"], marker=marker)

    coords: list[str] = []
    try:
        coords = load_coordinates(snapshot_path)
    except OSError as exc:
        add("SNAPSHOT_UNREADABLE", str(exc), path=str(snapshot_path))
    if not coords and snapshot_path.is_file():
        add("SNAPSHOT_EMPTY", "runtime classpath snapshot has no coordinates", path=str(snapshot_path))

    seen_ga: set[str] = set()
    for coord in coords:
        parts = coord.split(":")
        if len(parts) != 3 or not all(parts):
            add("COORDINATE_INVALID", f"invalid coordinate format: {coord}", coordinate=coord)
            continue
        ga, version = f"{parts[0]}:{parts[1]}", parts[2]
        seen_ga.add(ga)
        entry = components.get(ga)
        if not isinstance(entry, dict):
            add("COMPONENT_UNMAPPED", f"runtime component has no license mapping: {ga}", coordinate=coord)
            continue
        if version not in (entry.get("resolvedVersions") or []):
            add("COMPONENT_VERSION_MISMATCH", f"version {version} not recorded for {ga}", coordinate=coord)
        lic_key = entry.get("license")
        if lic_key not in license_texts:
            add("LICENSE_UNKNOWN", f"unknown license key {lic_key} for {ga}", coordinate=coord)
        else:
            expected_file = license_texts[lic_key]["path"]
            if entry.get("licenseFile") != expected_file:
                add("LICENSE_FILE_MISMATCH", f"licenseFile mismatch for {ga}", coordinate=coord, expected=expected_file)

    for ga in sorted(set(components.keys()) - seen_ga):
        add("COMPONENT_NOT_IN_SNAPSHOT", f"component listed in inventory but absent from snapshot: {ga}", component=ga)

    for rel in inventory.get("modelLicensesAndNotices", []):
        target = repo_root / rel
        if not target.is_file() or target.stat().st_size == 0:
            add("MODEL_LICENSE_MISSING", f"missing or empty model license/notice: {rel}", path=rel)

    apk_checked = False
    if apk_path is not None:
        if not apk_path.is_file():
            add("APK_MISSING", f"APK not found: {apk_path}", path=str(apk_path))
        else:
            apk_checked = True
            try:
                with zipfile.ZipFile(apk_path) as zf:
                    names = set(zf.namelist())
                    for rel, apk_entry in MODEL_APK_PATHS.items():
                        if apk_entry not in names:
                            add("APK_LICENSE_MISSING", f"APK missing model legal entry {apk_entry}", apkEntry=apk_entry)
                    for lic_key, meta in license_texts.items():
                        apk_entry = "assets/mobileclip/licenses/" + Path(meta["path"]).name
                        if apk_entry not in names:
                            add("APK_COMPONENT_LICENSE_MISSING", f"APK missing component license entry {apk_entry}", apkEntry=apk_entry)
            except zipfile.BadZipFile as exc:
                add("APK_INVALID", f"invalid APK zip: {exc}", path=str(apk_path))

    unique_issues = []
    seen = set()
    for item in issues:
        key = (item["code"], item["message"])
        if key not in seen:
            seen.add(key)
            unique_issues.append(item)

    return {
        "status": "VERIFIED" if not unique_issues else "INVALID",
        "coordinateCount": len(coords),
        "componentCount": len(components),
        "apkChecked": apk_checked,
        "issues": unique_issues,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Verify Q0-05/Q0-10 runtime and model license traceability")
    parser.add_argument("--repo-root", default=str(Path(__file__).resolve().parents[2]))
    parser.add_argument("--inventory", default="licenses/component-inventory.json")
    parser.add_argument("--snapshot", default="docs/q0/runtime-dependencies.txt")
    parser.add_argument("--apk", default=None, help="Optional APK path to verify bundled legal files")
    parser.add_argument("--summary-out", default=None, help="Write JSON report to this file only when VERIFIED")
    args = parser.parse_args(argv)

    repo_root = Path(args.repo_root)
    inventory_path = Path(args.inventory)
    if not inventory_path.is_absolute():
        inventory_path = repo_root / inventory_path
    snapshot_path = Path(args.snapshot)
    if not snapshot_path.is_absolute():
        snapshot_path = repo_root / snapshot_path
    apk_path = Path(args.apk) if args.apk else None

    report = verify(repo_root, inventory_path, snapshot_path, apk_path)
    if report.get("status") == "ERROR":
        print(json.dumps(report, ensure_ascii=False), file=sys.stderr)
        return 2

    text = json.dumps(report, ensure_ascii=False)
    print(text)
    if report["status"] != "VERIFIED":
        return 1
    if args.summary_out:
        out = Path(args.summary_out)
        try:
            out.parent.mkdir(parents=True, exist_ok=True)
            out.write_text(text + "\n", encoding="utf-8")
        except OSError as exc:
            print(json.dumps({"code": "SUMMARY_WRITE_FAILED", "message": str(exc)}), file=sys.stderr)
            return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
