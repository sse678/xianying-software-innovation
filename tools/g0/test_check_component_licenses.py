"""Tests for tools/g0/check_component_licenses.py (Q0-05 / Q0-10)."""

from __future__ import annotations

import json
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO / "tools" / "g0"))

import check_component_licenses as checker  # noqa: E402


class CheckComponentLicensesTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="q0-lic-"))
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.repo = self.tmp / "repo"
        self.repo.mkdir()
        inv = json.loads((REPO / "licenses/component-inventory.json").read_text(encoding="utf-8"))
        (self.repo / "licenses").mkdir()
        (self.repo / "notices").mkdir()
        shutil.copy2(REPO / "licenses/Apache-2.0.txt", self.repo / "licenses/Apache-2.0.txt")
        shutil.copy2(REPO / "licenses/MIT.txt", self.repo / "licenses/MIT.txt")
        for rel in inv["modelLicensesAndNotices"]:
            shutil.copy2(REPO / rel, self.repo / rel)
        # small two-component snapshot subset
        subset = {
            "schemaVersion": "1.0.0",
            "licenseTexts": inv["licenseTexts"],
            "modelLicensesAndNotices": inv["modelLicensesAndNotices"],
            "components": {
                "com.microsoft.onnxruntime:onnxruntime-android": inv["components"]["com.microsoft.onnxruntime:onnxruntime-android"],
                "androidx.core:core": inv["components"]["androidx.core:core"],
            },
        }
        self.inv_path = self.repo / "licenses/component-inventory.json"
        self.inv_path.write_text(json.dumps(subset, indent=2), encoding="utf-8")
        self.snap_path = self.repo / "docs/q0/runtime-dependencies.txt"
        self.snap_path.parent.mkdir(parents=True)
        self.snap_path.write_text(
            "# snapshot\nandroidx.core:core:1.15.0\ncom.microsoft.onnxruntime:onnxruntime-android:1.20.0\n",
            encoding="utf-8",
        )
        self.subset_inv = subset

    def run_verify(self, apk=None):
        return checker.verify(self.repo, self.inv_path, self.snap_path, apk)

    def codes(self, report):
        return {i["code"] for i in report["issues"]}

    def test_real_repo_passes(self):
        report = checker.verify(
            REPO,
            REPO / "licenses/component-inventory.json",
            REPO / "docs/q0/runtime-dependencies.txt",
            None,
        )
        self.assertEqual(report["status"], "VERIFIED", report["issues"])
        self.assertEqual(report["coordinateCount"], 142)
        self.assertEqual(report["issues"], [])

    def test_subset_fixture_passes(self):
        report = self.run_verify()
        self.assertEqual(report["status"], "VERIFIED")
        self.assertEqual(report["coordinateCount"], 2)

    def test_unmapped_component_rejected(self):
        self.snap_path.write_text("androidx.core:core:1.15.0\nnew.group:unknown-lib:1.0.0\n", encoding="utf-8")
        self.assertIn("COMPONENT_UNMAPPED", self.codes(self.run_verify()))

    def test_unrecorded_version_rejected(self):
        self.snap_path.write_text("androidx.core:core:9.9.9\ncom.microsoft.onnxruntime:onnxruntime-android:1.20.0\n", encoding="utf-8")
        self.assertIn("COMPONENT_VERSION_MISMATCH", self.codes(self.run_verify()))

    def test_stale_inventory_component_rejected(self):
        self.snap_path.write_text("androidx.core:core:1.15.0\n", encoding="utf-8")
        self.assertIn("COMPONENT_NOT_IN_SNAPSHOT", self.codes(self.run_verify()))

    def test_tampered_license_text_hash_rejected(self):
        (self.repo / "licenses/MIT.txt").write_text("changed", encoding="utf-8")
        self.assertIn("LICENSE_HASH_MISMATCH", self.codes(self.run_verify()))

    def test_nonstandard_license_text_rejected(self):
        inv = self.subset_inv
        bad = self.repo / "licenses/Fake-Apache.txt"
        bad.write_text("not a license at all", encoding="utf-8")
        inv["licenseTexts"]["Apache-2.0"] = {
            "path": "licenses/Fake-Apache.txt",
            "sha256": checker.sha256_bytes(bad.read_bytes()),
        }
        self.inv_path.write_text(json.dumps(inv), encoding="utf-8")
        self.assertIn("LICENSE_TEXT_NONSTANDARD", self.codes(self.run_verify()))

    def test_missing_model_license_rejected(self):
        (self.repo / "notices/MobileCLIP-Source-Notice.txt").unlink()
        self.assertIn("MODEL_LICENSE_MISSING", self.codes(self.run_verify()))

    def test_apk_with_bundled_licenses_passes(self):
        apk = self.repo / "app.apk"
        with zipfile.ZipFile(apk, "w") as zf:
            for rel, entry in checker.MODEL_APK_PATHS.items():
                zf.writestr(entry, (self.repo / rel).read_bytes())
            zf.writestr("assets/mobileclip/licenses/Apache-2.0.txt", (self.repo / "licenses/Apache-2.0.txt").read_bytes())
            zf.writestr("assets/mobileclip/licenses/MIT.txt", (self.repo / "licenses/MIT.txt").read_bytes())
        self.assertEqual(self.run_verify(apk)["status"], "VERIFIED")

    def test_apk_missing_component_license_rejected(self):
        apk = self.repo / "app.apk"
        with zipfile.ZipFile(apk, "w") as zf:
            for rel, entry in checker.MODEL_APK_PATHS.items():
                zf.writestr(entry, (self.repo / rel).read_bytes())
        report = self.run_verify(apk)
        self.assertEqual(report["status"], "INVALID")
        self.assertIn("APK_COMPONENT_LICENSE_MISSING", self.codes(report))

    def test_cli_exit_codes_and_help(self):
        base = [
            "--repo-root", str(self.repo),
            "--snapshot", str(self.snap_path),
            "--inventory", str(self.inv_path),
        ]
        import contextlib, io
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(checker.main(base + ["--summary-out", str(self.repo / "out/summary.json")]), 0)
            self.assertTrue((self.repo / "out/summary.json").is_file())
            self.snap_path.write_text("bad.coordinate\n", encoding="utf-8")
            self.assertEqual(checker.main(base + ["--summary-out", str(self.repo / "out/summary2.json")]), 1)
        self.assertFalse((self.repo / "out/summary2.json").exists())
        proc = subprocess.run(
            [sys.executable, str(REPO / "tools/g0/check_component_licenses.py"), "--help"],
            capture_output=True, text=True, check=False,
        )
        self.assertEqual(proc.returncode, 0)

    def test_current_debug_apk_passes_apk_mode(self):
        apk = REPO / "android/app/build/outputs/apk/debug/app-debug.apk"
        if not apk.is_file():
            self.skipTest("debug APK not built locally yet")
        report = checker.verify(REPO, REPO / "licenses/component-inventory.json", REPO / "docs/q0/runtime-dependencies.txt", apk)
        self.assertEqual(report["status"], "VERIFIED", report["issues"])


if __name__ == "__main__":
    unittest.main()
