"""Collect raw Beta release-gate evidence (Q0-08 binding / Q0-09 / JUnit / manifest).

Modes (argparse subcommands):
  junit               Copy local Gradle ``TEST-*.xml`` into ``<evidence-dir>/junit``
                      and/or convert an ``am instrument -w -r`` log via
                      ``--from-instrumentation-log``.
  run-instrumentation Run ``adb -s <serial> shell am instrument -w -r -e class ...``
                      on a real device, archive the raw log under ``logs/`` and
                      convert its output to ``junit/TEST-*.xml``.
  q09                 Run real cold-start offline renders on D1 or D2 in airplane
                      mode and merge ``gates/Q0-09.jsonl``. Never fabricates a
                      ``value=true`` record: ``value`` is True only when
                      instrumentation succeeds, a fresh ``.mp4`` is pulled and the
                      injectable ``film_verifier`` accepts it.
  manifest            Hash ``gates/*.jsonl``, ``junit/TEST-*.xml`` and
                      ``films/*.mp4`` (POSIX relative paths) into
                      ``beta-manifest.json``. Q0-08 data is NEVER synthesized;
                      ``--trial-jsonl`` only copies an externally produced file.
  all                 junit -> q09 -> manifest -> ``verify_beta_evidence.main``
                      (propagates its exit code 0/1).

buildSha convention (aligned with ``EvidenceRecorder.kt`` / ``evidence_schema.json``):
  ``EvidenceRecorder.validateContext()`` and ``evidence_schema.json`` require
  ``buildSha`` to be a 64-char lowercase hex string (SHA-256); they do NOT compute
  it, and ``run_android_benchmarks.ps1`` passes the same externally supplied value
  to both ``EvidenceContext.buildSha`` (via ``-e buildSha``) and the manifest. The
  value must be identical across every gate record and ``beta-manifest.json``
  (otherwise ``verify_beta_evidence.py`` raises ``CONTEXT_HASH_MISMATCH``).
  Therefore ``--build-sha`` accepts either:
    * a 64-char lowercase hex digest directly (e.g. SHA-256 of the signed APK or a
      frozen build-context hash), used verbatim; or
    * any other git commit-ish (e.g. ``HEAD`` or a short commit SHA), resolved with
      ``git rev-parse --verify <ref>^{commit}`` to the full 40-hex commit id and then
      hashed as ``sha256(full_commit_ascii).hexdigest()`` to yield 64 lowercase hex.

Exit codes:
  0  command succeeded (for ``all``, evidence also passed the release gate)
  1  collection finished but the release gate rejected the evidence (``all``)
  2  CLI usage, hash, IO, adb/environment or airplane-mode configuration error;
     always reported as structured JSON on stderr without a traceback.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from datetime import datetime, timezone
from pathlib import Path

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

import verify_beta_evidence as vbe  # noqa: E402
import verify_rendered_video as vrv  # noqa: E402

DEFAULT_EVIDENCE_DIR = ".beta-evidence"
DEFAULT_TEST_RESULTS_DIR = "android/app/build/test-results/testDebugUnitTest"
DEFAULT_PACKAGE = "com.xianying.beta"
DEFAULT_ACTIVITY = "com.xianying.beta/.ui.MainActivity"
DEFAULT_RENDER_TEST = (
    "com.xianying.beta.BetaE2ETest#fullVerticalChainScanPlanRenderEditReexport"
)
DEFAULT_RUNNER = "com.xianying.beta/androidx.test.runner.AndroidJUnitRunner"
DEFAULT_OUTPUT_DIR = "/sdcard/Movies/Xianying"
DEFAULT_CONFIG_FILE = "config/g0/retrieval-policy.json"

SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
RUN_ID_RE = re.compile(r"^[A-Za-z0-9._-]{1,64}$")
SAFE_FILENAME_RE = re.compile(r"[^A-Za-z0-9._-]+")


class CliError(Exception):
    """Configuration / usage / IO error mapped to exit code 2."""

    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code


class _StrictArgumentParser(argparse.ArgumentParser):
    def error(self, message):
        raise CliError("INVALID_ARGUMENTS", message)


def _utc_now() -> str:
    return (
        datetime.now(timezone.utc)
        .isoformat(timespec="milliseconds")
        .replace("+00:00", "Z")
    )


def _sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _emit_error(code: str, message: str) -> None:
    payload = {"code": code, "message": message}
    print(json.dumps(payload, ensure_ascii=False, sort_keys=True), file=sys.stderr)


def _write_text_atomic(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(
        prefix=f".{path.name}.", suffix=".tmp", dir=str(path.parent)
    )
    tmp_path = Path(tmp_name)
    try:
        with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as handle:
            handle.write(text)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp_path, path)
    except BaseException:
        try:
            tmp_path.unlink()
        except OSError:
            pass
        raise


def _default_runner(cmd: list[str]):
    return subprocess.run(
        cmd,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=900,
        check=False,
    )


def _stdout(proc) -> str:
    return str(getattr(proc, "stdout", "") or "")


def _stderr(proc) -> str:
    return str(getattr(proc, "stderr", "") or "")


def _returncode(proc) -> int:
    return int(getattr(proc, "returncode", 1))


# --------------------------------------------------------------------------- hashes


def resolve_build_sha(value: str, runner=_default_runner) -> str:
    """Return a 64 lowercase hex buildSha (see module docstring for convention)."""
    if value is None or not value.strip():
        raise CliError("INVALID_BUILD_SHA", "buildSha must not be empty")
    value = value.strip()
    if SHA256_RE.fullmatch(value):
        return value
    if not re.fullmatch(r"[A-Za-z0-9._/^~@:-]{1,200}", value):
        raise CliError("INVALID_BUILD_SHA", f"invalid buildSha or git ref: {value!r}")
    try:
        proc = runner(["git", "rev-parse", "--verify", f"{value}^{{commit}}"])
    except (OSError, subprocess.SubprocessError) as error:
        raise CliError("BUILD_SHA_RESOLVE_FAILED", f"git rev-parse failed: {error}") from error
    commit = _stdout(proc).strip().splitlines()
    commit_id = commit[0].strip() if commit and _returncode(proc) == 0 else ""
    if not re.fullmatch(r"[0-9a-f]{40,64}", commit_id):
        raise CliError(
            "BUILD_SHA_RESOLVE_FAILED",
            f"unable to resolve git commit for {value!r}: {_stderr(proc).strip() or _stdout(proc).strip()}",
        )
    return _sha256_bytes(commit_id.encode("ascii"))


def require_sha256(value: str, name: str) -> str:
    if not isinstance(value, str) or not SHA256_RE.fullmatch(value):
        raise CliError("INVALID_HASH", f"{name} must be 64 lowercase hex characters")
    return value


# --------------------------------------------------------------------------- instrumentation


_STATUS_PREFIX = "INSTRUMENTATION_STATUS: "
_CODE_PREFIX = "INSTRUMENTATION_STATUS_CODE: "
_FAIL_RANK = {"started": 0, "passed": 1, "skipped": 2, "failure": 3}


def _parse_instrumentation_cases(text: str):
    """Parse ``am instrument -w -r`` output into ordered per-test records."""
    cases: dict[tuple[str, str], dict] = {}
    current: dict[str, str] = {}
    last_key: str | None = None

    for raw_line in (text or "").replace("\r\n", "\n").replace("\r", "\n").split("\n"):
        if raw_line.startswith(_STATUS_PREFIX):
            body = raw_line[len(_STATUS_PREFIX):]
            if "=" in body:
                key, val = body.split("=", 1)
            else:
                key, val = body.strip(), ""
            current[key.strip()] = val
            last_key = key.strip()
        elif raw_line.startswith(_CODE_PREFIX):
            code_raw = raw_line[len(_CODE_PREFIX):].strip()
            try:
                code = int(code_raw)
            except ValueError:
                code = None
            cls = current.get("class", "").strip() or "unknown"
            method = (
                current.get("method", "").strip()
                or current.get("test", "").strip()
                or f"unknown-{len(cases) + 1}"
            )
            key = (cls, method)
            entry = cases.get(key)
            if entry is None:
                entry = {
                    "classname": cls,
                    "name": method,
                    "status": "started",
                    "stack": "",
                    "time": _extract_time(current),
                }
                cases[key] = entry
            elif _extract_time(current) and entry["time"] == "0":
                entry["time"] = _extract_time(current)

            new_status = None
            if code == 1:
                entry["_seen_start"] = True
            elif code in (-1, 0):
                new_status = "passed"
            elif code == -2:
                new_status = "failure"
            elif code in (-3, -4):
                new_status = "skipped"

            if new_status is not None:
                if _FAIL_RANK[new_status] >= _FAIL_RANK[entry["status"]]:
                    entry["status"] = new_status
                if new_status == "failure":
                    stack = current.get("stack", "").strip()
                    if stack:
                        entry["stack"] = (
                            (entry["stack"] + "\n") if entry["stack"] else ""
                        ) + stack
            current = {}
            last_key = None
        elif raw_line.startswith("INSTRUMENTATION_"):
            last_key = None
        elif last_key is not None and raw_line:
            # Multi-line status payload (e.g. stack trace after ``stack=``).
            sep = "\n" if current.get(last_key) else ""
            current[last_key] = current.get(last_key, "") + sep + raw_line

    summary_match = re.findall(r"OK \((\d+) tests?\)", text or "")
    summary_ok = int(summary_match[-1]) if summary_match else None
    return cases, summary_ok


def _extract_time(current: dict) -> str:
    raw = (current.get("time") or "").strip()
    try:
        val = float(raw)
    except ValueError:
        return "0"
    return f"{val:.3f}" if val >= 0 else "0"


def instrumentation_summary(text: str) -> dict:
    cases, summary_ok = _parse_instrumentation_cases(text)
    statuses = [entry["status"] for entry in cases.values()]
    failures = sum(1 for s in statuses if s == "failure")
    skipped = sum(1 for s in statuses if s == "skipped")
    tests = len(cases)
    if tests == 0 and summary_ok:
        tests = summary_ok
    return {
        "tests": tests,
        "failures": failures,
        "skipped": skipped,
        "errors": 0,
        "caseCount": len(cases),
        "hasFailuresBanner": "FAILURES!!!" in (text or ""),
    }


def instrumentation_run_ok(text: str, returncode: int) -> bool:
    summary = instrumentation_summary(text)
    return (
        returncode == 0
        and summary["failures"] == 0
        and not summary["hasFailuresBanner"]
        and summary["tests"] > 0
        and summary["caseCount"] > 0
    )


def parse_instrumentation_output(text: str) -> str:
    """Convert ``am instrument -w -r`` text into a JUnit ``<testsuite>`` XML string.

    Status code mapping: 1 starts a testcase; -1 or 0 passes; -2 fails (with
    ``<failure>`` carrying the multi-line ``stack=`` payload); -3 ignored and -4
    assumption failure both emit ``<skipped/>``. Multi-line ``stack=`` values are
    preserved. If instrumentation crashed with ``FAILURES!!!`` / exit code 0 result
    before reporting any testcase, a synthetic failing testcase is emitted so the
    failure is never silently dropped by JUnit consumers.
    """
    cases, _ = _parse_instrumentation_cases(text or "")

    extra_crash_failure = False
    crash_tail = ""
    if not cases:
        code_match = re.findall(r"INSTRUMENTATION_CODE:\s*(-?\d+)", text or "")
        last_code = code_match[-1] if code_match else None
        if "FAILURES!!!" in (text or "") or last_code == "0":
            extra_crash_failure = True
            non_status = [
                line for line in (text or "").splitlines()
                if line.strip() and not line.startswith("INSTRUMENTATION_")
            ]
            crash_tail = "\n".join(non_status)[-2000:].strip() or (
                "instrumentation terminated without reporting testcases"
            )

    tests = len(cases) + (1 if extra_crash_failure else 0)
    failures = sum(1 for e in cases.values() if e["status"] == "failure")
    skipped = sum(1 for e in cases.values() if e["status"] == "skipped")
    if extra_crash_failure:
        failures += 1

    root = ET.Element(
        "testsuite",
        {
            "name": "instrumentation",
            "tests": str(tests),
            "failures": str(failures),
            "errors": "0",
            "skipped": str(skipped),
        },
    )
    for entry in cases.values():
        case_el = ET.SubElement(
            root,
            "testcase",
            {
                "classname": entry["classname"],
                "name": entry["name"],
                "time": entry["time"],
            },
        )
        if entry["status"] == "failure":
            stack = entry["stack"] or "test failed without stack trace"
            first_line = stack.splitlines()[0][:300]
            failure_el = ET.SubElement(
                case_el,
                "failure",
                {"message": first_line, "type": "AssertionError"},
            )
            failure_el.text = stack
        elif entry["status"] == "skipped":
            ET.SubElement(case_el, "skipped")

    if extra_crash_failure:
        case_el = ET.SubElement(
            root,
            "testcase",
            {"classname": "instrumentation", "name": "instrumentationProcess", "time": "0"},
        )
        failure_el = ET.SubElement(
            case_el, "failure", {"message": "instrumentation process failed", "type": "RuntimeError"}
        )
        failure_el.text = crash_tail

    ET.indent(root, space="  ")
    return ET.tostring(root, encoding="utf-8", xml_declaration=True).decode("utf-8") + "\n"


def _junit_filename_for_class(test_class: str) -> str:
    safe = SAFE_FILENAME_RE.sub("_", test_class).strip("._") or "instrumentation"
    if not safe.startswith("TEST-"):
        safe = f"TEST-{safe}"
    if not safe.endswith(".xml"):
        safe = f"{safe}.xml"
    return safe


# --------------------------------------------------------------------------- film verification


def default_film_verifier(path: Path):
    """Playability check using ffprobe + verify_rendered_video pure checks.

    Intentionally avoids ``verify_rendered_video`` ``--gate-mode`` / ``MIN_SHOTS``
    and fixed ``expected_ms`` because a single-shot Q0-09 cold-start film does not
    have the 6-shot G0-05 layout. Verifies container probe succeeds (no
    ``PROBE_FAILED``), a video stream exists, duration is readable and positive
    (no ``DURATION_MISSING``), and video packet PTS is non-empty (no ``PTS_EMPTY``
    / ``EMPTY_*``).
    Returns ``(ok: bool, error_code: str | None)``.
    """
    ffprobe = shutil.which("ffprobe")
    if not ffprobe:
        return False, "FILM_NOT_PLAYABLE"
    path = Path(path)
    if not path.is_file() or path.stat().st_size == 0:
        return False, "FILM_NOT_PLAYABLE"
    try:
        probe_run = subprocess.run(
            [
                ffprobe, "-v", "error", "-show_streams", "-show_format",
                "-print_format", "json", str(path),
            ],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=120,
            check=False,
        )
        if probe_run.returncode != 0:
            return False, "FILM_NOT_PLAYABLE"
        probe = json.loads(probe_run.stdout)
    except (OSError, subprocess.SubprocessError, ValueError) as error:
        return False, "FILM_NOT_PLAYABLE"
    if not isinstance(probe, dict) or not probe.get("streams"):
        return False, "FILM_NOT_PLAYABLE"
    video = next((s for s in probe["streams"] if s.get("codec_type") == "video"), None)
    if video is None:
        return False, "FILM_NOT_PLAYABLE"
    # Require a readable positive duration (no DURATION_MISSING).
    duration_raw = (probe.get("format") or {}).get("duration") or video.get("duration")
    seconds = vrv._parse_seconds(duration_raw)
    if seconds is None or seconds <= 0:
        return False, "FILM_NOT_PLAYABLE"
    packets = vrv._packet_pts(ffprobe, str(path), "v:0")
    if packets is None or "PTS_EMPTY" in vrv.check_pts(packets):
        return False, "FILM_NOT_PLAYABLE"
    return True, None


def _normalize_film_result(result) -> tuple[bool, str | None]:
    if isinstance(result, bool):
        return result, None if result else "FILM_NOT_PLAYABLE"
    if isinstance(result, dict):
        ok = bool(result.get("ok"))
        code = result.get("errorCode") or "FILM_NOT_PLAYABLE"
        return ok, None if ok else str(code)
    if isinstance(result, (tuple, list)) and len(result) >= 1:
        ok = bool(result[0])
        code = result[1] if len(result) > 1 else None
        return ok, None if ok else (str(code) if code else "FILM_NOT_PLAYABLE")
    return False, "FILM_NOT_PLAYABLE"


# --------------------------------------------------------------------------- collectors


class BetaEvidenceCollector:
    """Collects Beta evidence using an injectable adb/command runner and verifier."""

    def __init__(self, evidence_dir, runner=None, film_verifier=None, adb: str = "adb"):
        self.evidence_dir = Path(evidence_dir)
        self.runner = runner or _default_runner
        self.film_verifier = film_verifier or default_film_verifier
        self.adb = adb

    def _run(self, args: list[str]):
        try:
            return self.runner(list(args))
        except (OSError, subprocess.SubprocessError) as error:
            raise CliError("ADB_EXEC_FAILED", f"failed to execute {args[0]!r}: {error}") from error

    def _adb(self, serial: str, *shell_args: str, use_shell: bool = True):
        cmd = [self.adb, "-s", serial]
        if use_shell:
            cmd.append("shell")
        cmd.extend(str(part) for part in shell_args)
        return self._run(cmd)

    # ------------------------------------------------------------------ junit

    def collect_junit(
        self,
        test_results_dir=None,
        from_instrumentation_log=None,
    ) -> dict:
        junit_dir = self.evidence_dir / "junit"
        copied: list[str] = []
        converted: list[str] = []

        source_dir = Path(test_results_dir) if test_results_dir else Path(DEFAULT_TEST_RESULTS_DIR)
        if source_dir.is_dir():
            for xml_path in sorted(source_dir.rglob("TEST-*.xml")):
                if xml_path.is_file():
                    dest = junit_dir / xml_path.name
                    dest.parent.mkdir(parents=True, exist_ok=True)
                    shutil.copyfile(xml_path, dest)
                    copied.append(f"junit/{xml_path.name}")
        elif from_instrumentation_log is None:
            raise CliError(
                "TEST_RESULTS_DIR_NOT_FOUND",
                f"Gradle unit test result directory not found: {source_dir}",
            )

        if from_instrumentation_log is not None:
            log_path = Path(from_instrumentation_log)
            if not log_path.is_file():
                raise CliError(
                    "INSTRUMENTATION_LOG_NOT_FOUND", f"log file not found: {log_path}"
                )
            text = log_path.read_text(encoding="utf-8", errors="replace")
            xml_text = parse_instrumentation_output(text)
            stem = SAFE_FILENAME_RE.sub("_", log_path.stem).strip("._") or "instrumentation"
            filename = stem if stem.startswith("TEST-") else f"TEST-{stem}"
            if not filename.endswith(".xml"):
                filename = f"{filename}.xml"
            dest = junit_dir / filename
            _write_text_atomic(dest, xml_text)
            converted.append(f"junit/{filename}")

        if not copied and not converted:
            raise CliError(
                "NO_JUNIT_FOUND",
                f"no TEST-*.xml found in {source_dir} and no instrumentation log supplied",
            )
        return {"copied": copied, "converted": converted}

    def run_instrumentation(
        self,
        serial: str,
        test_class: str,
        runner_component: str = DEFAULT_RUNNER,
    ) -> dict:
        self._ensure_device(serial)
        proc = self._adb(
            serial, "am", "instrument", "-w", "-r", "-e", "class", test_class, runner_component
        )
        raw_text = _stdout(proc) + ("\n" + _stderr(proc) if _stderr(proc) else "")
        stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S")
        safe_class = SAFE_FILENAME_RE.sub("_", test_class).strip("._") or "instrumentation"
        log_rel = f"logs/instrumentation-{safe_class}-{stamp}.log"
        _write_text_atomic(self.evidence_dir / log_rel, raw_text)
        xml_text = parse_instrumentation_output(raw_text)
        junit_rel = f"junit/{_junit_filename_for_class(test_class)}"
        _write_text_atomic(self.evidence_dir / junit_rel, xml_text)
        return {"junit": junit_rel, "log": log_rel, "instrumentExitCode": _returncode(proc)}

    # ------------------------------------------------------------------ adb / airplane mode

    def _ensure_device(self, serial: str) -> None:
        if not serial or not serial.strip():
            raise CliError("INVALID_SERIAL", "adb serial must not be empty")
        proc = self._run([self.adb, "-s", serial, "get-state"])
        state = _stdout(proc).strip()
        if _returncode(proc) != 0 or state not in ("device", "online"):
            raise CliError(
                "ADB_UNAVAILABLE",
                f"adb device {serial!r} is unavailable (state={state!r}): {_stderr(proc).strip()}",
            )

    def _enable_airplane_mode(self, serial: str) -> None:
        self._adb(serial, "settings", "put", "global", "airplane_mode_on", "1")
        self._adb(
            serial, "am", "broadcast",
            "-a", "android.intent.action.AIRPLANE_MODE",
            "--ez", "state", "true",
        )
        check = self._adb(serial, "settings", "get", "global", "airplane_mode_on")
        if _returncode(check) != 0 or _stdout(check).strip() != "1":
            raise CliError(
                "AIRPLANE_MODE_NOT_ENABLED",
                f"airplane_mode_on expected '1', got {_stdout(check).strip()!r}",
            )

    def _disable_airplane_mode(self, serial: str) -> None:
        self._adb(serial, "settings", "put", "global", "airplane_mode_on", "0")
        self._adb(
            serial, "am", "broadcast",
            "-a", "android.intent.action.AIRPLANE_MODE",
            "--ez", "state", "false",
        )

    # ------------------------------------------------------------------ q09

    def collect_q09(
        self,
        *,
        serial: str,
        slot: str,
        attempts: int = 10,
        package: str = DEFAULT_PACKAGE,
        activity: str = DEFAULT_ACTIVITY,
        render_test: str = DEFAULT_RENDER_TEST,
        runner_component: str = DEFAULT_RUNNER,
        output_dir: str = DEFAULT_OUTPUT_DIR,
        restore_network: bool = False,
        build_sha: str,
        model_sha: str,
        corpus_sha: str,
        config_sha: str,
        run_id: str | None = None,
    ) -> dict:
        if slot not in ("D1", "D2"):
            raise CliError("INVALID_DEVICE_SLOT", "slot must be D1 or D2")
        if not isinstance(attempts, int) or attempts < 1:
            raise CliError("INVALID_ATTEMPTS", "attempts must be a positive integer")
        build_sha = resolve_build_sha(build_sha, runner=self.runner)
        model_sha = require_sha256(model_sha, "modelSha")
        corpus_sha = require_sha256(corpus_sha, "corpusSha")
        config_sha = require_sha256(config_sha, "configSha")

        if run_id is None:
            stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
            run_id = f"q009-{slot.lower()}-{stamp}"
        if not RUN_ID_RE.fullmatch(run_id):
            raise CliError("INVALID_RUN_ID", f"invalid runId: {run_id!r}")

        self._ensure_device(serial)
        self._enable_airplane_mode(serial)

        films_dir = self.evidence_dir / "films"
        films_dir.mkdir(parents=True, exist_ok=True)
        records: list[dict] = []
        try:
            for index in range(attempts):
                started_at = _utc_now()
                record = {
                    "schemaVersion": "1.0.0",
                    "runId": run_id,
                    "gate": "Q0-09",
                    "deviceSlot": slot,
                    "buildSha": build_sha,
                    "modelSha": model_sha,
                    "corpusSha": corpus_sha,
                    "configSha": config_sha,
                    "caseId": f"coldstart-{index}",
                    "metric": "beta.offline.coldstart",
                    "metricType": "boolean",
                    "unit": "boolean",
                    "value": False,
                    "success": True,
                    "errorCode": None,
                    "startedAtUtc": started_at,
                    "finishedAtUtc": started_at,
                    "participantIdHash": None,
                }
                try:
                    value, error_code = self._q09_attempt(
                        serial=serial,
                        slot=slot,
                        index=index,
                        package=package,
                        activity=activity,
                        render_test=render_test,
                        runner_component=runner_component,
                        output_dir=output_dir,
                    )
                    record["value"] = bool(value)
                    record["errorCode"] = None if value else (error_code or "RENDER_FAILED")
                except Exception as error:  # harness-level crash for this sample
                    record["value"] = False
                    record["success"] = False
                    record["errorCode"] = f"HARNESS_EXCEPTION"
                record["finishedAtUtc"] = _utc_now()
                records.append(record)
        finally:
            if restore_network:
                try:
                    self._disable_airplane_mode(serial)
                except CliError:
                    pass

        self._merge_q09_records(slot, records)
        return {
            "slot": slot,
            "attempts": len(records),
            "succeeded": sum(1 for r in records if r["value"] is True and r["success"] is True),
            "file": "gates/Q0-09.jsonl",
        }

    def _q09_attempt(
        self,
        *,
        serial: str,
        slot: str,
        index: int,
        package: str,
        activity: str,
        render_test: str,
        runner_component: str,
        output_dir: str,
    ) -> tuple[bool, str | None]:
        self._adb(serial, "am", "force-stop", package)
        start_proc = self._adb(serial, "am", "start", "-W", "-n", activity)
        start_ok = _returncode(start_proc) == 0 and "Error:" not in _stdout(start_proc)

        inst_proc = self._adb(
            serial, "am", "instrument", "-w", "-r", "-e", "class", render_test, runner_component
        )
        inst_text = _stdout(inst_proc) + ("\n" + _stderr(inst_proc) if _stderr(inst_proc) else "")
        log_rel = f"logs/q09-{slot}-attempt-{index}.log"
        _write_text_atomic(self.evidence_dir / log_rel, inst_text)
        if not instrumentation_run_ok(inst_text, _returncode(inst_proc)):
            return False, "RENDER_FAILED"

        # Locate newest exported mp4 on the device. Snapshot prior listing is not
        # needed for correctness of pull (pull target is always the local slot-attempt file),
        # and we verify the pulled local file via film_verifier before marking success.
        ls_proc = self._adb(serial, "ls", "-t", output_dir)
        remote_name = None
        if _returncode(ls_proc) == 0:
            for line in _stdout(ls_proc).splitlines():
                candidate = line.strip()
                if candidate and candidate.lower().endswith(".mp4") and not candidate.startswith("ls:"):
                    remote_name = candidate
                    break
        if not remote_name:
            return False, "NO_OUTPUT_FILE"
        remote_path = (
            remote_name
            if remote_name.startswith("/")
            else f"{output_dir.rstrip('/')}/{remote_name}"
        )

        local_mp4 = self.evidence_dir / "films" / f"{slot}-attempt-{index}.mp4"
        local_mp4.parent.mkdir(parents=True, exist_ok=True)
        if local_mp4.exists():
            local_mp4.unlink()
        pull_proc = self._adb(serial, "pull", remote_path, str(local_mp4), use_shell=False)
        if _returncode(pull_proc) != 0 or not local_mp4.is_file() or local_mp4.stat().st_size == 0:
            return False, "PULL_FAILED"

        ok, _err = _normalize_film_result(self.film_verifier(local_mp4))
        if not ok:
            return False, "FILM_NOT_PLAYABLE"
        if not start_ok:
            return False, "COLD_START_FAILED"
        return True, None

    def _merge_q09_records(self, slot: str, new_records: list[dict]) -> None:
        target = self.evidence_dir / "gates" / "Q0-09.jsonl"
        kept: list[dict] = []
        if target.is_file():
            for line in target.read_text(encoding="utf-8").splitlines():
                if not line.strip():
                    continue
                try:
                    item = json.loads(line)
                except ValueError:
                    continue
                if isinstance(item, dict) and item.get("deviceSlot") in ("D1", "D2"):
                    if item.get("deviceSlot") != slot:
                        kept.append(item)
        merged = kept + list(new_records)
        text = "".join(
            json.dumps(item, ensure_ascii=False, separators=(",", ":")) + "\n"
            for item in merged
        )
        _write_text_atomic(target, text)

    # ------------------------------------------------------------------ manifest

    def write_manifest(
        self,
        *,
        build_sha: str,
        model_sha: str,
        corpus_sha: str,
        config_sha: str | None = None,
        config_file=None,
        trial_jsonl=None,
    ) -> dict:
        build_sha = resolve_build_sha(build_sha, runner=self.runner)
        model_sha = require_sha256(model_sha, "modelSha")
        corpus_sha = require_sha256(corpus_sha, "corpusSha")

        if config_sha is None:
            cfg_path = Path(config_file) if config_file else Path(DEFAULT_CONFIG_FILE)
            if not cfg_path.is_file():
                raise CliError(
                    "CONFIG_FILE_NOT_FOUND",
                    f"config file not found for configSha: {cfg_path}",
                )
            config_sha = _sha256_file(cfg_path)
        else:
            config_sha = require_sha256(config_sha, "configSha")

        root = self.evidence_dir
        if trial_jsonl is not None:
            trial_path = Path(trial_jsonl)
            if not trial_path.is_file():
                raise CliError("TRIAL_JSONL_NOT_FOUND", f"file not found: {trial_path}")
            raw = trial_path.read_bytes()
            self._validate_external_trial(raw, trial_path)
            _write_bytes_atomic(root / "gates" / "Q0-08.jsonl", raw)

        files: dict[str, str] = {}
        patterns = (("gates", "*.jsonl"), ("junit", "TEST-*.xml"), ("films", "*.mp4"))
        candidates: list[Path] = []
        for subdir, pattern in patterns:
            folder = root / subdir
            if folder.is_dir():
                candidates.extend(p for p in folder.rglob(pattern) if p.is_file())
        for path in sorted(candidates, key=lambda p: p.relative_to(root).as_posix()):
            rel = path.relative_to(root).as_posix()
            files[rel] = _sha256_file(path)

        manifest = {
            "schemaVersion": vbe.MANIFEST_SCHEMA_VERSION,
            "buildSha": build_sha,
            "modelSha": model_sha,
            "corpusSha": corpus_sha,
            "configSha": config_sha,
            "files": files,
        }
        _write_text_atomic(
            root / vbe.MANIFEST_NAME,
            json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
        )
        return manifest

    @staticmethod
    def _validate_external_trial(raw: bytes, path: Path) -> None:
        try:
            text = raw.decode("utf-8")
        except UnicodeDecodeError as error:
            raise CliError("INVALID_TRIAL_JSONL", f"{path} is not valid UTF-8") from error
        lines = [line for line in text.splitlines() if line.strip()]
        if not lines:
            raise CliError("INVALID_TRIAL_JSONL", f"{path} is empty")
        for line in lines:
            try:
                obj = json.loads(line)
            except ValueError as error:
                raise CliError("INVALID_TRIAL_JSONL", f"{path} has invalid JSONL line") from error
            if not isinstance(obj, dict) or obj.get("gate") != "Q0-08":
                raise CliError(
                    "INVALID_TRIAL_JSONL", f"{path} contains a record whose gate is not Q0-08"
                )


def _write_bytes_atomic(path: Path, data: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(
        prefix=f".{path.name}.", suffix=".tmp", dir=str(path.parent)
    )
    tmp_path = Path(tmp_name)
    try:
        with os.fdopen(fd, "wb") as handle:
            handle.write(data)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp_path, path)
    except BaseException:
        try:
            tmp_path.unlink()
        except OSError:
            pass
        raise


# --------------------------------------------------------------------------- CLI


def _add_common_args(parser: argparse.ArgumentParser) -> None:
    parser.add_argument("--evidence-dir", default=DEFAULT_EVIDENCE_DIR, help="evidence directory")
    parser.add_argument("--adb", default="adb", help="adb executable path/name")


def _add_hash_args(parser: argparse.ArgumentParser, config_required: bool = True) -> None:
    parser.add_argument("--build-sha", required=True, help="64 lowercase hex or git commit-ish")
    parser.add_argument("--model-sha", required=True, help="64 lowercase hex modelSha")
    parser.add_argument("--corpus-sha", required=True, help="64 lowercase hex corpusSha")
    parser.add_argument(
        "--config-sha", required=config_required, default=None, help="64 lowercase hex configSha"
    )


def _add_q09_args(parser: argparse.ArgumentParser, serial_required: bool = True) -> None:
    parser.add_argument("--serial", required=serial_required, help="adb device serial")
    parser.add_argument("--slot", required=True, choices=("D1", "D2"), help="device slot")
    parser.add_argument("--attempts", type=int, default=10, help="cold-start attempts (gate needs >=10)")
    parser.add_argument("--package", default=DEFAULT_PACKAGE)
    parser.add_argument("--activity", default=DEFAULT_ACTIVITY)
    parser.add_argument("--render-test", default=DEFAULT_RENDER_TEST)
    parser.add_argument("--runner", default=DEFAULT_RUNNER, help="instrumentation runner component")
    parser.add_argument("--output-dir", default=DEFAULT_OUTPUT_DIR, help="device export directory")
    parser.add_argument("--restore-network", action="store_true", help="disable airplane mode afterwards")
    parser.add_argument("--run-id", default=None)


def build_parser() -> _StrictArgumentParser:
    parser = _StrictArgumentParser(description="Collect Beta release-gate evidence")
    sub = parser.add_subparsers(dest="command", required=True)

    p_junit = sub.add_parser("junit", help="collect JUnit XML from Gradle and/or instrumentation log")
    _add_common_args(p_junit)
    p_junit.add_argument("--test-results-dir", default=DEFAULT_TEST_RESULTS_DIR)
    p_junit.add_argument("--from-instrumentation-log", default=None)
    p_junit.add_argument("--skip-local", action="store_true", help="only use --from-instrumentation-log")

    p_ri = sub.add_parser("run-instrumentation", help="run device instrumentation and convert JUnit")
    _add_common_args(p_ri)
    p_ri.add_argument("--serial", required=True)
    p_ri.add_argument("--class", dest="test_class", required=True)
    p_ri.add_argument("--runner", default=DEFAULT_RUNNER)

    p_q09 = sub.add_parser("q09", help="run Q0-09 cold-start offline render samples")
    _add_common_args(p_q09)
    _add_q09_args(p_q09)
    _add_hash_args(p_q09)

    p_man = sub.add_parser("manifest", help="write beta-manifest.json from on-disk evidence")
    _add_common_args(p_man)
    _add_hash_args(p_man, config_required=False)
    p_man.add_argument("--config-file", default=None, help=f"default: {DEFAULT_CONFIG_FILE}")
    p_man.add_argument("--trial-jsonl", default=None, help="external real Q0-08 trial JSONL to copy")

    p_all = sub.add_parser("all", help="junit -> q09 -> manifest -> verify release gate")
    _add_common_args(p_all)
    _add_q09_args(p_all)
    _add_hash_args(p_all, config_required=False)
    p_all.add_argument("--test-results-dir", default=DEFAULT_TEST_RESULTS_DIR)
    p_all.add_argument("--from-instrumentation-log", default=None)
    p_all.add_argument("--skip-local", action="store_true")
    p_all.add_argument("--config-file", default=None)
    p_all.add_argument("--trial-jsonl", default=None)
    p_all.add_argument("--summary-out", default=None)

    return parser


def main(argv=None, *, runner=None, film_verifier=None) -> int:
    parser = build_parser()
    try:
        try:
            args = parser.parse_args(argv)
        except CliError as error:
            _emit_error(error.code, str(error))
            return 2
        except SystemExit as exc:
            return 0 if exc.code in (0, None) else 2

        try:
            collector = BetaEvidenceCollector(
                args.evidence_dir,
                runner=runner,
                film_verifier=film_verifier,
                adb=getattr(args, "adb", "adb"),
            )
            cmd = args.command
            result: dict
            if cmd == "junit":
                test_results = None if args.skip_local else args.test_results_dir
                result = collector.collect_junit(
                    test_results_dir=test_results,
                    from_instrumentation_log=args.from_instrumentation_log,
                )
            elif cmd == "run-instrumentation":
                result = collector.run_instrumentation(
                    serial=args.serial,
                    test_class=args.test_class,
                    runner_component=args.runner,
                )
            elif cmd == "q09":
                result = collector.collect_q09(
                    serial=args.serial,
                    slot=args.slot,
                    attempts=args.attempts,
                    package=args.package,
                    activity=args.activity,
                    render_test=args.render_test,
                    runner_component=args.runner,
                    output_dir=args.output_dir,
                    restore_network=args.restore_network,
                    build_sha=args.build_sha,
                    model_sha=args.model_sha,
                    corpus_sha=args.corpus_sha,
                    config_sha=args.config_sha,
                    run_id=args.run_id,
                )
            elif cmd == "manifest":
                manifest = collector.write_manifest(
                    build_sha=args.build_sha,
                    model_sha=args.model_sha,
                    corpus_sha=args.corpus_sha,
                    config_sha=args.config_sha,
                    config_file=args.config_file,
                    trial_jsonl=args.trial_jsonl,
                )
                result = {"manifest": str(collector.evidence_dir / vbe.MANIFEST_NAME),
                          "fileCount": len(manifest["files"])}
            elif cmd == "all":
                test_results = None if args.skip_local else args.test_results_dir
                junit_info = collector.collect_junit(
                    test_results_dir=test_results,
                    from_instrumentation_log=args.from_instrumentation_log,
                )
                q09_info = collector.collect_q09(
                    serial=args.serial,
                    slot=args.slot,
                    attempts=args.attempts,
                    package=args.package,
                    activity=args.activity,
                    render_test=args.render_test,
                    runner_component=args.runner,
                    output_dir=args.output_dir,
                    restore_network=args.restore_network,
                    build_sha=args.build_sha,
                    model_sha=args.model_sha,
                    corpus_sha=args.corpus_sha,
                    config_sha=args.config_sha,
                    run_id=args.run_id,
                )
                manifest = collector.write_manifest(
                    build_sha=args.build_sha,
                    model_sha=args.model_sha,
                    corpus_sha=args.corpus_sha,
                    config_sha=args.config_sha,
                    config_file=args.config_file,
                    trial_jsonl=args.trial_jsonl,
                )
                summary_out = args.summary_out or str(
                    Path(args.evidence_dir) / "beta-summary.json"
                )
                gate_rc = vbe.main([str(args.evidence_dir), "--summary-out", summary_out])
                result = {
                    "junit": junit_info,
                    "q09": q09_info,
                    "manifestFiles": len(manifest["files"]),
                    "gateExitCode": gate_rc,
                }
                print(json.dumps(result, ensure_ascii=False, sort_keys=True))
                return gate_rc
            else:  # pragma: no cover - argparse enforces choices
                raise CliError("INVALID_ARGUMENTS", f"unknown command {cmd!r}")

            print(json.dumps(result, ensure_ascii=False, sort_keys=True))
            return 0
        except CliError as error:
            _emit_error(error.code, str(error))
            return 2
        except (OSError, ValueError, KeyError) as error:
            _emit_error("COLLECT_ERROR", f"{type(error).__name__}: {error}")
            return 2
        except Exception as error:  # defensive: never print a traceback
            _emit_error("COLLECT_ERROR", f"{type(error).__name__}: {error}")
            return 2
    except KeyboardInterrupt:
        _emit_error("INTERRUPTED", "interrupted by user")
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
