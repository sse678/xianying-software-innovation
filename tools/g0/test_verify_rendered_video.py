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
        MIN_BLACK_S,
        TOLERANCE_MS,
        check_duration,
        check_pts,
        check_shots,
        check_streams,
        check_subtitle_windows,
        main,
        parse_blackdetect,
        verify,
    )
except ImportError:
    verify_rendered_video = None
    EXIT_BLACKDETECT_FAILED = None
    EXIT_PROBE_FAILED = None
    EXIT_USAGE = None
    MIN_BLACK_S = None
    TOLERANCE_MS = None
    check_duration = None
    check_pts = None
    check_shots = None
    check_streams = None
    check_subtitle_windows = None
    main = None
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


def hexa_shots(duration=5000):
    return [duration] * 6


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
        self.assertEqual(TOLERANCE_MS, 33)

    def test_exact_duration_passes(self):
        self.assertEqual(check_duration(probe_payload(), 30000), [])

    def test_within_tolerance_passes(self):
        # 30ms error <= 33ms (one frame at 30fps) passes.
        self.assertEqual(check_duration(probe_payload(duration="30.030000"), 30000), [])

    def test_just_over_one_frame_fails(self):
        # 40ms error > one frame must fail.
        self.assertIn(
            "DURATION_MISMATCH",
            check_duration(probe_payload(duration="30.040000"), 30000),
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
        self.assertAlmostEqual(MIN_BLACK_S, 0.034, places=6)
        self.assertIn("d=0.034", verify_rendered_video.BLACKDETECT_FILTER)

    def test_one_frame_black_interval_fails(self):
        report = verify(probe_payload(), packets(), packets(10), 30000, [(1.0, 1.05)])
        self.assertIn("BLACK_FRAME", report["violations"])

    def test_sub_frame_black_interval_passes(self):
        report = verify(probe_payload(), packets(), packets(10), 30000, [(1.0, 1.02)])
        self.assertEqual(report, {"ok": True, "violations": []})


class ShotPlanChecks(unittest.TestCase):
    def test_six_legal_shots_pass(self):
        self.assertEqual(check_shots(hexa_shots()), [])

    def test_twelve_legal_shots_pass(self):
        self.assertEqual(check_shots([2500] * 12), [])

    def test_six_full_second_shots_pass(self):
        self.assertEqual(check_shots([1000] * 6), [])

    def test_six_max_length_shots_pass(self):
        self.assertEqual(check_shots([8000] * 6), [])

    def test_five_shots_fail_count(self):
        self.assertIn("SHOT_COUNT", check_shots([5000] * 5))

    def test_thirteen_shots_fail_count(self):
        self.assertIn("SHOT_COUNT", check_shots([2500] * 13))

    def test_too_short_shot_fails_duration(self):
        self.assertIn("SHOT_DURATION", check_shots([900, 5000, 5000, 5000, 5000, 5000]))

    def test_too_long_shot_fails_duration(self):
        self.assertIn("SHOT_DURATION", check_shots([8001, 5000, 5000, 5000, 5000, 5000]))

    def test_1510_and_1520ms_round_within_default_tolerance(self):
        self.assertEqual(check_shots([1510] * 6), [])
        self.assertEqual(check_shots([1520] * 6), [])

    def test_1540ms_half_frame_rounding_stays_within_default_tolerance(self):
        # 1540ms rounds to 1533.33ms (46 frames): deviation 6.67ms, and the
        # maximum round-to-nearest deviation is half a frame (~16.67ms), which
        # never exceeds the 33ms default. The alignment gate needs a tighter
        # tolerance to trip.
        self.assertEqual(check_shots([1540] * 6), [])
        self.assertIn("SHOT_FRAME_ALIGNMENT", check_shots([1540] * 6, tolerance_ms=5))

    def test_1520ms_fails_with_tight_tolerance(self):
        # 1520ms -> 45.6 frames -> rounds to 46 (1533.33ms), deviation 13.33ms.
        self.assertIn("SHOT_FRAME_ALIGNMENT", check_shots([1520] * 6, tolerance_ms=10))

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

    def test_fifty_ms_misalignment_fails(self):
        windows = [(50, 5000), (5000, 10000)]
        self.assertEqual(check_subtitle_windows(windows, hexa_shots()), ["SUBTITLE_TIMING"])

    def test_end_drift_fails(self):
        windows = [(0, 5060)]
        self.assertEqual(check_subtitle_windows(windows, hexa_shots()), ["SUBTITLE_TIMING"])

    def test_too_many_windows_fail(self):
        windows = [(i * 5000, (i + 1) * 5000) for i in range(7)]
        self.assertEqual(check_subtitle_windows(windows, hexa_shots()), ["SUBTITLE_TIMING"])

    def test_boundary_match_but_not_frame_aligned_fails(self):
        # Shot boundary 5010 matches the window exactly, but 5010ms is 10ms
        # off the nearest frame boundary (5000ms); with a 5ms tolerance only
        # the frame-alignment rule can fire.
        shots = [5010, 5000, 5000, 5000, 5000, 5000]
        self.assertEqual(
            check_subtitle_windows([(0, 5010)], shots, tolerance_ms=5),
            ["SUBTITLE_TIMING"],
        )


class VerifyAggregation(unittest.TestCase):
    def test_valid_film_passes(self):
        report = verify(probe_payload(), packets(), packets(1407, 46.875), 30000, [])
        self.assertTrue(report["ok"])
        self.assertEqual(report["violations"], [])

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
        self.assertEqual(report, {"ok": True, "violations": []})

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
                  packet_rc=0, packet_stdout=None):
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
        self.assertEqual(payload, {"ok": True, "violations": []})

    def test_valid_film_with_shots_and_subtitles_returns_zero(self):
        windows = ",".join(f"{i * 5000}:{(i + 1) * 5000}" for i in range(6))
        fake_run = make_fake_run()
        code, payload = self.run_cli(
            ["film.mp4", "30000", "--shot-durations-ms", "5000,5000,5000,5000,5000,5000",
             "--subtitle-windows", windows],
            fake_run,
        )
        self.assertEqual(code, 0)
        self.assertEqual(payload, {"ok": True, "violations": []})
        black_cmd = next(cmd for cmd in fake_run.calls if "blackdetect" in " ".join(cmd))
        self.assertIn("blackdetect=d=0.034:pix_th=0.10", black_cmd)

    def test_bad_shots_cli_reports_violation(self):
        fake_run = make_fake_run()
        code, payload = self.run_cli(
            ["film.mp4", "30000", "--shot-durations-ms", "5000,5000"],
            fake_run,
        )
        self.assertEqual(code, 55)
        self.assertIn("SHOT_COUNT", payload["violations"])

    def test_probe_failure_returns_probe_failed(self):
        fake_run = make_fake_run(probe_rc=1)
        code, payload = self.run_cli(["film.mp4", "30000"], fake_run)
        self.assertEqual(code, EXIT_PROBE_FAILED)
        self.assertEqual(code, 20)
        self.assertEqual(payload, {"ok": False, "violations": ["PROBE_FAILED"]})

    def test_probe_invalid_json_returns_probe_failed(self):
        fake_run = make_fake_run(probe_stdout="not json")
        code, payload = self.run_cli(["film.mp4", "30000"], fake_run)
        self.assertEqual(code, EXIT_PROBE_FAILED)
        self.assertEqual(payload, {"ok": False, "violations": ["PROBE_FAILED"]})

    def test_packet_ffprobe_failure_returns_probe_failed(self):
        fake_run = make_fake_run(packet_rc=1)
        code, payload = self.run_cli(["film.mp4", "30000"], fake_run)
        self.assertEqual(code, EXIT_PROBE_FAILED)
        self.assertEqual(code, 20)
        self.assertEqual(payload, {"ok": False, "violations": ["PROBE_FAILED"]})

    def test_packet_ffprobe_invalid_json_returns_probe_failed(self):
        fake_run = make_fake_run(packet_stdout="{broken")
        code, payload = self.run_cli(["film.mp4", "30000"], fake_run)
        self.assertEqual(code, EXIT_PROBE_FAILED)
        self.assertEqual(payload, {"ok": False, "violations": ["PROBE_FAILED"]})

    def test_blackdetect_failure_returns_70(self):
        fake_run = make_fake_run(black_rc=1)
        code, payload = self.run_cli(["film.mp4", "30000"], fake_run)
        self.assertEqual(code, EXIT_BLACKDETECT_FAILED)
        self.assertEqual(code, 70)
        self.assertEqual(payload, {"ok": False, "violations": ["BLACKDETECT_FAILED"]})

    def test_blackdetect_reports_black_frame(self):
        fake_run = make_fake_run(
            black_stderr="[blackdetect @ 0] black_start:1.0 black_end:1.05 black_duration:0.05\n"
        )
        code, payload = self.run_cli(["film.mp4", "30000"], fake_run)
        self.assertEqual(code, 60)
        self.assertEqual(payload["violations"], ["BLACK_FRAME"])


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


if __name__ == "__main__":
    unittest.main()
