import io
import json
import subprocess
import sys
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

try:
    import verify_rendered_video
    from verify_rendered_video import (
        EXIT_BLACKDETECT_FAILED,
        EXIT_PROBE_FAILED,
        EXIT_USAGE,
        FPS,
        MIN_BLACK_S,
        ONE_FRAME_S,
        TOLERANCE_MS,
        VIOLATION_EXIT,
        check_av_joins,
        check_duration,
        check_pts,
        check_shots,
        check_streams,
        check_subtitle_windows,
        main,
        max_av_join_delta_ms,
        parse_blackdetect,
        verify,
    )
except ImportError:
    verify_rendered_video = None
    EXIT_BLACKDETECT_FAILED = None
    EXIT_PROBE_FAILED = None
    EXIT_USAGE = None
    FPS = None
    MIN_BLACK_S = None
    ONE_FRAME_S = None
    TOLERANCE_MS = None
    VIOLATION_EXIT = None
    check_av_joins = None
    check_duration = None
    check_pts = None
    check_shots = None
    check_streams = None
    check_subtitle_windows = None
    main = None
    max_av_join_delta_ms = None
    parse_blackdetect = None
    verify = None


def probe_payload(
    video_codec="h264",
    width=720,
    height=1280,
    fps="30/1",
    audio_codec="aac",
    sample_rate="48000",
    duration="30.000000",
    include_audio=True,
):
    streams = [
        {
            "codec_type": "video",
            "codec_name": video_codec,
            "width": width,
            "height": height,
            "r_frame_rate": fps,
            "avg_frame_rate": fps,
            "duration": duration,
        }
    ]
    if include_audio:
        streams.append(
            {
                "codec_type": "audio",
                "codec_name": audio_codec,
                "sample_rate": sample_rate,
                "duration": duration,
            }
        )
    return {"streams": streams, "format": {"duration": duration}}


def packets(count=900, fps=30.0):
    return [{"pts_time": f"{i / fps:.6f}"} for i in range(count)]


def audio_packets_with_join_gap():
    """Audio packets with a ~100ms hole around the 5.0s shot join."""
    return [
        {"pts_time": f"{i / 30.0:.6f}"}
        for i in range(900)
        if i not in (149, 150, 151)
    ]


def hexa_shots(duration=5000):
    return [duration] * 6


SIX_SHOTS_CSV = "5000,5000,5000,5000,5000,5000"


def six_windows_csv():
    return ",".join(f"{i * 5000}:{(i + 1) * 5000}" for i in range(6))


BLACKDETECT_STDERR = (
    "frame=  900 fps=0.0 q=-0.0 Lsize=N/A time=00:00:30.00 bitrate=N/A speed=1e+03x\n"
    "[blackdetect @ 000001f0] black_start:0 black_end:0.5 black_duration:0.5\n"
    "[blackdetect @ 000001f0] black_start:12.2 black_end:13.0 black_duration:0.8\n"
    "video:100kB audio:0kB subtitle:0kB other streams:0kB\n"
)


class StreamChecks(unittest.TestCase):
    def test_valid_streams_pass(self):
        self.assertEqual(check_streams(probe_payload()), [])

    def test_missing_audio_fails(self):
        self.assertIn("MISSING_AUDIO", check_streams(probe_payload(include_audio=False)))

    def test_missing_video_fails(self):
        payload = {"streams": [], "format": {"duration": "30.0"}}
        self.assertIn("MISSING_VIDEO", check_streams(payload))

    def test_wrong_video_codec_fails(self):
        self.assertIn("VIDEO_CODEC", check_streams(probe_payload(video_codec="hevc")))

    def test_wrong_size_fails(self):
        self.assertIn("VIDEO_SIZE", check_streams(probe_payload(width=1280, height=720)))

    def test_wrong_fps_fails(self):
        self.assertIn("VIDEO_FPS", check_streams(probe_payload(fps="25/1")))

    def test_wrong_audio_codec_fails(self):
        self.assertIn("AUDIO_CODEC", check_streams(probe_payload(audio_codec="mp3")))

    def test_wrong_sample_rate_fails(self):
        self.assertIn("AUDIO_SAMPLE_RATE", check_streams(probe_payload(sample_rate="44100")))


class DurationChecks(unittest.TestCase):
    def test_tolerance_is_one_frame(self):
        self.assertEqual(FPS, 30.0)
        self.assertAlmostEqual(TOLERANCE_MS, 1000.0 / 30.0, places=9)
        self.assertAlmostEqual(TOLERANCE_MS, 33.3333333333, places=6)

    def test_exact_duration_passes(self):
        self.assertEqual(check_duration(probe_payload(), 30000), [])

    def test_within_tolerance_passes(self):
        # 30ms error <= one frame at 30fps (33.333ms) passes.
        self.assertEqual(check_duration(probe_payload(duration="30.030000"), 30000), [])

    def test_just_over_one_frame_fails(self):
        # 40ms error > one frame (33.333ms) must fail.
        self.assertIn(
            "DURATION_MISMATCH",
            check_duration(probe_payload(duration="30.040000"), 30000),
        )

    def test_thirty_three_ms_passes_and_thirty_four_ms_fails(self):
        self.assertEqual(check_duration(probe_payload(duration="30.033000"), 30000), [])
        self.assertIn(
            "DURATION_MISMATCH",
            check_duration(probe_payload(duration="30.034000"), 30000),
        )

    def test_outside_tolerance_fails(self):
        self.assertIn(
            "DURATION_MISMATCH",
            check_duration(probe_payload(duration="29.500000"), 30000),
        )

    def test_missing_duration_fails(self):
        payload = probe_payload()
        payload["format"] = {}
        for stream in payload["streams"]:
            stream.pop("duration", None)
        self.assertIn("DURATION_MISSING", check_duration(payload, 30000))

    def test_na_duration_returns_missing_without_crashing(self):
        self.assertEqual(
            check_duration(probe_payload(duration="N/A"), 30000),
            ["DURATION_MISSING"],
        )

    def test_non_numeric_duration_returns_missing_without_crashing(self):
        self.assertEqual(
            check_duration(probe_payload(duration="garbage"), 30000),
            ["DURATION_MISSING"],
        )

    def test_invalid_stream_durations_return_missing_without_crashing(self):
        payload = probe_payload()
        payload["format"] = {}
        for stream in payload["streams"]:
            stream["duration"] = "N/A"
        self.assertEqual(check_duration(payload, 30000), ["DURATION_MISSING"])

    def test_stream_duration_fallback_passes(self):
        payload = probe_payload()
        payload["format"] = {}
        self.assertEqual(check_duration(payload, 30000), [])


class PtsChecks(unittest.TestCase):
    def test_monotonic_passes(self):
        self.assertEqual(check_pts(packets()), [])

    def test_duplicate_pts_fails(self):
        data = packets(3)
        data[2]["pts_time"] = data[1]["pts_time"]
        self.assertIn("PTS_NOT_MONOTONIC", check_pts(data))

    def test_decreasing_pts_fails(self):
        data = packets(3)
        data[2]["pts_time"] = "0.000000"
        self.assertIn("PTS_NOT_MONOTONIC", check_pts(data))

    def test_empty_packets_fail(self):
        self.assertIn("PTS_EMPTY", check_pts([]))

    def test_missing_pts_fails(self):
        self.assertIn("PTS_MISSING", check_pts([{}]))

    def test_na_pts_text_fails_without_crashing(self):
        data = packets(3)
        data[1]["pts_time"] = "N/A"
        self.assertEqual(check_pts(data), ["PTS_MISSING"])

    def test_non_numeric_pts_text_fails_without_crashing(self):
        data = packets(3)
        data[2]["pts_time"] = "garbage"
        self.assertEqual(check_pts(data), ["PTS_MISSING"])

    def test_nan_pts_fails_without_crashing(self):
        data = packets(3)
        data[1]["pts_time"] = "nan"
        self.assertEqual(check_pts(data), ["PTS_MISSING"])


class BlackFrameChecks(unittest.TestCase):
    def test_parses_intervals(self):
        intervals = parse_blackdetect(BLACKDETECT_STDERR)
        self.assertEqual(intervals, [(0.0, 0.5), (12.2, 13.0)])

    def test_no_black_returns_empty(self):
        self.assertEqual(parse_blackdetect("frame= 900 fps=0.0"), [])

    def test_min_black_threshold_is_one_frame(self):
        self.assertAlmostEqual(ONE_FRAME_S, 1.0 / 30.0, places=9)
        self.assertAlmostEqual(MIN_BLACK_S, ONE_FRAME_S + 0.0005, places=9)
        self.assertGreater(MIN_BLACK_S, ONE_FRAME_S)
        # blackdetect threshold is strictly above one frame and <= MIN_BLACK_S.
        self.assertGreater(0.0335, ONE_FRAME_S)
        self.assertLessEqual(0.0335, MIN_BLACK_S)
        self.assertIn("d=0.0335", verify_rendered_video.BLACKDETECT_FILTER)

    def test_one_frame_black_interval_passes(self):
        report = verify(
            probe_payload(), packets(), packets(10), 30000, [(1.0, 1.0 + ONE_FRAME_S)]
        )
        self.assertTrue(report["ok"])
        self.assertNotIn("BLACK_FRAME", report["violations"])

    def test_exact_one_frame_black_interval_passes(self):
        report = verify(
            probe_payload(), packets(), packets(10), 30000, [(1.0, 1.0 + 1.0 / 30.0)]
        )
        self.assertNotIn("BLACK_FRAME", report["violations"])

    def test_sub_frame_black_interval_passes(self):
        report = verify(probe_payload(), packets(), packets(10), 30000, [(1.0, 1.02)])
        self.assertEqual(report, {"ok": True, "violations": [], "avJoinMaxDeltaMs": None})

    def test_longer_than_one_frame_black_interval_fails(self):
        # 45ms black run is strictly longer than one frame (33.33ms).
        report = verify(probe_payload(), packets(), packets(10), 30000, [(1.0, 1.045)])
        self.assertIn("BLACK_FRAME", report["violations"])

    def test_two_frame_black_interval_fails(self):
        report = verify(
            probe_payload(), packets(), packets(10), 30000,
            [(1.0, 1.0 + 2 * ONE_FRAME_S)],
        )
        self.assertIn("BLACK_FRAME", report["violations"])

    def test_interval_just_over_min_black_fails(self):
        report = verify(
            probe_payload(), packets(), packets(10), 30000,
            [(1.0, 1.0 + MIN_BLACK_S + 0.001)],
        )
        self.assertIn("BLACK_FRAME", report["violations"])


class ShotPlanChecks(unittest.TestCase):
    def test_six_legal_shots_pass(self):
        self.assertEqual(check_shots(hexa_shots()), [])

    def test_twelve_legal_shots_pass(self):
        self.assertEqual(check_shots([2500] * 12), [])

    def test_six_full_second_shots_pass(self):
        self.assertEqual(check_shots([1000] * 6), [])

    def test_six_max_length_shots_pass(self):
        self.assertEqual(check_shots([8000] * 6), [])

    def test_5000_1500_3000_frame_aligned_shots_pass(self):
        self.assertEqual(check_shots([5000, 1500, 3000, 5000, 1500, 3000]), [])

    def test_five_shots_fail_count(self):
        self.assertIn("SHOT_COUNT", check_shots([5000] * 5))

    def test_thirteen_shots_fail_count(self):
        self.assertIn("SHOT_COUNT", check_shots([2500] * 13))

    def test_too_short_shot_fails_duration(self):
        self.assertIn("SHOT_DURATION", check_shots([900, 5000, 5000, 5000, 5000, 5000]))

    def test_too_long_shot_fails_duration(self):
        self.assertIn("SHOT_DURATION", check_shots([8001, 5000, 5000, 5000, 5000, 5000]))

    def test_1510_and_1520ms_fail_frame_alignment_by_default(self):
        # 1510ms = 45.3 frames, 1520ms = 45.6 frames: not integer frames.
        self.assertIn("SHOT_FRAME_ALIGNMENT", check_shots([1510] * 6))
        self.assertIn("SHOT_FRAME_ALIGNMENT", check_shots([1520] * 6))

    def test_1540ms_fails_frame_alignment_at_default(self):
        # 1540ms = 46.2 frames: 0.2 frames (>0.03) off, so the default
        # settings must flag SHOT_FRAME_ALIGNMENT (no tolerance loophole).
        violations = check_shots([1540] * 6)
        self.assertTrue(violations)
        self.assertIn("SHOT_FRAME_ALIGNMENT", violations)

    def test_frame_alignment_tolerance_is_under_one_millisecond(self):
        # 5034ms = 151.02 frames (0.02 frames off) passes; 5035ms = 151.05
        # frames (1.5ms off) fails.
        self.assertEqual(check_shots([5034] * 6), [])
        self.assertIn("SHOT_FRAME_ALIGNMENT", check_shots([5035] * 6))

    def test_total_mismatch_fails(self):
        self.assertIn(
            "SHOT_TOTAL_MISMATCH",
            check_shots(hexa_shots(), expected_total_ms=30100),
        )

    def test_total_within_one_frame_passes(self):
        self.assertEqual(check_shots(hexa_shots(), expected_total_ms=30030), [])

    def test_total_just_over_one_frame_fails(self):
        self.assertIn(
            "SHOT_TOTAL_MISMATCH",
            check_shots(hexa_shots(), expected_total_ms=30040),
        )


class SubtitleWindowChecks(unittest.TestCase):
    def test_aligned_windows_pass(self):
        windows = [(0, 5000), (5000, 10000), (10000, 15000)]
        self.assertEqual(check_subtitle_windows(windows, hexa_shots()), [])

    def test_fewer_windows_than_shots_pass(self):
        self.assertEqual(check_subtitle_windows([(0, 5000)], hexa_shots()), [])

    def test_no_windows_pass(self):
        self.assertEqual(check_subtitle_windows([], hexa_shots()), [])

    def test_gap_windows_match_correct_shots_by_time(self):
        # Shots 1 and 3 have no subtitles: windows are matched by time, not index.
        windows = [(0, 5000), (10000, 15000)]
        self.assertEqual(check_subtitle_windows(windows, hexa_shots()), [])

    def test_windows_order_independent(self):
        windows = [(10000, 15000), (0, 5000)]
        self.assertEqual(check_subtitle_windows(windows, hexa_shots()), [])

    def test_window_matching_second_shot_passes(self):
        self.assertEqual(check_subtitle_windows([(5000, 10000)], hexa_shots()), [])

    def test_start_inside_shot_but_not_at_boundary_fails(self):
        self.assertEqual(
            check_subtitle_windows([(4250, 5000)], hexa_shots()),
            ["SUBTITLE_TIMING"],
        )

    def test_window_ending_early_fails(self):
        self.assertEqual(
            check_subtitle_windows([(5000, 9000)], hexa_shots()),
            ["SUBTITLE_TIMING"],
        )

    def test_window_crossing_boundary_fails(self):
        self.assertEqual(
            check_subtitle_windows([(4000, 10000)], hexa_shots()),
            ["SUBTITLE_TIMING"],
        )

    def test_fifty_ms_misalignment_fails(self):
        windows = [(50, 5000), (5000, 10000)]
        self.assertEqual(check_subtitle_windows(windows, hexa_shots()), ["SUBTITLE_TIMING"])

    def test_end_drift_fails(self):
        windows = [(0, 5060)]
        self.assertEqual(check_subtitle_windows(windows, hexa_shots()), ["SUBTITLE_TIMING"])

    def test_too_many_windows_fail(self):
        windows = [(i * 5000, (i + 1) * 5000) for i in range(7)]
        self.assertEqual(check_subtitle_windows(windows, hexa_shots()), ["SUBTITLE_TIMING"])

    def test_tolerance_boundary_33ms_passes_34ms_fails(self):
        self.assertEqual(
            check_subtitle_windows([(5033, 10000)], hexa_shots()), []
        )
        self.assertEqual(
            check_subtitle_windows([(5034, 10000)], hexa_shots()),
            ["SUBTITLE_TIMING"],
        )

    def test_boundary_match_is_by_time_not_frame_alignment(self):
        # Shot boundary 5010 matches window (0, 5010) exactly; frame-alignment
        # of the shot itself is reported by check_shots, not by subtitle check.
        shots = [5010, 5000, 5000, 5000, 5000, 5000]
        self.assertEqual(
            check_subtitle_windows([(0, 5010)], shots, tolerance_ms=5),
            [],
        )
        self.assertIn("SHOT_FRAME_ALIGNMENT", check_shots(shots))

    def test_boundary_outside_tight_tolerance_fails(self):
        shots = [5010, 5000, 5000, 5000, 5000, 5000]
        self.assertEqual(
            check_subtitle_windows([(0, 5005)], shots, tolerance_ms=2),
            ["SUBTITLE_TIMING"],
        )


class AvJoinChecks(unittest.TestCase):
    def test_aligned_packets_pass(self):
        video = [0.0, 1.0, 5.0, 6.0]
        audio = [0.0, 1.0, 5.0, 6.0]
        self.assertEqual(check_av_joins(video, audio, [5000, 3000]), [])

    def test_boundary_33ms_offset_passes(self):
        video = [0.0, 5.0, 8.0]
        audio = [0.0, 5.033, 8.0]
        self.assertEqual(check_av_joins(video, audio, [5000, 3000]), [])
        self.assertEqual(check_av_joins(video, audio, [5000, 3000], tolerance_ms=33), [])

    def test_40ms_offset_fails(self):
        video = [0.0, 5.0, 8.0]
        audio = [0.0, 5.040, 8.0]
        self.assertEqual(
            check_av_joins(video, audio, [5000, 3000]),
            ["AV_JOIN_MISMATCH"],
        )

    def test_empty_video_pts_fails(self):
        self.assertEqual(check_av_joins([], [0.0, 5.0], [5000, 3000]), ["PTS_EMPTY"])

    def test_empty_audio_pts_fails(self):
        self.assertEqual(check_av_joins([0.0, 5.0], [], [5000, 3000]), ["PTS_EMPTY"])

    def test_single_shot_has_no_interior_join(self):
        self.assertEqual(check_av_joins([0.0, 4.0], [0.0, 4.2], [8000]), [])

    def test_start_and_end_are_not_joins(self):
        # Only interior join is 5.0s; mismatched packets at 0 and 8.0s are ignored.
        self.assertEqual(
            check_av_joins([0.0, 5.0, 8.0], [0.3, 5.0, 8.6], [5000, 3000]),
            [],
        )

    def test_second_join_mismatch_fails(self):
        video = [0.0, 5.0, 10.0, 12.0]
        audio = [0.0, 5.0, 10.05, 12.0]
        self.assertEqual(
            check_av_joins(video, audio, [5000, 5000, 2000]),
            ["AV_JOIN_MISMATCH"],
        )

    def test_mismatch_is_deduplicated(self):
        video = [0.0, 5.0, 10.0, 12.0]
        audio = [0.0, 5.05, 10.05, 12.0]
        self.assertEqual(
            check_av_joins(video, audio, [5000, 5000, 2000]),
            ["AV_JOIN_MISMATCH"],
        )

    def test_custom_tolerance_allows_40ms(self):
        video = [0.0, 5.0]
        audio = [0.0, 5.04]
        self.assertEqual(
            check_av_joins(video, audio, [5000, 3000], tolerance_ms=40),
            [],
        )

    def test_max_delta_helper_returns_max_across_joins(self):
        video = [0.0, 5.0, 10.0, 12.0]
        audio = [0.0, 5.04, 10.02, 12.0]
        self.assertAlmostEqual(
            max_av_join_delta_ms(video, audio, [5000, 5000, 2000]),
            40.0,
            places=6,
        )

    def test_max_delta_helper_none_without_joins_or_packets(self):
        self.assertIsNone(max_av_join_delta_ms([0.0], [0.0], [1000]))
        self.assertIsNone(max_av_join_delta_ms([], [0.0], [5000, 5000]))
        self.assertIsNone(max_av_join_delta_ms([0.0], [], [5000, 5000]))

    def test_violation_exit_mapping(self):
        self.assertEqual(VIOLATION_EXIT["AV_JOIN_MISMATCH"], 55)
        self.assertEqual(VIOLATION_EXIT["SUBTITLE_TIMING"], 55)
        self.assertEqual(VIOLATION_EXIT["SHOT_FRAME_ALIGNMENT"], 55)
        self.assertEqual(VIOLATION_EXIT["BLACKDETECT_FAILED"], 70)
        self.assertEqual(VIOLATION_EXIT["PROBE_FAILED"], 20)


class VerifyAggregation(unittest.TestCase):
    def test_valid_film_passes(self):
        report = verify(probe_payload(), packets(), packets(1407, 46.875), 30000, [])
        self.assertEqual(
            report,
            {"ok": True, "violations": [], "avJoinMaxDeltaMs": None},
        )

    def test_black_interval_fails(self):
        report = verify(probe_payload(), packets(), packets(10), 30000, [(1.0, 2.0)])
        self.assertFalse(report["ok"])
        self.assertIn("BLACK_FRAME", report["violations"])

    def test_short_black_interval_passes(self):
        report = verify(probe_payload(), packets(), packets(10), 30000, [(1.0, 1.02)])
        self.assertTrue(report["ok"])

    def test_stream_violation_propagates(self):
        report = verify(probe_payload(include_audio=False), packets(), [], 30000, [])
        self.assertFalse(report["ok"])
        self.assertIn("MISSING_AUDIO", report["violations"])

    def test_valid_shots_and_subtitles_pass(self):
        windows = [(i * 5000, (i + 1) * 5000) for i in range(6)]
        report = verify(
            probe_payload(),
            packets(),
            packets(1407, 46.875),
            30000,
            [],
            shot_durations_ms=hexa_shots(),
            subtitle_windows=windows,
        )
        self.assertTrue(report["ok"])
        self.assertEqual(report["violations"], [])
        self.assertAlmostEqual(report["avJoinMaxDeltaMs"], 10.6666667, places=3)

    def test_misaligned_audio_join_propagates(self):
        report = verify(
            probe_payload(),
            packets(),
            audio_packets_with_join_gap(),
            30000,
            [],
            shot_durations_ms=hexa_shots(),
            subtitle_windows=[(i * 5000, (i + 1) * 5000) for i in range(6)],
        )
        self.assertFalse(report["ok"])
        self.assertIn("AV_JOIN_MISMATCH", report["violations"])
        self.assertGreater(report["avJoinMaxDeltaMs"], TOLERANCE_MS)

    def test_av_join_not_checked_without_shots(self):
        report = verify(
            probe_payload(),
            packets(),
            audio_packets_with_join_gap(),
            30000,
            [],
        )
        self.assertTrue(report["ok"])
        self.assertIsNone(report["avJoinMaxDeltaMs"])

    def test_bad_shot_total_propagates(self):
        # 6 legal, frame-aligned shots totalling 29000ms vs expected 30000ms.
        shots = [5000, 5000, 5000, 5000, 5000, 4000]
        report = verify(
            probe_payload(),
            packets(),
            packets(1407, 46.875),
            30000,
            [],
            shot_durations_ms=shots,
        )
        self.assertEqual(report["violations"], ["SHOT_TOTAL_MISMATCH"])
        self.assertIsNotNone(report["avJoinMaxDeltaMs"])

    def test_bad_subtitle_timing_propagates(self):
        report = verify(
            probe_payload(),
            packets(),
            packets(1407, 46.875),
            30000,
            [],
            shot_durations_ms=hexa_shots(),
            subtitle_windows=[(50, 5000)],
        )
        self.assertIn("SUBTITLE_TIMING", report["violations"])


def _packet_stdout(selector):
    if selector == "v:0":
        return json.dumps({"packets": packets()})
    return json.dumps({"packets": packets(1407, 46.875)})


def make_fake_run(probe_rc=0, probe_stdout=None, black_rc=0, black_stderr="",
                  packet_rc=0, packet_stdout=None,
                  video_packet_stdout=None, audio_packet_stdout=None):
    """Build a subprocess.run replacement dispatching on the command line."""
    if probe_stdout is None:
        probe_stdout = json.dumps(probe_payload())
    calls = []

    def fake_run(cmd, **kwargs):
        calls.append(list(cmd))
        joined = " ".join(str(part) for part in cmd)
        if "blackdetect" in joined:
            return subprocess.CompletedProcess(cmd, black_rc, "", black_stderr)
        if "-show_packets" in cmd:
            selector = cmd[cmd.index("-select_streams") + 1]
            if packet_rc != 0:
                return subprocess.CompletedProcess(cmd, packet_rc, "", "probe error")
            if packet_stdout is not None:
                return subprocess.CompletedProcess(cmd, 0, packet_stdout, "")
            if selector == "v:0" and video_packet_stdout is not None:
                return subprocess.CompletedProcess(cmd, 0, video_packet_stdout, "")
            if selector == "a:0" and audio_packet_stdout is not None:
                return subprocess.CompletedProcess(cmd, 0, audio_packet_stdout, "")
            return subprocess.CompletedProcess(cmd, 0, _packet_stdout(selector), "")
        if "-show_streams" in cmd:
            return subprocess.CompletedProcess(cmd, probe_rc, probe_stdout, "")
        raise AssertionError(f"unexpected command: {cmd}")

    fake_run.calls = calls
    return fake_run


class CliFlow(unittest.TestCase):
    def run_cli(self, argv, fake_run):
        stdout = io.StringIO()
        stderr = io.StringIO()
        with mock.patch.object(verify_rendered_video.shutil, "which",
                               side_effect=lambda name: f"/fake/{name}"), \
                mock.patch.object(verify_rendered_video.subprocess, "run",
                                  side_effect=fake_run), \
                redirect_stdout(stdout), redirect_stderr(stderr):
            code = main(argv)
        payload = json.loads(stdout.getvalue()) if stdout.getvalue().strip() else None
        return code, payload

    def test_valid_film_returns_zero(self):
        fake_run = make_fake_run()
        code, payload = self.run_cli(["film.mp4", "30000"], fake_run)
        self.assertEqual(code, 0)
        self.assertEqual(
            payload,
            {"ok": True, "violations": [], "avJoinMaxDeltaMs": None, "gateMode": False},
        )

    def test_valid_film_with_shots_and_subtitles_returns_zero(self):
        windows = six_windows_csv()
        fake_run = make_fake_run()
        code, payload = self.run_cli(
            ["film.mp4", "30000", "--shot-durations-ms", SIX_SHOTS_CSV,
             "--subtitle-windows", windows],
            fake_run,
        )
        self.assertEqual(code, 0)
        self.assertTrue(payload["ok"])
        self.assertEqual(payload["violations"], [])
        self.assertFalse(payload["gateMode"])
        self.assertAlmostEqual(payload["avJoinMaxDeltaMs"], 10.6666667, places=3)
        black_cmd = next(cmd for cmd in fake_run.calls if "blackdetect" in " ".join(cmd))
        self.assertIn("blackdetect=d=0.0335:pix_th=0.10", black_cmd)

    def test_bad_shots_cli_reports_violation(self):
        fake_run = make_fake_run()
        code, payload = self.run_cli(
            ["film.mp4", "30000", "--shot-durations-ms", "5000,5000"],
            fake_run,
        )
        self.assertEqual(code, 55)
        self.assertIn("SHOT_COUNT", payload["violations"])
        self.assertFalse(payload["gateMode"])

    def test_probe_failure_returns_probe_failed(self):
        fake_run = make_fake_run(probe_rc=1)
        code, payload = self.run_cli(["film.mp4", "30000"], fake_run)
        self.assertEqual(code, EXIT_PROBE_FAILED)
        self.assertEqual(code, 20)
        self.assertEqual(
            payload,
            {"ok": False, "violations": ["PROBE_FAILED"], "gateMode": False},
        )

    def test_probe_invalid_json_returns_probe_failed(self):
        fake_run = make_fake_run(probe_stdout="not json")
        code, payload = self.run_cli(["film.mp4", "30000"], fake_run)
        self.assertEqual(code, EXIT_PROBE_FAILED)
        self.assertEqual(
            payload,
            {"ok": False, "violations": ["PROBE_FAILED"], "gateMode": False},
        )

    def test_packet_ffprobe_failure_returns_probe_failed(self):
        fake_run = make_fake_run(packet_rc=1)
        code, payload = self.run_cli(["film.mp4", "30000"], fake_run)
        self.assertEqual(code, EXIT_PROBE_FAILED)
        self.assertEqual(code, 20)
        self.assertEqual(
            payload,
            {"ok": False, "violations": ["PROBE_FAILED"], "gateMode": False},
        )

    def test_packet_ffprobe_invalid_json_returns_probe_failed(self):
        fake_run = make_fake_run(packet_stdout="{broken")
        code, payload = self.run_cli(["film.mp4", "30000"], fake_run)
        self.assertEqual(code, EXIT_PROBE_FAILED)
        self.assertEqual(
            payload,
            {"ok": False, "violations": ["PROBE_FAILED"], "gateMode": False},
        )

    def test_blackdetect_failure_returns_70(self):
        fake_run = make_fake_run(black_rc=1)
        code, payload = self.run_cli(["film.mp4", "30000"], fake_run)
        self.assertEqual(code, EXIT_BLACKDETECT_FAILED)
        self.assertEqual(code, 70)
        self.assertEqual(
            payload,
            {"ok": False, "violations": ["BLACKDETECT_FAILED"], "gateMode": False},
        )

    def test_blackdetect_reports_black_frame(self):
        fake_run = make_fake_run(
            black_stderr="[blackdetect @ 0] black_start:1.0 black_end:1.045 black_duration:0.045\n"
        )
        code, payload = self.run_cli(["film.mp4", "30000"], fake_run)
        self.assertEqual(code, 60)
        self.assertEqual(payload["violations"], ["BLACK_FRAME"])
        self.assertFalse(payload["gateMode"])

    def test_tool_missing_returns_10_with_gate_mode(self):
        argv = [
            "film.mp4", "30000", "--gate-mode",
            "--shot-durations-ms", SIX_SHOTS_CSV,
            "--subtitle-windows", six_windows_csv(),
        ]
        stdout = io.StringIO()
        stderr = io.StringIO()
        with mock.patch.object(verify_rendered_video.shutil, "which", return_value=None), \
                redirect_stdout(stdout), redirect_stderr(stderr):
            code = main(argv)
        self.assertEqual(code, 10)
        payload = json.loads(stdout.getvalue())
        self.assertEqual(
            payload,
            {"ok": False, "violations": ["TOOL_MISSING"], "gateMode": True},
        )

    def test_gate_mode_missing_both_inputs_is_structured_usage_error(self):
        fake_run = make_fake_run()
        code, payload = self.run_cli(["film.mp4", "30000", "--gate-mode"], fake_run)
        self.assertEqual(code, EXIT_USAGE)
        self.assertEqual(code, 2)
        self.assertEqual(fake_run.calls, [])
        self.assertFalse(payload["ok"])
        self.assertTrue(payload["gateMode"])
        self.assertIn("MISSING_GATE_INPUT", payload["violations"])
        self.assertEqual(
            payload["missing"],
            ["--shot-durations-ms", "--subtitle-windows"],
        )
        self.assertTrue(payload["error"])

    def test_gate_mode_missing_shot_durations_is_structured_usage_error(self):
        fake_run = make_fake_run()
        code, payload = self.run_cli(
            ["film.mp4", "30000", "--gate-mode", "--subtitle-windows", "0:5000"],
            fake_run,
        )
        self.assertEqual(code, 2)
        self.assertEqual(fake_run.calls, [])
        self.assertFalse(payload["ok"])
        self.assertTrue(payload["gateMode"])
        self.assertEqual(payload["missing"], ["--shot-durations-ms"])

    def test_gate_mode_missing_subtitle_windows_is_structured_usage_error(self):
        fake_run = make_fake_run()
        code, payload = self.run_cli(
            ["film.mp4", "30000", "--gate-mode",
             "--shot-durations-ms", SIX_SHOTS_CSV],
            fake_run,
        )
        self.assertEqual(code, 2)
        self.assertEqual(fake_run.calls, [])
        self.assertFalse(payload["ok"])
        self.assertTrue(payload["gateMode"])
        self.assertEqual(payload["missing"], ["--subtitle-windows"])

    def test_gate_mode_valid_inputs_returns_zero_with_gate_mode_true(self):
        fake_run = make_fake_run()
        code, payload = self.run_cli(
            ["film.mp4", "30000", "--gate-mode",
             "--shot-durations-ms", SIX_SHOTS_CSV,
             "--subtitle-windows", six_windows_csv()],
            fake_run,
        )
        self.assertEqual(code, 0)
        self.assertTrue(payload["ok"])
        self.assertEqual(payload["violations"], [])
        self.assertTrue(payload["gateMode"])
        self.assertAlmostEqual(payload["avJoinMaxDeltaMs"], 10.6666667, places=3)

    def test_gate_mode_invalid_shot_list_is_structured_usage_error(self):
        fake_run = make_fake_run()
        code, payload = self.run_cli(
            ["film.mp4", "30000", "--gate-mode",
             "--shot-durations-ms", "5000,abc",
             "--subtitle-windows", "0:5000"],
            fake_run,
        )
        self.assertEqual(code, 2)
        self.assertEqual(fake_run.calls, [])
        self.assertFalse(payload["ok"])
        self.assertTrue(payload["gateMode"])
        self.assertEqual(payload["violations"], ["INVALID_ARGUMENTS"])
        self.assertTrue(payload["error"])

    def test_gate_mode_invalid_subtitle_windows_is_structured_usage_error(self):
        fake_run = make_fake_run()
        code, payload = self.run_cli(
            ["film.mp4", "30000", "--gate-mode",
             "--shot-durations-ms", SIX_SHOTS_CSV,
             "--subtitle-windows", "0-5000"],
            fake_run,
        )
        self.assertEqual(code, 2)
        self.assertEqual(fake_run.calls, [])
        self.assertTrue(payload["gateMode"])
        self.assertEqual(payload["violations"], ["INVALID_ARGUMENTS"])

    def test_gate_mode_non_positive_duration_is_structured_usage_error(self):
        fake_run = make_fake_run()
        code, payload = self.run_cli(
            ["film.mp4", "0", "--gate-mode",
             "--shot-durations-ms", SIX_SHOTS_CSV,
             "--subtitle-windows", six_windows_csv()],
            fake_run,
        )
        self.assertEqual(code, 2)
        self.assertEqual(fake_run.calls, [])
        self.assertTrue(payload["gateMode"])
        self.assertEqual(payload["violations"], ["INVALID_EXPECTED_DURATION"])

    def test_gate_mode_av_join_mismatch_returns_55(self):
        audio_stdout = json.dumps({"packets": audio_packets_with_join_gap()})
        fake_run = make_fake_run(audio_packet_stdout=audio_stdout)
        code, payload = self.run_cli(
            ["film.mp4", "30000", "--gate-mode",
             "--shot-durations-ms", SIX_SHOTS_CSV,
             "--subtitle-windows", six_windows_csv()],
            fake_run,
        )
        self.assertEqual(code, 55)
        self.assertFalse(payload["ok"])
        self.assertTrue(payload["gateMode"])
        self.assertEqual(payload["violations"], ["AV_JOIN_MISMATCH"])
        self.assertGreater(payload["avJoinMaxDeltaMs"], TOLERANCE_MS)


class CliUsage(unittest.TestCase):
    def test_missing_arguments_returns_usage_code(self):
        self.assertEqual(main([]), 2)

    def test_non_positive_duration_returns_usage_code(self):
        self.assertEqual(main(["out.mp4", "0"]), 2)

    def test_subtitle_windows_without_shots_returns_usage_code(self):
        self.assertEqual(main(["out.mp4", "30000", "--subtitle-windows", "0:5000"]), EXIT_USAGE)
        self.assertEqual(main(["out.mp4", "30000", "--subtitle-windows", "0:5000"]), 2)

    def test_invalid_shot_list_returns_usage_code(self):
        self.assertEqual(main(["out.mp4", "30000", "--shot-durations-ms", "5000,abc"]), 2)
        self.assertEqual(main(["out.mp4", "30000", "--shot-durations-ms", "5000,,5000"]), 2)
        self.assertEqual(main(["out.mp4", "30000", "--shot-durations-ms", "5000,-5000"]), 2)

    def test_invalid_subtitle_window_list_returns_usage_code(self):
        self.assertEqual(
            main(["out.mp4", "30000", "--shot-durations-ms", "5000",
                  "--subtitle-windows", "0-5000"]),
            EXIT_USAGE,
        )
        self.assertEqual(
            main(["out.mp4", "30000", "--shot-durations-ms", "5000",
                  "--subtitle-windows", "5000:5000"]),
            EXIT_USAGE,
        )

    def test_help_returncode_zero(self):
        stdout = io.StringIO()
        with redirect_stdout(stdout):
            code = main(["--help"])
        self.assertEqual(code, 0)
        self.assertIn("usage", stdout.getvalue().lower())
        self.assertIn("--gate-mode", stdout.getvalue())

    def test_short_help_returncode_zero(self):
        stdout = io.StringIO()
        with redirect_stdout(stdout):
            code = main(["-h"])
        self.assertEqual(code, 0)


if __name__ == "__main__":
    unittest.main()
