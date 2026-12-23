import argparse
import hashlib
import json
import shutil
import subprocess
import sys
from pathlib import Path


EXPECTED = {
    "sync_markers.mp4": {
        "duration": 8.0,
        "width": 720,
        "height": 1280,
        "frameRate": "30/1",
        "videoCodec": "h264",
        "audioCodec": "aac",
        "sampleRate": 48000,
        "audioStart": 0.0,
    },
    "normalization_source.mp4": {
        "duration": 3.0,
        "width": 1280,
        "height": 720,
        "frameRate": "25/1",
        "videoCodec": "h264",
        "audioCodec": "aac",
        "sampleRate": 44100,
        "audioStartMinimum": 0.1,
    },
}


def _tool(name: str) -> str:
    executable = shutil.which(name)
    if executable is None:
        raise RuntimeError(f"required tool not found: {name}")
    return executable


def _sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _issue(code: str, message: str) -> dict:
    return {"code": code, "message": message}


def check_fixture(path: Path) -> dict:
    path = Path(path)
    result = {
        "valid": False,
        "file": path.name,
        "fileSize": path.stat().st_size if path.is_file() else None,
        "sha256": _sha256(path) if path.is_file() else None,
        "spec": None,
        "issues": [],
    }
    expected = EXPECTED.get(path.name)
    if expected is None:
        result["issues"].append(_issue("UNKNOWN_FIXTURE", "filename is not a G0 fixture"))
        return result
    if not path.is_file():
        result["issues"].append(_issue("MISSING", "fixture file is missing"))
        return result

    manifest_path = path.with_name("manifest.json")
    if manifest_path.is_file():
        try:
            manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
            expected_record = manifest["fixtures"][path.name]
            if (
                result["fileSize"] != expected_record["fileSize"]
                or result["sha256"] != expected_record["sha256"]
            ):
                result["issues"].append(
                    _issue(
                        "INTEGRITY_OR_DECODE_ERROR",
                        "fixture size or SHA-256 differs from manifest",
                    )
                )
        except (KeyError, TypeError, ValueError, json.JSONDecodeError):
            result["issues"].append(
                _issue("MANIFEST_ERROR", "fixture manifest is invalid")
            )

    try:
        probe = subprocess.run(
            [
                _tool("ffprobe"),
                "-v",
                "error",
                "-print_format",
                "json",
                "-show_format",
                "-show_streams",
                str(path),
            ],
            capture_output=True,
            text=True,
        )
        if probe.returncode != 0:
            raise ValueError("ffprobe failed")
        data = json.loads(probe.stdout)
        video = next(s for s in data["streams"] if s["codec_type"] == "video")
        audio = next(s for s in data["streams"] if s["codec_type"] == "audio")
        spec = {
            "durationSeconds": float(data["format"]["duration"]),
            "width": video["width"],
            "height": video["height"],
            "frameRate": video["avg_frame_rate"],
            "videoCodec": video["codec_name"],
            "audioCodec": audio["codec_name"],
            "sampleRate": int(audio["sample_rate"]),
            "audioStartSeconds": float(audio.get("start_time", 0)),
        }
    except (KeyError, StopIteration, ValueError, json.JSONDecodeError, RuntimeError):
        result["issues"].append(
            _issue("INTEGRITY_OR_DECODE_ERROR", "ffprobe could not decode fixture")
        )
        return result

    result["spec"] = spec
    for field in ("width", "height", "frameRate", "videoCodec", "audioCodec", "sampleRate"):
        if spec[field] != expected[field]:
            result["issues"].append(
                _issue("SPEC_MISMATCH", f"{field} does not match fixture contract")
            )
    if abs(spec["durationSeconds"] - expected["duration"]) > 0.05:
        result["issues"].append(
            _issue("SPEC_MISMATCH", "duration does not match fixture contract")
        )
    if "audioStart" in expected:
        if abs(spec["audioStartSeconds"] - expected["audioStart"]) > 0.01:
            result["issues"].append(
                _issue("SPEC_MISMATCH", "audio start PTS is not zero-based")
            )
    elif spec["audioStartSeconds"] < expected["audioStartMinimum"]:
        result["issues"].append(
            _issue("SPEC_MISMATCH", "audio start PTS is not non-zero")
        )

    result["valid"] = not result["issues"]
    return result


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Check a G0 media fixture")
    parser.add_argument("file", type=Path)
    try:
        args = parser.parse_args(argv)
    except SystemExit as error:
        return 2 if error.code != 0 else 0
    result = check_fixture(args.file)
    print(json.dumps(result, ensure_ascii=False, indent=2, sort_keys=True))
    return 0 if result["valid"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
