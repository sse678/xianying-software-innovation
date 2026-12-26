import hashlib
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
sys.path.insert(0, str(HERE))

try:
    from check_input_manifests import validate_input_manifests
except ImportError:
    validate_input_manifests = None


MODEL_SHA = "a" * 64
FIXTURE_PATH = REPO / "fixtures" / "g0" / "manifest.json"


def sha256_text(value: str) -> str:
    return hashlib.sha256(value.encode("utf-8")).hexdigest()


def devices():
    return {
        "schemaVersion": "1.0.0",
        "modelAssetSha256": MODEL_SHA,
        "fixtureManifestSha256": hashlib.sha256(FIXTURE_PATH.read_bytes()).hexdigest(),
        "devices": [
            {
                "slot": "D1",
                "status": "REGISTERED",
                "model": "Synthetic API29 Device",
                "soc": "Synthetic-SoC-A",
                "ramGb": 6,
                "androidRelease": "10",
                "sdk": 29,
                "buildFingerprintSha256": "b" * 64,
                "refreshRateHz": 60,
                "installationIdHash": "c" * 64,
            },
            {
                "slot": "D2",
                "status": "REGISTERED",
                "model": "Synthetic API34 Device",
                "soc": "Synthetic-SoC-B",
                "ramGb": 8,
                "androidRelease": "14",
                "sdk": 34,
                "buildFingerprintSha256": "d" * 64,
                "refreshRateHz": 60,
                "installationIdHash": "e" * 64,
            },
        ],
    }


def corpus():
    assets = []
    for index in range(520):
        kind = "PHOTO" if index < 500 else "VIDEO"
        asset_id = f"asset-{index + 1:04d}"
        assets.append(
            {
                "assetId": asset_id,
                "kind": kind,
                "sha256": sha256_text(asset_id),
                "width": 1080 if kind == "PHOTO" else 720,
                "height": 1920 if kind == "PHOTO" else 1280,
                "durationMs": None if kind == "PHOTO" else 5000,
                "dateAvailable": True,
                "locationAvailable": index % 2 == 0,
                "authorizationId": f"AUTH-{index + 1:04d}",
            }
        )
    canonical = json.dumps(assets, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return {
        "schemaVersion": "1.0.0",
        "corpusId": "C1",
        "status": "REGISTERED",
        "modelAssetSha256": MODEL_SHA,
        "fixtureManifestSha256": hashlib.sha256(FIXTURE_PATH.read_bytes()).hexdigest(),
        "corpusSha256": hashlib.sha256(canonical.encode("utf-8")).hexdigest(),
        "assets": assets,
    }


class InputManifestTests(unittest.TestCase):
    def validate(self, device_data=None, corpus_data=None):
        return validate_input_manifests(
            device_data or devices(),
            corpus_data or corpus(),
            FIXTURE_PATH,
        )

    def test_complete_anonymous_manifests_pass(self):
        result = self.validate()
        self.assertTrue(result["valid"], result)
        self.assertEqual(result["issues"], [])
        self.assertEqual(result["counts"], {"photos": 500, "videos": 20, "total": 520})

    def test_duplicate_or_missing_device_slots_fail(self):
        data = devices()
        data["devices"][1]["slot"] = "D1"
        result = self.validate(device_data=data)
        self.assertFalse(result["valid"])
        self.assertIn("DEVICE_SLOT_INVALID", {x["code"] for x in result["issues"]})

        data = devices()
        data["devices"].pop()
        result = self.validate(device_data=data)
        self.assertFalse(result["valid"])

    def test_missing_model_or_fixture_hash_fails(self):
        data = devices()
        data.pop("modelAssetSha256")
        result = self.validate(device_data=data)
        self.assertFalse(result["valid"])
        self.assertIn("HASH_MISSING_OR_INVALID", {x["code"] for x in result["issues"]})

        data = corpus()
        data["fixtureManifestSha256"] = "0" * 64
        result = self.validate(corpus_data=data)
        self.assertFalse(result["valid"])
        self.assertIn("CROSS_MANIFEST_MISMATCH", {x["code"] for x in result["issues"]})

    def test_corpus_counts_and_unique_ids(self):
        data = corpus()
        data["assets"][-1]["kind"] = "PHOTO"
        data["assets"][1]["assetId"] = data["assets"][0]["assetId"]
        data["corpusSha256"] = "0" * 64
        result = self.validate(corpus_data=data)
        codes = {x["code"] for x in result["issues"]}
        self.assertIn("CORPUS_COUNTS_INVALID", codes)
        self.assertIn("ASSET_ID_DUPLICATE", codes)
        self.assertIn("CORPUS_HASH_MISMATCH", codes)

    def test_private_paths_and_real_filenames_fail(self):
        data = corpus()
        data["assets"][0]["assetId"] = r"C:\Users\member\IMG_1234.JPG"
        data["assets"][1]["sourceFileName"] = "IMG_5678.JPG"
        result = self.validate(corpus_data=data)
        codes = {x["code"] for x in result["issues"]}
        self.assertIn("PRIVATE_OR_UNKNOWN_FIELD", codes)
        self.assertIn("PRIVATE_PATH_OR_FILENAME", codes)
        self.assertNotIn("member", json.dumps(result))


class InputManifestCliTests(unittest.TestCase):
    SCRIPT = HERE / "check_input_manifests.py"

    def run_cli(self, device_path, corpus_path, fixture_path=FIXTURE_PATH):
        return subprocess.run(
            [sys.executable, str(self.SCRIPT), str(device_path), str(corpus_path),
             str(fixture_path)],
            capture_output=True,
            text=True,
            encoding="utf-8",
        )

    def test_cli_exits_zero_for_valid_manifests(self):
        with tempfile.TemporaryDirectory() as tmp:
            device_path = Path(tmp) / "device-manifest.json"
            corpus_path = Path(tmp) / "corpus-manifest.json"
            device_path.write_text(json.dumps(devices(), ensure_ascii=False), encoding="utf-8")
            corpus_path.write_text(json.dumps(corpus(), ensure_ascii=False), encoding="utf-8")
            proc = self.run_cli(device_path, corpus_path)
            self.assertEqual(proc.returncode, 0, proc.stderr)
            payload = json.loads(proc.stdout)
            self.assertTrue(payload["valid"])
            self.assertEqual(payload["issues"], [])
            self.assertEqual(payload["counts"], {"photos": 500, "videos": 20, "total": 520})

    def test_cli_exits_one_for_invalid_manifests(self):
        with tempfile.TemporaryDirectory() as tmp:
            device_path = Path(tmp) / "device-manifest.json"
            corpus_path = Path(tmp) / "corpus-manifest.json"
            device_path.write_text(json.dumps(devices(), ensure_ascii=False), encoding="utf-8")
            broken = corpus()
            broken["corpusSha256"] = "0" * 64
            corpus_path.write_text(json.dumps(broken, ensure_ascii=False), encoding="utf-8")
            proc = self.run_cli(device_path, corpus_path)
            self.assertEqual(proc.returncode, 1, proc.stderr)
            payload = json.loads(proc.stdout)
            self.assertFalse(payload["valid"])
            self.assertIn("CORPUS_HASH_MISMATCH", {x["code"] for x in payload["issues"]})

    def test_cli_exits_two_for_unreadable_input(self):
        with tempfile.TemporaryDirectory() as tmp:
            device_path = Path(tmp) / "missing-device.json"
            corpus_path = Path(tmp) / "corpus-manifest.json"
            corpus_path.write_text(json.dumps(corpus(), ensure_ascii=False), encoding="utf-8")
            proc = self.run_cli(device_path, corpus_path)
            self.assertEqual(proc.returncode, 2)
            self.assertEqual(proc.stdout, "")
            error = json.loads(proc.stderr)
            self.assertEqual(error["code"], "CLI_ERROR")


if __name__ == "__main__":
    unittest.main()
