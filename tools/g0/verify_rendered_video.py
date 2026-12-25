"""Verify a rendered photo film with ffprobe/ffmpeg (G0-05 gate).

Usage: python tools/g0/verify_rendered_video.py <mp4> <expected-duration-ms>
Exit 0 only when streams are valid (H.264 720x1280@30 + AAC 48kHz), PTS is
strictly increasing per stream, duration error is within 200ms, and no black
interval reaches 0.5s. Pure check functions are unit-tested with fixtures;
actual ffprobe execution requires the host tools and a real rendered film.
"""

import argparse
import json
import re
import shutil
import subprocess
import sys
from fractions import Fraction
from pathlib import Path

TOLERANCE_MS = 200
MIN_BLACK_S = 0.5
EXIT_USAGE = 2
EXIT_TOOL_MISSING = 10
EXIT_PROBE_FAILED = 20

VIOLATION_EXIT = {
    "MISSING_VIDEO": 30,
    "VIDEO_CODEC": 30,
    "VIDEO_SIZE": 30,
    "VIDEO_FPS": 30,
    "MISSING_AUDIO": 30,
    "AUDIO_CODEC": 30,
    "AUDIO_SAMPLE_RATE": 30,
    "PTS_EMPTY": 40,
    "PTS_MISSING": 40,
    "PTS_NOT_MONOTONIC": 40,
    "DURATION_MISSING": 50,
    "DURATION_MISMATCH": 50,
    "BLACK_FRAME": 60,
}

BLACK_RE = re.compile(r"black_start:([0-9.]+) black_end:([0-9.]+)")


def check_streams(probe):
    violations = []
    streams = probe.get("streams", [])
    video = next((s for s in streams if s.get("codec_type") == "video"), None)
    audio = next((s for s in streams if s.get("codec_type") == "audio"), None)
    if video is None:
        violations.append("MISSING_VIDEO")
    else:
        if video.get("codec_name") != "h264":
            violations.append("VIDEO_CODEC")
        if (video.get("width"), video.get("height")) != (720, 1280):
            violations.append("VIDEO_SIZE")
        try:
            fps = Fraction(video.get("r_frame_rate", "0/1"))
        except (ValueError, ZeroDivisionError):
            fps = Fraction(0)
        if fps != 30:
            violations.append("VIDEO_FPS")
    if audio is None:
        violations.append("MISSING_AUDIO")
    else:
        if audio.get("codec_name") != "aac":
            violations.append("AUDIO_CODEC")
        if str(audio.get("sample_rate")) != "48000":
            violations.append("AUDIO_SAMPLE_RATE")
    return violations


def check_duration(probe, expected_ms, tolerance_ms=TOLERANCE_MS):
    duration = probe.get("format", {}).get("duration")
    if duration is None:
        candidates = [
            s.get("duration") for s in probe.get("streams", []) if s.get("duration") is not None
        ]
        duration = max(candidates, key=float) if candidates else None
    if duration is None:
        return ["DURATION_MISSING"]
    error_ms = abs(float(duration) * 1000.0 - expected_ms)
    return [] if error_ms <= tolerance_ms else ["DURATION_MISMATCH"]


def check_pts(packets):
    if not packets:
        return ["PTS_EMPTY"]
    values = []
    for packet in packets:
        raw = packet.get("pts_time")
        if raw is None:
            return ["PTS_MISSING"]
        values.append(float(raw))
    for previous, current in zip(values, values[1:]):
        if current <= previous:
            return ["PTS_NOT_MONOTONIC"]
    return []


def parse_blackdetect(stderr):
    return [(float(m.group(1)), float(m.group(2))) for m in BLACK_RE.finditer(stderr)]


def verify(probe, video_packets, audio_packets, expected_ms, black_intervals, min_black_s=MIN_BLACK_S):
    violations = []
    violations.extend(check_streams(probe))
    violations.extend(check_pts(video_packets))
    violations.extend(check_pts(audio_packets))
    violations.extend(check_duration(probe, expected_ms))
    if any(end - start >= min_black_s for start, end in black_intervals):
        violations.append("BLACK_FRAME")
    seen = set()
    ordered = []
    for violation in violations:
        if violation not in seen:
            seen.add(violation)
            ordered.append(violation)
    return {"ok": not ordered, "violations": ordered}


def _packet_pts(ffprobe, path, selector):
    run = subprocess.run(
        [
            ffprobe,
            "-v",
            "error",
            "-select_streams",
            selector,
            "-show_packets",
            "-show_entries",
            "packet=pts_time",
            "-print_format",
            "json",
            str(path),
        ],
        capture_output=True,
        text=True,
    )
    if run.returncode != 0:
        return []
    return json.loads(run.stdout).get("packets", [])


def main(argv=None):
    parser = argparse.ArgumentParser(description="Verify a rendered photo film (G0-05).")
    parser.add_argument("mp4")
    parser.add_argument("expected_duration_ms", type=int)
    try:
        args = parser.parse_args(argv)
    except SystemExit:
        return EXIT_USAGE
    if args.expected_duration_ms <= 0:
        return EXIT_USAGE
    ffprobe = shutil.which("ffprobe")
    ffmpeg = shutil.which("ffmpeg")
    if ffprobe is None or ffmpeg is None:
        print(json.dumps({"ok": False, "violations": ["TOOL_MISSING"]}))
        return EXIT_TOOL_MISSING
    path = Path(args.mp4)
    probe_run = subprocess.run(
        [ffprobe, "-v", "error", "-show_streams", "-show_format", "-print_format", "json", str(path)],
        capture_output=True,
        text=True,
    )
    if probe_run.returncode != 0:
        print(json.dumps({"ok": False, "violations": ["PROBE_FAILED"]}))
        return EXIT_PROBE_FAILED
    probe = json.loads(probe_run.stdout)
    black_run = subprocess.run(
        [
            ffmpeg,
            "-hide_banner",
            "-i",
            str(path),
            "-vf",
            "blackdetect=d=0.1:pix_th=0.10",
            "-an",
            "-f",
            "null",
            "-",
        ],
        capture_output=True,
        text=True,
    )
    intervals = parse_blackdetect(black_run.stderr)
    report = verify(
        probe,
        _packet_pts(ffprobe, path, "v:0"),
        _packet_pts(ffprobe, path, "a:0"),
        args.expected_duration_ms,
        intervals,
    )
    print(json.dumps(report))
    if report["ok"]:
        return 0
    return min(VIOLATION_EXIT[v] for v in report["violations"])


if __name__ == "__main__":
    sys.exit(main())
