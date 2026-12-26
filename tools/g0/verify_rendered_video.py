"""Verify a rendered photo film with ffprobe/ffmpeg (G0-05 / P0-16 gate).

Usage: python tools/g0/verify_rendered_video.py <mp4> <expected-duration-ms>
       [--shot-durations-ms 5000,5000,...]
       [--subtitle-windows 0:5000,5000:10000]
       [--gate-mode]

Single source of truth for frame timing (30fps):
  * ``FPS = 30.0``;
  * ``TOLERANCE_MS = 1000.0 / FPS`` (33.333..., exactly one frame);
  * ``ONE_FRAME_S = 1.0 / FPS`` (33.333...ms);
  * ``MIN_BLACK_S = ONE_FRAME_S + 0.0005`` (~33.83ms): a black run of one
    frame or less passes, a run strictly longer than one frame fails.
    ffmpeg blackdetect uses ``d=0.0335``, which is larger than one frame (so
    a single black frame is not detected) and <= MIN_BLACK_S (so every run
    blackdetect reports is long enough to fail).

Checks performed:
  * streams: H.264 720x1280@30 video + AAC 48kHz audio;
  * PTS strictly increasing per stream (``"N/A"`` / non-numeric pts ->
    PTS_MISSING);
  * duration within one frame (TOLERANCE_MS) of expected; a non-numeric or
    ``"N/A"`` duration yields DURATION_MISSING without crashing;
  * no black interval reaching MIN_BLACK_S (black run <=1 frame passes;
    strictly longer than one frame fails);
  * optional shot plan: 6..12 shots, each 1000..8000ms, strict integer-frame
    alignment at 30fps (``frames = duration_ms * 30 / 1000.0`` must be within
    0.03 frames, i.e. <1ms, of an integer), total within one frame of the
    expected duration;
  * optional subtitle windows: each (startMs, endMs) must match one shot's
    cumulative interval (shot_start, shot_end) within tolerance on both
    ends; shots without subtitles may be omitted and window order is
    irrelevant (matching is by time, never by list index);
  * optional A/V join sync: at every interior shot boundary (cumulative shot
    durations excluding 0 and the end) the nearest video packet PTS and the
    nearest audio packet PTS must differ by at most one frame, otherwise
    AV_JOIN_MISMATCH.

Exit codes:
  * 0 ok, 2 usage error, 10 ffprobe/ffmpeg missing,
  * 20 PROBE_FAILED (ffprobe failed or emitted invalid JSON),
  * 30 stream violations, 40 PTS violations, 50 duration violations,
  * 55 shot-plan / subtitle-timing / A/V join violations, 60 black frame,
  * 70 BLACKDETECT_FAILED (ffmpeg blackdetect run returned non-zero).

``--gate-mode`` requires both ``--shot-durations-ms`` and
``--subtitle-windows``; a missing or malformed gate input returns exit code 2
with a structured JSON error. Without ``--gate-mode`` both flags remain
optional (backward compatible). Every JSON report printed by the CLI carries
``"gateMode": true/false``; the verify report also carries
``"avJoinMaxDeltaMs"`` (number, or null when no A/V join check could run).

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
TOLERANCE_MS = 1000.0 / FPS
ONE_FRAME_S = 1.0 / FPS
MIN_BLACK_S = ONE_FRAME_S + 0.0005
# Strictly between one frame (1/30 = 0.033333...) and MIN_BLACK_S (0.03383...).
BLACKDETECT_THRESHOLD_S = 0.0335
BLACKDETECT_FILTER = f"blackdetect=d={BLACKDETECT_THRESHOLD_S:g}:pix_th=0.10"
FRAME_ALIGNMENT_TOLERANCE_FRAMES = 0.03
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
    "AV_JOIN_MISMATCH": 55,
    "BLACK_FRAME": 60,
    "BLACKDETECT_FAILED": EXIT_BLACKDETECT_FAILED,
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
        except (ValueError, ZeroDivisionError, TypeError):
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


def _parse_seconds(raw):
    """Return a finite float for ``raw`` or None if it is missing/invalid."""
    if raw is None or isinstance(raw, bool):
        return None
    try:
        value = float(raw)
    except (TypeError, ValueError, OverflowError):
        return None
    if not math.isfinite(value):
        return None
    return value


def check_duration(probe, expected_ms, tolerance_ms=TOLERANCE_MS):
    format_info = probe.get("format") or {}
    streams = probe.get("streams") or []
    if format_info.get("duration") is not None:
        seconds = _parse_seconds(format_info.get("duration"))
        if seconds is None:
            return ["DURATION_MISSING"]
    else:
        candidates = []
        for stream in streams:
            value = _parse_seconds(stream.get("duration"))
            if value is not None:
                candidates.append(value)
        if not candidates:
            return ["DURATION_MISSING"]
        seconds = max(candidates)
    error_ms = abs(seconds * 1000.0 - expected_ms)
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


def _frame_alignment_error(duration_ms):
    """Distance, in frames, from ``duration_ms`` to the nearest 30fps frame."""
    frames = duration_ms * FPS / 1000.0
    return abs(frames - round(frames))


def check_shots(shot_durations_ms, expected_total_ms=None, tolerance_ms=TOLERANCE_MS):
    """Check shot plan: 6..12 shots, each 1000..8000ms, integer-frame aligned.

    ``SHOT_FRAME_ALIGNMENT`` is strict: ``frames = ms * 30 / 1000.0`` must be
    within 0.03 frames (<1ms) of an integer at the default settings, so
    1540ms (46.2 frames) fails while exact-frame durations such as 5000ms
    (150 frames), 1500ms (45 frames) and 3000ms (90 frames) pass. The total
    duration must stay within ``tolerance_ms`` (one frame) of
    ``expected_total_ms``.
    """
    violations = []
    if not (MIN_SHOTS <= len(shot_durations_ms) <= MAX_SHOTS):
        violations.append("SHOT_COUNT")
    if any(ms < MIN_SHOT_MS or ms > MAX_SHOT_MS for ms in shot_durations_ms):
        violations.append("SHOT_DURATION")
    if any(
        _frame_alignment_error(ms) > FRAME_ALIGNMENT_TOLERANCE_FRAMES
        for ms in shot_durations_ms
    ):
        violations.append("SHOT_FRAME_ALIGNMENT")
    if expected_total_ms is not None:
        if abs(sum(shot_durations_ms) - expected_total_ms) > tolerance_ms:
            violations.append("SHOT_TOTAL_MISMATCH")
    return violations


def _shot_intervals_ms(shot_durations_ms):
    boundaries = []
    cursor = 0
    for duration in shot_durations_ms:
        boundaries.append((cursor, cursor + duration))
        cursor += duration
    return boundaries


def check_subtitle_windows(subtitle_windows, shot_durations_ms, tolerance_ms=TOLERANCE_MS):
    """Check subtitle windows against cumulative shot intervals by time.

    Each window ``(startMs, endMs)`` must match some shot interval
    ``(shot_start, shot_end)`` with both ends within ``tolerance_ms``. Windows
    are never matched by list index, shots without subtitles may be omitted,
    and window order is irrelevant. Any unmatched window yields
    ``SUBTITLE_TIMING``.
    """
    boundaries = _shot_intervals_ms(shot_durations_ms)
    violated = False
    for start_ms, end_ms in subtitle_windows:
        matched = any(
            abs(start_ms - shot_start) <= tolerance_ms
            and abs(end_ms - shot_end) <= tolerance_ms
            for shot_start, shot_end in boundaries
        )
        if not matched:
            violated = True
    return ["SUBTITLE_TIMING"] if violated else []


def _join_points_seconds(shot_durations_ms):
    """Interior shot boundaries in seconds (excludes 0 and the final end)."""
    if len(shot_durations_ms) < 2:
        return []
    joins = []
    cumulative_ms = 0
    for duration in shot_durations_ms[:-1]:
        cumulative_ms += duration
        joins.append(cumulative_ms / 1000.0)
    return joins


def _nearest_point(points, target):
    return min(points, key=lambda point: abs(point - target))


def _av_join_deltas_ms(video_pts, audio_pts, shot_durations_ms):
    joins = _join_points_seconds(shot_durations_ms)
    if not video_pts or not audio_pts or not joins:
        return []
    deltas = []
    for join_s in joins:
        nearest_video = _nearest_point(video_pts, join_s)
        nearest_audio = _nearest_point(audio_pts, join_s)
        deltas.append(abs(nearest_video - nearest_audio) * 1000.0)
    return deltas


def check_av_joins(
    video_pts,
    audio_pts,
    shot_durations_ms,
    tolerance_ms=TOLERANCE_MS,
):
    """Check A/V packet PTS agreement at interior shot joins.

    At each cumulative interior shot boundary (excluding 0 and the end), the
    nearest video packet PTS and nearest audio packet PTS must differ by at
    most ``tolerance_ms`` (one frame). Empty PTS lists yield ``PTS_EMPTY``;
    any join exceeding the tolerance yields ``AV_JOIN_MISMATCH`` (deduplicated).
    """
    if not video_pts or not audio_pts:
        return ["PTS_EMPTY"]
    for delta_ms in _av_join_deltas_ms(video_pts, audio_pts, shot_durations_ms):
        if delta_ms - tolerance_ms > 1e-9:
            return ["AV_JOIN_MISMATCH"]
    return []


def max_av_join_delta_ms(video_pts, audio_pts, shot_durations_ms):
    """Largest nearest-packet PTS gap (ms) at interior joins, or None."""
    if not video_pts or not audio_pts:
        return None
    deltas = _av_join_deltas_ms(video_pts, audio_pts, shot_durations_ms)
    return max(deltas) if deltas else None


def parse_blackdetect(stderr):
    return [(float(m.group(1)), float(m.group(2))) for m in BLACK_RE.finditer(stderr)]


def _packet_pts_seconds(packets):
    values = []
    for packet in packets:
        if isinstance(packet, dict):
            raw = packet.get("pts_time")
        else:
            raw = packet
        value = _parse_seconds(raw)
        if value is not None:
            values.append(value)
    return values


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
    av_join_max_delta_ms = None
    if shot_durations_ms is not None:
        violations.extend(check_shots(shot_durations_ms, expected_total_ms=expected_ms))
        if subtitle_windows is not None:
            violations.extend(check_subtitle_windows(subtitle_windows, shot_durations_ms))
        if video_packets and audio_packets:
            video_pts = _packet_pts_seconds(video_packets)
            audio_pts = _packet_pts_seconds(audio_packets)
            violations.extend(check_av_joins(video_pts, audio_pts, shot_durations_ms))
            av_join_max_delta_ms = max_av_join_delta_ms(
                video_pts, audio_pts, shot_durations_ms
            )
    seen = set()
    ordered = []
    for violation in violations:
        if violation not in seen:
            seen.add(violation)
            ordered.append(violation)
    return {
        "ok": not ordered,
        "violations": ordered,
        "avJoinMaxDeltaMs": av_join_max_delta_ms,
    }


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
    parser.add_argument(
        "--gate-mode",
        dest="gate_mode",
        action="store_true",
        help="require both --shot-durations-ms and --subtitle-windows",
    )
    try:
        args = parser.parse_args(argv)
    except SystemExit as exc:
        return 0 if exc.code in (0, None) else EXIT_USAGE
    gate_mode = bool(args.gate_mode)

    def emit(payload):
        print(json.dumps(payload))

    def usage_error(violation, message, extra=None):
        if gate_mode:
            payload = {
                "ok": False,
                "gateMode": True,
                "violations": [violation],
                "error": message,
            }
            if extra:
                payload.update(extra)
            emit(payload)
        else:
            print(message, file=sys.stderr)
        return EXIT_USAGE

    if args.expected_duration_ms <= 0:
        return usage_error(
            "INVALID_EXPECTED_DURATION", "expected_duration_ms must be positive"
        )
    if gate_mode:
        missing = []
        if args.shot_durations_ms is None:
            missing.append("--shot-durations-ms")
        if args.subtitle_windows is None:
            missing.append("--subtitle-windows")
        if missing:
            return usage_error(
                "MISSING_GATE_INPUT",
                "gate mode requires --shot-durations-ms and --subtitle-windows",
                {"missing": missing},
            )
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
        return usage_error("INVALID_ARGUMENTS", str(exc))
    if windows is not None and shots is None:
        return usage_error(
            "SUBTITLE_WINDOWS_WITHOUT_SHOTS",
            "--subtitle-windows requires --shot-durations-ms",
        )
    ffprobe = shutil.which("ffprobe")
    ffmpeg = shutil.which("ffmpeg")
    if ffprobe is None or ffmpeg is None:
        emit({"ok": False, "violations": ["TOOL_MISSING"], "gateMode": gate_mode})
        return EXIT_TOOL_MISSING
    path = Path(args.mp4)
    probe_run = subprocess.run(
        [ffprobe, "-v", "error", "-show_streams", "-show_format", "-print_format", "json", str(path)],
        capture_output=True,
        text=True,
    )
    if probe_run.returncode != 0:
        emit({"ok": False, "violations": ["PROBE_FAILED"], "gateMode": gate_mode})
        return EXIT_PROBE_FAILED
    try:
        probe = json.loads(probe_run.stdout)
    except (TypeError, ValueError):
        emit({"ok": False, "violations": ["PROBE_FAILED"], "gateMode": gate_mode})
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
        emit({"ok": False, "violations": ["BLACKDETECT_FAILED"], "gateMode": gate_mode})
        return EXIT_BLACKDETECT_FAILED
    intervals = parse_blackdetect(black_run.stderr or "")
    video_packets = _packet_pts(ffprobe, path, "v:0")
    audio_packets = _packet_pts(ffprobe, path, "a:0")
    if video_packets is None or audio_packets is None:
        emit({"ok": False, "violations": ["PROBE_FAILED"], "gateMode": gate_mode})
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
    report["gateMode"] = gate_mode
    emit(report)
    if report["ok"]:
        return 0
    return min(VIOLATION_EXIT[v] for v in report["violations"])


if __name__ == "__main__":
    sys.exit(main())
