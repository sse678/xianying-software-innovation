import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

try:
    from verify_rendered_video import (
        check_duration,
        check_pts,
        check_streams,
        main,
        parse_blackdetect,
        verify,
    )
except ImportError:
    check_duration = None
    check_pts = None
    check_streams = None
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
    def test_exact_duration_passes(self):
        self.assertEqual(check_duration(probe_payload(), 30000), [])

    def test_within_tolerance_passes(self):
        self.assertEqual(check_duration(probe_payload(duration="30.150000"), 30000), [])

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


class BlackFrameChecks(unittest.TestCase):
    def test_parses_intervals(self):
        intervals = parse_blackdetect(BLACKDETECT_STDERR)
        self.assertEqual(intervals, [(0.0, 0.5), (12.2, 13.0)])

    def test_no_black_returns_empty(self):
        self.assertEqual(parse_blackdetect("frame= 900 fps=0.0"), [])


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
        report = verify(probe_payload(), packets(), packets(10), 30000, [(1.0, 1.2)])
        self.assertTrue(report["ok"])

    def test_stream_violation_propagates(self):
        report = verify(probe_payload(include_audio=False), packets(), [], 30000, [])
        self.assertFalse(report["ok"])
        self.assertIn("MISSING_AUDIO", report["violations"])


class CliUsage(unittest.TestCase):
    def test_missing_arguments_returns_usage_code(self):
        self.assertEqual(main([]), 2)

    def test_non_positive_duration_returns_usage_code(self):
        self.assertEqual(main(["out.mp4", "0"]), 2)


if __name__ == "__main__":
    unittest.main()
