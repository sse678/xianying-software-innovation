import contextlib
import hashlib
import io
import json
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

try:
    from check_model_manifest import check_manifest, main
except ImportError:
    check_manifest = None
    main = None


REQUIRED_FILES = {
    "CODE_LICENSE": "licenses/MobileCLIP-Code-MIT.txt",
    "MODEL_LICENSE": "licenses/Apple-ML-Research-Model-License.txt",
    "SOURCE_NOTICE": "notices/MobileCLIP-Source-Notice.txt",
    "DERIVATIVE_NOTICE": "notices/MobileCLIP-ONNX-Derivative-Notice.txt",
}


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def base_manifest(root: Path, model: Path):
    required_files = []
    roles = {
        "CODE_LICENSE": b"MIT License\nMobileCLIP code copyright Apple Inc.\n",
        "MODEL_LICENSE": b"Apple Machine Learning Research Model License\nResearch Purposes only.\n",
        "SOURCE_NOTICE": b"MobileCLIP-S0 official source and attribution notice.\n",
        "DERIVATIVE_NOTICE": b"Converted from PyTorch to ONNX with INT8 quantization.\n",
    }
    for role, relative in REQUIRED_FILES.items():
        path = root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        data = roles[role]
        path.write_bytes(data)
        required_files.append(
            {
                "role": role,
                "path": relative,
                "fileSize": len(data),
                "sha256": sha256(data),
            }
        )

    model.parent.mkdir(parents=True, exist_ok=True)
    model.write_bytes(b"fake-onnx-model-bytes")
    model_data = model.read_bytes()
    return {
        "schemaVersion": "1.0.0",
        "name": "MobileCLIP-S0",
        "version": "mobileclip-s0-onnx-int8",
        "fileName": model.name,
        "fileSize": len(model_data),
        "sha256": sha256(model_data),
        "sourceUrl": "https://huggingface.co/apple/MobileCLIP-S0",
        "sourceRevision": "a" * 40,
        "retrievedAtUtc": "2026-12-23T12:00:00.000Z",
        "codeLicense": "MIT",
        "weightLicense": "Apple Machine Learning Research Model License",
        "dataLicense": "NOT_DISTRIBUTED",
        "dataIncluded": False,
        "preprocessVersion": "mobileclip-s0-224-int8-v1",
        "derivativeType": "ONNX_CONVERSION_INT8_QUANTIZATION",
        "useScope": "NON_COMMERCIAL_ACADEMIC_RESEARCH",
        "licenseReview": {
            "reviewId": "G0-MCLIP-S0-20261223-01",
            "reviewedAtUtc": "2026-12-23T12:05:00.000Z",
            "licenseUrl": "https://github.com/apple-aiml-research/ml-mobileclip/blob/main/LICENSE_MODELS",
            "licenseRevision": "b" * 40,
            "rightsObserved": [
                "USE",
                "COPY",
                "MODIFY",
                "DISTRIBUTE_MODEL_DERIVATIVE",
            ],
            "conditions": [
                "INCLUDE_CODE_LICENSE",
                "INCLUDE_MODEL_LICENSE",
                "ATTRIBUTION",
                "IDENTIFY_DERIVATIVE",
            ],
            "conclusion": "APPROVED_RESEARCH_BETA",
        },
        "requiredFiles": required_files,
    }


def invoke(root: Path, manifest: Path, model: Path):
    stdout = io.StringIO()
    stderr = io.StringIO()
    with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
        code = main(
            [
                "--root",
                str(root),
                str(manifest),
                str(model),
            ]
        )
    output = json.loads(stdout.getvalue()) if stdout.getvalue().strip() else None
    return code, output, stderr.getvalue()


class ModelManifestTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name) / "repo"
        self.root.mkdir()
        (self.root / "models").mkdir()
        self.model = Path(self.temp.name) / "cache" / "mobileclip_s0.onnx"
        self.manifest_path = self.root / "models" / "local-manifest.json"
        self.manifest = base_manifest(self.root, self.model)

    def write_manifest(self, manifest=None, raw=None):
        if raw is None:
            raw = json.dumps(manifest or self.manifest, ensure_ascii=False, indent=2)
        self.manifest_path.write_text(raw, encoding="utf-8")

    def test_complete_research_review_returns_zero(self):
        self.write_manifest()
        code, output, stderr = invoke(self.root, self.manifest_path, self.model)
        self.assertEqual(code, 0)
        self.assertEqual(stderr, "")
        self.assertEqual(output["decision"], "APPROVED_RESEARCH_BETA")
        self.assertEqual(output["exitCode"], 0)
        self.assertEqual(output["issues"], [])
        self.assertEqual(
            output["manifestSha256"],
            sha256(self.manifest_path.read_bytes()),
        )

    def test_noncommercial_scope_never_approves_pending_review(self):
        self.manifest["licenseReview"]["conclusion"] = "PENDING_REVIEW"
        self.write_manifest()
        code, output, _ = invoke(self.root, self.manifest_path, self.model)
        self.assertEqual(code, 20)
        self.assertEqual(output["decision"], "LICENSE_BLOCKED")

    def test_blocked_or_incomplete_review_returns_license_blocked(self):
        cases = [
            lambda m: m["licenseReview"].update(conclusion="BLOCKED_LICENSE"),
            lambda m: m["licenseReview"].update(
                conclusion="APPROVED_RESEARCH_BETA",
                rightsObserved=["USE", "COPY"],
            ),
            lambda m: m["licenseReview"].update(
                conclusion="APPROVED_RESEARCH_BETA",
                conditions=["INCLUDE_MODEL_LICENSE"],
            ),
            lambda m: m["licenseReview"].pop("reviewedAtUtc"),
            lambda m: m["licenseReview"].pop("reviewId"),
        ]
        for mutate in cases:
            with self.subTest(case=str(mutate)):
                self.manifest = base_manifest(self.root, self.model)
                mutate(self.manifest)
                self.write_manifest()
                code, output, _ = invoke(self.root, self.manifest_path, self.model)
                self.assertEqual(code, 20)
                self.assertEqual(output["decision"], "LICENSE_BLOCKED")

    def test_missing_model_or_directory_returns_asset_missing(self):
        self.write_manifest()
        self.model.unlink()
        code, output, _ = invoke(self.root, self.manifest_path, self.model)
        self.assertEqual(code, 10)
        self.assertEqual(output["decision"], "ASSET_MISSING")

        self.model.mkdir()
        code, output, _ = invoke(self.root, self.manifest_path, self.model)
        self.assertEqual(code, 10)

    def test_invalid_manifest_returns_manifest_invalid(self):
        invalid_cases = [
            lambda m: m.update(extraField="secret-token"),
            lambda m: m.update(fileSize="not-an-integer"),
            lambda m: m.update(useScope="COMMERCIAL_PRODUCT"),
            lambda m: m.update(dataIncluded=True),
            lambda m: m.update(sourceRevision="short"),
            lambda m: m["requiredFiles"][0].update(path="../escape.txt"),
            lambda m: m["requiredFiles"][0].pop("role"),
            lambda m: m["licenseReview"].update(
                conclusion="AUTOMATIC_RESEARCH_APPROVAL"
            ),
        ]
        for mutate in invalid_cases:
            with self.subTest(case=str(mutate)):
                manifest = base_manifest(self.root, self.model)
                mutate(manifest)
                self.write_manifest(raw=json.dumps(manifest))
                code, output, _ = invoke(self.root, self.manifest_path, self.model)
                self.assertEqual(code, 30)
                self.assertEqual(output["decision"], "MANIFEST_INVALID")
                self.assertNotIn("secret-token", json.dumps(output))

        self.write_manifest(raw="{not-json}")
        code, output, _ = invoke(self.root, self.manifest_path, self.model)
        self.assertEqual(code, 30)
        self.assertEqual(output["decision"], "MANIFEST_INVALID")

    def test_each_required_file_missing_or_empty_returns_40(self):
        for role, relative in REQUIRED_FILES.items():
            for mode in ("missing", "empty"):
                with self.subTest(role=role, mode=mode):
                    self.manifest = base_manifest(self.root, self.model)
                    path = self.root / relative
                    if mode == "missing":
                        path.unlink()
                    else:
                        path.write_bytes(b"")
                    self.write_manifest()
                    code, output, _ = invoke(self.root, self.manifest_path, self.model)
                    self.assertEqual(code, 40)
                    self.assertEqual(output["decision"], "REQUIRED_FILE_MISSING")

    def test_wrong_role_for_required_path_returns_40(self):
        self.manifest["requiredFiles"][0]["role"] = "MODEL_LICENSE"
        self.write_manifest()
        code, output, _ = invoke(self.root, self.manifest_path, self.model)
        self.assertEqual(code, 40)
        self.assertEqual(output["decision"], "REQUIRED_FILE_MISSING")

    def test_model_size_and_hash_mismatch_return_50(self):
        self.write_manifest()
        original = self.model.read_bytes()
        self.model.write_bytes(original + b"x")
        code, output, _ = invoke(self.root, self.manifest_path, self.model)
        self.assertEqual(code, 50)

        self.manifest["fileSize"] = len(original)
        self.manifest["sha256"] = "0" * 64
        self.model.write_bytes(original)
        self.write_manifest()
        code, output, _ = invoke(self.root, self.manifest_path, self.model)
        self.assertEqual(code, 50)
        self.assertEqual(output["decision"], "INTEGRITY_MISMATCH")

    def test_each_required_file_size_or_hash_mismatch_returns_50(self):
        for index, (_, relative) in enumerate(REQUIRED_FILES.items()):
            for mode in ("size", "hash"):
                with self.subTest(relative=relative, mode=mode):
                    self.manifest = base_manifest(self.root, self.model)
                    path = self.root / relative
                    original = path.read_bytes()
                    if mode == "size":
                        path.write_bytes(original + b"x")
                    else:
                        self.manifest["requiredFiles"][index]["sha256"] = "1" * 64
                    self.write_manifest()
                    code, output, _ = invoke(self.root, self.manifest_path, self.model)
                    self.assertEqual(code, 50)
                    self.assertEqual(output["decision"], "INTEGRITY_MISMATCH")

    def test_exit_code_precedence_is_stable_and_all_issues_are_reported(self):
        self.manifest["licenseReview"]["conclusion"] = "BLOCKED_LICENSE"
        self.model.unlink()
        self.write_manifest()
        code, output, _ = invoke(self.root, self.manifest_path, self.model)
        self.assertEqual(code, 10)
        self.assertIn("ASSET_MISSING", {issue["code"] for issue in output["issues"]})
        self.assertIn("LICENSE_BLOCKED", {issue["code"] for issue in output["issues"]})

        self.manifest = base_manifest(self.root, self.model)
        self.manifest["licenseReview"]["conclusion"] = "BLOCKED_LICENSE"
        (self.root / REQUIRED_FILES["MODEL_LICENSE"]).unlink()
        self.write_manifest()
        code, output, _ = invoke(self.root, self.manifest_path, self.model)
        self.assertEqual(code, 40)
        self.assertIn(
            "REQUIRED_FILE_MISSING",
            {issue["code"] for issue in output["issues"]},
        )
        self.assertIn("LICENSE_BLOCKED", {issue["code"] for issue in output["issues"]})

    def test_cli_usage_error_returns_two(self):
        self.write_manifest()
        stdout = io.StringIO()
        stderr = io.StringIO()
        with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            code = main(["only-one-argument"])
        self.assertEqual(code, 2)
        self.assertEqual(stdout.getvalue(), "")


if __name__ == "__main__":
    unittest.main()
