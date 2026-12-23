import hashlib
import json
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
sys.path.insert(0, str(HERE))

try:
    from generate_sync_fixture import generate_fixtures
    from check_media_fixture import check_fixture, main
except ImportError:
    generate_fixtures = None
    check_fixture = None
    main = None


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


class FixtureManifestTests(unittest.TestCase):
    def test_generation_is_byte_deterministic(self):
        with tempfile.TemporaryDirectory() as tmp:
            first = Path(tmp) / "first"
            second = Path(tmp) / "second"
            first_manifest = generate_fixtures(first)
            second_manifest = generate_fixtures(second)

        self.assertEqual(first_manifest, second_manifest)
        self.assertEqual(
            set(first_manifest["fixtures"]),
            {"sync_markers.mp4", "normalization_source.mp4"},
        )

    def test_checked_in_manifest_matches_files_and_hashes(self):
        fixture_dir = REPO / "fixtures" / "g0"
        manifest = json.loads((fixture_dir / "manifest.json").read_text(encoding="utf-8"))

        for name, expected in manifest["fixtures"].items():
            with self.subTest(name=name):
                path = fixture_dir / name
                self.assertTrue(path.is_file())
                self.assertEqual(path.stat().st_size, expected["fileSize"])
                self.assertEqual(sha256(path), expected["sha256"])

    def test_checker_accepts_checked_in_fixtures(self):
        fixture_dir = REPO / "fixtures" / "g0"
        for name in ("sync_markers.mp4", "normalization_source.mp4"):
            with self.subTest(name=name):
                result = check_fixture(fixture_dir / name)
                self.assertTrue(result["valid"], result)
                self.assertEqual(result["issues"], [])

    def test_checker_rejects_corrupt_fixture(self):
        fixture_dir = REPO / "fixtures" / "g0"
        raw = bytearray((fixture_dir / "sync_markers.mp4").read_bytes())
        raw[len(raw) // 2] ^= 0xFF
        with tempfile.TemporaryDirectory() as tmp:
            broken = Path(tmp) / "sync_markers.mp4"
            broken.write_bytes(raw)
            (Path(tmp) / "manifest.json").write_bytes(
                (fixture_dir / "manifest.json").read_bytes()
            )
            result = check_fixture(broken)
        self.assertFalse(result["valid"])
        self.assertIn("INTEGRITY_OR_DECODE_ERROR", {x["code"] for x in result["issues"]})

    def test_cli_returns_zero_for_valid_fixture(self):
        import contextlib
        import io

        path = REPO / "fixtures" / "g0" / "sync_markers.mp4"
        stdout = io.StringIO()
        stderr = io.StringIO()
        with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            code = main([str(path)])
        self.assertEqual(code, 0)
        self.assertEqual(json.loads(stdout.getvalue())["valid"], True)


if __name__ == "__main__":
    unittest.main()
