"""Structural assertions for Q0-07 tag-release blocking in .github/workflows/beta.yml."""

from __future__ import annotations

import unittest
from pathlib import Path

import yaml

REPO = Path(__file__).resolve().parents[2]


class BetaWorkflowGateTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.doc = yaml.safe_load((REPO / ".github/workflows/beta.yml").read_text(encoding="utf-8"))
        # PyYAML parses bare `on:` key as boolean True
        cls.triggers = cls.doc.get("on", cls.doc.get(True, {}))
        cls.jobs = cls.doc["jobs"]

    def test_tag_push_triggers_workflow(self):
        push = self.triggers.get("push", {})
        self.assertIn("v*", push.get("tags", []))

    def test_release_job_needs_beta_release_gate_and_only_runs_on_tags(self):
        self.assertIn("create-tag-release", self.jobs)
        job = self.jobs["create-tag-release"]
        self.assertEqual(job["needs"], "beta-release-gate")
        self.assertIn("refs/tags/v", job["if"])

    def test_beta_release_gate_propagates_nonzero_and_requires_summary_file(self):
        gate = self.jobs["beta-release-gate"]
        self.assertIn("beta-evidence-unit", gate["needs"])
        run_texts = "\n".join(step.get("run", "") for step in gate["steps"])
        self.assertIn("verify_beta_evidence.py", run_texts)
        self.assertIn("exit $LASTEXITCODE", run_texts)
        self.assertIn("beta-summary.json", run_texts)
        self.assertIn("BETA_EVIDENCE_HOST_DIR", run_texts)

    def test_release_job_uses_minimal_explicit_permissions(self):
        gate = self.jobs["create-tag-release"]
        self.assertEqual(gate["permissions"], {"contents": "write"})


if __name__ == "__main__":
    unittest.main()
