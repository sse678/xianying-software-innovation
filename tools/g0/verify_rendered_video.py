"""Verify a rendered photo film with ffprobe/ffmpeg (G0-05 / P0-16 gate).

Usage: python tools/g0/verify_rendered_video.py <mp4> <expected-duration-ms>
       [--shot-durations-ms 5000,5000,...] [--subtitle-windows 0:5000,5000:10000]

Tolerances follow BFD table 7-1 (30fps):
  * duration error <= 1 frame (33ms); a 40ms error fails;
  * any continuous black run >= 1 frame (MIN_BLACK_S = 0.034s) fails.
    ffmpeg blackdetect uses ``d=0.034`` so runs shorter than the threshold
    are still reported and caught.
Checks performed:
  * streams: H.264 720x1280@30 video + AAC 48kHz audio;
  * PTS strictly increasing per stream (``"N/A"`` / non-numeric pts -> PTS_MISSING);
  * duration within one frame of expected;
  * no black interval reaching MIN_BLACK_S;
  * optional shot plan (6..12 shots, each 1000..8000ms, frame aligned,
    total within one frame of expected duration);
  * optional subtitle windows aligned to shot boundaries within one frame.

Exit codes:
  * 0 ok, 2 usage error, 10 ffprobe/ffmpeg missing,
  * 20 PROBE_FAILED (ffprobe failed or emitted invalid JSON),
  * 30 stream violations, 40 PTS violations, 50 duration violations,
  * 55 shot-plan / subtitle-timing violations, 60 black frame,
  * 70 BLACKDETECT_FAILED (ffmpeg blackdetect run returned non-zero).

Pure check functions are unit-tested with fixtures; actual ffprobe execution
requires the host tools and a real rendered film.
"""

import argparse
import json
import math
import re
import shutil
import subprocess
import sys
from fractions import Fraction
from pathlib import Path

FPS = 30.0
TOLERANCE_MS = 33
MIN_BLACK_S = 0.034
BLACKDETECT_FILTER = "blackdetect=d=0.034:pix_th=0.10"
MIN_SHOTS = 6
MAX_SHOTS = 12
MIN_SHOT_MS = 1000
MAX_SHOT_MS = 8000
EXIT_USAGE = 2
EXIT_TOOL_MISSING = 10
EXIT_PROBE_FAILED = 20
EXIT_BLACKDETECT_FAILED = 70

VIOLATION_EXIT = {
    "PROBE_FAILED": EXIT_PROBE_FAILED,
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
    "SHOT_COUNT": 55,
    "SHOT_DURATION": 55,
    "SHOT_FRAME_ALIGNMENT": 55,
    "SHOT_TOTAL_MISMATCH": 55,
    "SUBTITLE_TIMING": 55,
    "BLACK_FRAME": 60,
    "BLACKDETECT_FAILED": EXIT_BLACKDETECT_FAILED,
}

BLACK_RE = re.compile(r"black_start:([0-9.]+) black_end:([0-9.]+)")


def _frame_aligned_ms(ms):
    """Return the nearest 30fps frame boundary (in ms) to ``ms``."""
    return round(ms * FPS / 1000.0) * 1000.0 / FPS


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
        try:
            value = float(raw)
        except (TypeError, ValueError):
            return ["PTS_MISSING"]
        if not math.isfinite(value):
            return ["PTS_MISSING"]
        values.append(value)
    for previous, current in zip(values, values[1:]):
        if current <= previous:
            return ["PTS_NOT_MONOTONIC"]
    return []


def check_shots(shot_durations_ms, expected_total_ms=None, tolerance_ms=TOLERANCE_MS):
    """Check shot plan: 6..12 shots, each 1000..8000ms, frame aligned.

    ``SHOT_FRAME_ALIGNMENT`` compares each duration to its nearest 30fps frame
    boundary (``round(ms*30/1000)*1000/30``); with the default 33ms tolerance
    only durations supplied with a tighter ``tolerance_ms`` can trip it, since
    round-to-nearest never deviates by more than half a frame (~16.7ms).
    """
    violations = []
    if not (MIN_SHOTS <= len(shot_durations_ms) <= MAX_SHOTS):
        violations.append("SHOT_COUNT")
    if any(ms < MIN_SHOT_MS or ms > MAX_SHOT_MS for ms in shot_durations_ms):
        violations.append("SHOT_DURATION")
    if any(abs(ms - _frame_aligned_ms(ms)) > tolerance_ms for ms in shot_durations_ms):
        violations.append("SHOT_FRAME_ALIGNMENT")
    if expected_total_ms is not None:
        if abs(sum(shot_durations_ms) - expected_total_ms) > tolerance_ms:
            violations.append("SHOT_TOTAL_MISMATCH")
    return violations


def check_subtitle_windows(subtitle_windows, shot_durations_ms, tolerance_ms=TOLERANCE_MS):
    """Check subtitle windows against cumulative shot boundaries.

    Windows are matched to shots in order; each start/end must be within
    ``tolerance_ms`` of the corresponding shot boundary and of its nearest
    30fps frame boundary. All failures collapse into ``SUBTITLE_TIMING``.
    """
    boundaries = []
    cursor = 0
    for duration in shot_durations_ms:
        boundaries.append((cursor, cursor + duration))
        cursor += duration
    violated = len(subtitle_windows) > len(shot_durations_ms)
    for index, (start_ms, end_ms) in enumerate(subtitle_windows):
        if abs(start_ms - _frame_aligned_ms(start_ms)) > tolerance_ms:
            violated = True
        if abs(end_ms - _frame_aligned_ms(end_ms)) > tolerance_ms:
            violated = True
        if index < len(boundaries):
            shot_start, shot_end = boundaries[index]
            if abs(start_ms - shot_start) > tolerance_ms:
                violated = True
            if abs(end_ms - shot_end) > tolerance_ms:
                violated = True
    return ["SUBTITLE_TIMING"] if violated else []


def parse_blackdetect(stderr):
    return [(float(m.group(1)), float(m.group(2))) for m in BLACK_RE.finditer(stderr)]


def verify(
    probe,
    video_packets,
    audio_packets,
    expected_ms,
    black_intervals,
    min_black_s=MIN_BLACK_S,
    shot_durations_ms=None,
    subtitle_windows=None,
):
    violations = []
    violations.extend(check_streams(probe))
    violations.extend(check_pts(video_packets))
    violations.extend(check_pts(audio_packets))
    violations.extend(check_duration(probe, expected_ms))
    if any(end - start >= min_black_s for start, end in black_intervals):
        violations.append("BLACK_FRAME")
    if shot_durations_ms is not None:
        violations.extend(check_shots(shot_durations_ms, expected_total_ms=expected_ms))
        if subtitle_windows is not None:
            violations.extend(check_subtitle_windows(subtitle_windows, shot_durations_ms))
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
        return None
    try:
        payload = json.loads(run.stdout)
    except (TypeError, ValueError):
        return None
    if not isinstance(payload, dict):
        return None
    return payload.get("packets", [])


def _parse_shot_durations(raw):
    tokens = [token.strip() for token in raw.split(",")]
    if not tokens or any(not token for token in tokens):
        raise ValueError("invalid --shot-durations-ms list")
    values = [int(token) for token in tokens]
    if any(value <= 0 for value in values):
        raise ValueError("shot durations must be positive integers")
    return values


def _parse_subtitle_windows(raw):
    windows = []
    for token in raw.split(","):
        token = token.strip()
        if not token:
            raise ValueError("invalid --subtitle-windows list")
        start_raw, sep, end_raw = token.partition(":")
        if not sep:
            raise ValueError("subtitle window must look like startMs:endMs")
        start_ms, end_ms = int(start_raw), int(end_raw)
        if start_ms < 0 or end_ms <= start_ms:
            raise ValueError("subtitle window must satisfy 0 <= startMs < endMs")
        windows.append((start_ms, end_ms))
    return windows


def main(argv=None):
    parser = argparse.ArgumentParser(description="Verify a rendered photo film (G0-05).")
    parser.add_argument("mp4")
    parser.add_argument("expected_duration_ms", type=int)
    parser.add_argument("--shot-durations-ms", dest="shot_durations_ms", default=None)
    parser.add_argument("--subtitle-windows", dest="subtitle_windows", default=None)
    try:
        args = parser.parse_args(argv)
    except SystemExit:
        return EXIT_USAGE
    if args.expected_duration_ms <= 0:
        return EXIT_USAGE
    try:
        shots = (
            _parse_shot_durations(args.shot_durations_ms)
            if args.shot_durations_ms is not None
            else None
        )
        windows = (
            _parse_subtitle_windows(args.subtitle_windows)
            if args.subtitle_windows is not None
            else None
        )
    except ValueError as exc:
        print(str(exc), file=sys.stderr)
        return EXIT_USAGE
    if windows is not None and shots is None:
        print("--subtitle-windows requires --shot-durations-ms", file=sys.stderr)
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
    try:
        probe = json.loads(probe_run.stdout)
    except (TypeError, ValueError):
        print(json.dumps({"ok": False, "violations": ["PROBE_FAILED"]}))
        return EXIT_PROBE_FAILED
    black_run = subprocess.run(
        [
            ffmpeg,
            "-hide_banner",
            "-i",
            str(path),
            "-vf",
            BLACKDETECT_FILTER,
            "-an",
            "-f",
            "null",
            "-",
        ],
        capture_output=True,
        text=True,
    )
    if black_run.returncode != 0:
        print(json.dumps({"ok": False, "violations": ["BLACKDETECT_FAILED"]}))
        return EXIT_BLACKDETECT_FAILED
    intervals = parse_blackdetect(black_run.stderr or "")
    video_packets = _packet_pts(ffprobe, path, "v:0")
    audio_packets = _packet_pts(ffprobe, path, "a:0")
    if video_packets is None or audio_packets is None:
        print(json.dumps({"ok": False, "violations": ["PROBE_FAILED"]}))
        return EXIT_PROBE_FAILED
    report = verify(
        probe,
        video_packets,
        audio_packets,
        args.expected_duration_ms,
        intervals,
        shot_durations_ms=shots,
        subtitle_windows=windows,
    )
    print(json.dumps(report))
    if report["ok"]:
        return 0
    return min(VIOLATION_EXIT[v] for v in report["violations"])


if __name__ == "__main__":
    sys.exit(main())
