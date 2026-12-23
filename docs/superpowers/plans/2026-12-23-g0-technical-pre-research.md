# Xianying Beta G0 Technical Pre-research Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 完成 G0-01 至 G0-07 技术预研，用可复现的真机原始证据决定 MobileCLIP 检索路线、Media3 渲染路线和 Beta 可保留范围。

**Architecture:** 在一个 Android G0 实验应用内放置最小模型推理、检索和渲染入口，使用独立的 `tools/g0` 证据脚本统一计算指标和检查通过条件。实验应用只验证高风险技术，不实现完整六页面产品。模型、私人素材和原始媒体证据不直接进入普通 Git，仓库保存清单、哈希、脚本和脱敏汇总。

**Tech Stack:** Kotlin 2.0.21, Android Gradle Plugin 8.7.3, Gradle 8.9, JDK 17, compileSdk 35, targetSdk 34, minSdk 29, ONNX Runtime Android 1.20.0, Media3 1.5.1, Room, WorkManager, Python 3 standard library, ffprobe/ffmpeg on the test host.

**Spec:** `Software Framework Design.docx` BFD v1.0 and `软件设计清单.docx` DCL v1.0.

## Global Constraints

- D1 is an API 29 device with 4 to 6 GB RAM; D2 is an API 34 device with 6 to 8 GB RAM.
- Image encoding target: P95 no more than 70 ms per image and batch throughput no less than 15 images per second after the model is loaded.
- Hot query target: P95 no more than 300 ms from `CreatePlanUseCase` entry to Top12 return over exactly 10,000 vector records.
- Cold query is force-stop followed by first query, includes model and index load, and is reported separately.
- C1 contains 500 authorized photos and 20 short clips.
- C1-Perf contains exactly 10,000 unique vector records: the first 120 assets by ID each produce 20 records, the remaining 400 each produce 19 records, and storage order is deterministically shuffled.
- Output specification is 720x1280, 30 fps, H.264 video and AAC 48 kHz audio.
- Photo segments use equal-duration silent AAC; video clips keep normalized original audio; Beta adds no background music.
- Local rerender target is warm-state P95 no more than 10 seconds over 10 successful one-photo replacements.
- The model and all evidence claims remain unverified until raw device evidence passes `verify_g0`.
- No private media, model weights, access tokens, school names, or member names are committed to Git.
- A failed G0 gate triggers the documented scope reduction. No replacement feature is added.

## Review Focus

- The chosen model cannot be redistributed with a test APK: stop packaging and produce the written No-Go or approved alternative decision before adding model code.
- The model works on one device but is killed or misses P95 on D1: report both devices separately and switch to cached prompts or limited semantic retrieval.
- A fixture has no audio, 44.1 kHz audio, landscape dimensions, variable frame rate, or non-zero start PTS: normalization must produce a valid uniform segment or fail with a recorded reason.
- A photo segment has silent audio while adjacent video clips have sound: each boundary must have continuous PTS and a measured 10 ms fade without audio popping.
- A worker is killed after writing a vector or segment but before marking completion: resume must reuse the committed row or verified file and create no duplicate.
- Warm rerender evidence excludes selection time but accidentally includes a cold model load: the benchmark runner must reject the sample and rerun in warm state.

---

### Task 1: Establish the G0 evidence schema and percentile calculator

**Files:**
- Create: `tools/g0/evidence_schema.json`
- Create: `tools/g0/summarize_evidence.py`
- Test: `tools/g0/test_summarize_evidence.py`
- Create: `evidence/g0/README.md`

**Interfaces:**
- Consumes: UTF-8 JSONL, one measurement record per line.
- Produces: `summarize(records: list[dict]) -> dict` and CLI `python tools/g0/summarize_evidence.py <input.jsonl>`.
- P95 uses nearest-rank: sort valid values, use rank `ceil(0.95 * n)` with one-based indexing.

- [ ] **Step 1: Write failing tests for schema fields and P95.**

Test required fields `runId`, `gate`, `deviceSlot`, `buildSha`, `modelSha`, `corpusSha`, `thermalState`, `cacheState`, `caseId`, `metric`, `valueMs`, `success`, `errorCode`, `startedAt`, and `finishedAt`.

Assert `[1,2,3,4]` gives P50=2, `[1..100]` gives P95=95, duplicate samples remain in the count, and records with mismatched `deviceSlot/buildSha/modelSha/corpusSha` fail validation.

- [ ] **Step 2: Run the tests and verify the missing implementation fails.**

Run: `python -m unittest tools/g0/test_summarize_evidence.py -v`

Expected: import or missing-function failure.

- [ ] **Step 3: Implement schema validation, nearest-rank statistics, and exit codes.**

Return exit 0 only when input is valid and all records have required metadata. Print JSON with `count`, `successCount`, `failureCount`, `p50Ms`, `p95Ms`, `maxMs`, and `errors`.

- [ ] **Step 4: Run tests and verify they pass.**

Run: `python -m unittest tools/g0/test_summarize_evidence.py -v`

Expected: all tests pass.

- [ ] **Step 5: Commit.**

Run:

```powershell
git add tools/g0 evidence/g0/README.md
git commit -m "feat: add g0 evidence calculator"
```

### Task 2: Complete G0-01 model license and asset manifest gate

**Files:**
- Create: `docs/g0/model-license-review.md`
- Create: `models/README.md`
- Create: `models/manifest.example.json`
- Modify: `.gitignore`
- Test: `tools/g0/test_model_manifest.py`
- Create: `tools/g0/check_model_manifest.py`

**Interfaces:**
- Manifest fields: `name`, `version`, `sourceUrl`, `sourceRevision`, `codeLicense`, `weightLicense`, `dataLicense`, `redistributableInApk`, `fileName`, `fileSize`, `sha256`, `preprocessVersion`.
- `check_model_manifest.py <manifest> <model-file>` exits 0 only when name/version are non-empty, redistribution is explicitly true, file size matches, and SHA-256 matches.

- [ ] **Step 1: Write failing tests for valid manifest, checksum mismatch, size mismatch, and redistribution false.**

Run: `python -m unittest tools/g0/test_model_manifest.py -v`

Expected: missing checker or missing validation failure.

- [ ] **Step 2: Record the official MobileCLIP code, weight, and data terms without inference.**

Record exact source URL, retrieved date, quoted license identifiers, redistribution finding, attribution obligations, and whether conversion to ONNX changes the distribution position. Do not label weights as ordinary open source.

- [ ] **Step 3: Implement the manifest checker and Git exclusions.**

Add model file patterns and downloaded corpora to `.gitignore`. Keep only manifest examples, scripts, and license notes in Git.

- [ ] **Step 4: Obtain one model through the official source and compute its SHA-256.**

Write the real local manifest without a token or private URL. The G0 decision is `APPROVED_BUNDLE` only when redistribution in the test APK is confirmed. Otherwise record `BLOCKED_LICENSE` and evaluate the next license-approved bilingual model before Task 4.

- [ ] **Step 5: Run manifest tooling and tests.**

Run: `python -m unittest tools/g0/test_model_manifest.py -v`

Run: `python tools/g0/check_model_manifest.py models/local-manifest.json models/local-model-file`

Expected: all tests pass and checker exits 0 for the selected local asset.

- [ ] **Step 6: Commit.**

Run:

```powershell
git add .gitignore docs/g0/model-license-review.md models tools/g0
git commit -m "docs: record model license gate"
```

### Task 3: Complete G0-02 device baseline and deterministic test fixtures

**Files:**
- Create: `docs/g0/device-matrix.md`
- Create: `docs/g0/corpus-manifest.md`
- Create: `fixtures/g0/README.md`
- Create: `tools/g0/generate_sync_fixture.py`
- Test: `tools/g0/test_fixture_manifest.py`
- Create: `tools/g0/check_media_fixture.py`

**Interfaces:**
- Device identity uses a non-sensitive installation ID, slot `D1` or `D2`, model, SoC, RAM, Android release, SDK, build fingerprint hash, and screen refresh rate.
- Sync fixture is exactly 8 seconds, 720x1280, 30 fps, 1 kHz beep and white flash centered at 1.0 s, 4.0 s, and 7.0 s, with AAC 48 kHz audio.
- Normalization fixture is landscape 1280x720, 25 fps, AAC 44.1 kHz, and a deliberate non-zero audio PTS offset.

- [ ] **Step 1: Write failing tests that validate device/corpus manifest consistency.**

Test one D1 and one D2 record, one model SHA, one corpus SHA, and fixture expected hashes. Reject a missing model hash, duplicate slot, private absolute path, or direct personal filename.

- [ ] **Step 2: Register real D1 and D2 devices.**

Do not place serial numbers in Git. Record a salted hash and exact device properties obtained from `adb shell getprop` and device settings.

- [ ] **Step 3: Implement deterministic fixture generation.**

Use host ffmpeg only for fixture creation. Read sample rate, frame rate, dimensions, duration, start PTS, and stream counts back from ffprobe. Keep generated fixtures binary in `fixtures/g0`.

- [ ] **Step 4: Create the authorized real corpus outside Git.**

Record counts, media hashes, dimensions, duration, date/location availability, and authorization status in `corpus-manifest.md`. Do not commit original files. C1 must contain 500 photos and 20 clips. Select the first 120 asset IDs in sorting order for 20 performance records and the remaining 400 for 19 records; verify the total is exactly 10,000 and the deterministic shuffle has seed `20261223`.

- [ ] **Step 5: Run fixture and manifest tests.**

Run: `python tools/g0/generate_sync_fixture.py fixtures/g0`

Run: `python -m unittest tools/g0/test_fixture_manifest.py -v`

Run: `python tools/g0/check_media_fixture.py fixtures/g0/sync_markers.mp4`

Expected: dimensions, frame rate, duration, streams, and text output match the manifest.

- [ ] **Step 6: Commit.**

Run:

```powershell
git add fixtures/g0 tools/g0 docs/g0/device-matrix.md docs/g0/corpus-manifest.md
git commit -m "test: add g0 device baselines and fixtures"
```

### Task 4: Scaffold the Android G0 lab and evidence writer

**Files:**
- Create: `android/settings.gradle.kts`
- Create: `android/build.gradle.kts`
- Create: `android/gradle/libs.versions.toml`
- Create: `android/app/build.gradle.kts`
- Create: `android/app/src/main/AndroidManifest.xml`
- Create: `android/app/src/main/java/com/xianying/g0/EvidenceRecorder.kt`
- Create: `android/app/src/main/java/com/xianying/g0/Clock.kt`
- Create: `android/app/src/main/java/com/xianying/g0/MainActivity.kt`
- Test: `android/app/src/test/java/com/xianying/g0/EvidenceRecorderTest.kt`

**Interfaces:**
- `MonotonicClock.elapsedNanos(): Long` uses `SystemClock.elapsedRealtimeNanos()`.
- `EvidenceRecorder.start(caseId)` and `stop(result)` write JSONL atomically to app-private storage.
- MainActivity exposes only G0 actions: model benchmark, query benchmark, photo render, mixed render, replace-shot benchmark, and export evidence.

- [ ] **Step 1: Add dependency and package policy tests.**

Assert namespace `com.xianying.beta`, minSdk 29, targetSdk 34, compileSdk 35, no cloud SDK, no analytics SDK, and no school/member strings in resources.

- [ ] **Step 2: Run the Gradle unit test to prove the project is not yet valid.**

Run: `android\gradlew.bat -p android testDebugUnitTest`

Expected: missing project or unresolved class failure.

- [ ] **Step 3: Create the minimal Gradle project and evidence writer.**

Use the versions in Tech Stack. Do not add Compose screens beyond the diagnostic activity. Add one dependency at a time and rely on the version catalog.

- [ ] **Step 4: Test timestamp monotonicity and atomic line writes.**

Verify no record is written when `stop` is skipped, one record is produced after normal stop, and concurrent writers use unique run files.

- [ ] **Step 5: Run tests and build.**

Run: `android\gradlew.bat -p android testDebugUnitTest assembleDebug lintDebug`

Expected: exit 0.

- [ ] **Step 6: Commit.**

Run:

```powershell
git add android
git commit -m "feat: scaffold android g0 lab"
```

### Task 5: Complete G0-03 MobileCLIP image and query benchmark

**Files:**
- Create: `android/app/src/main/java/com/xianying/g0/model/EmbeddingProvider.kt`
- Create: `android/app/src/main/java/com/xianying/g0/model/OnnxMobileClipProvider.kt`
- Create: `android/app/src/main/java/com/xianying/g0/bench/ImageEncodingBenchmark.kt`
- Create: `android/app/src/main/java/com/xianying/g0/bench/QueryBenchmark.kt`
- Create: `android/app/src/main/java/com/xianying/g0/bench/PerformanceIndex.kt`
- Test: `android/app/src/test/java/com/xianying/g0/bench/PerformanceIndexTest.kt`
- Create: `android/app/src/androidTest/java/com/xianying/g0/MobileClipBenchmarkTest.kt`
- Create: `docs/g0/retrieval-runbook.md`

**Interfaces:**
- `EmbeddingProvider.embedImage(bitmap: Bitmap): FloatArray`
- `EmbeddingProvider.embedText(prompt: String): FloatArray`
- `CachedPromptProvider.lookup(themeKey: String): FloatArray`
- `PerformanceIndex.build(baseVectors, orderedAssetIds): List<IndexedVector>` produces exactly 10,000 records.
- Benchmark modes are `DYNAMIC_PROMPT` and `CACHED_PROMPT`; each emits separate `metric` names.

- [ ] **Step 1: Write failing unit tests for 10,000-record construction, deterministic shuffle, unit norm, and cache identity.**

Assert 120 assets have 20 records, 400 have 19 records, total is exactly 10,000, a second build gives the same ID order, and copied cache vectors are immutable.

- [ ] **Step 2: Implement ONNX provider and a diagnostic runner.**

Load the model from app assets only after manifest validation. Record model load separately. Reject image inference when input dimensions, tensor shape, or output dimension differ from the manifest.

- [ ] **Step 3: Implement hot and cold query measurement.**

Hot query starts before intent parsing or prompt lookup and ends after scoring/MMR returns Top12. Cold query is invoked after `adb shell am force-stop` and includes model and index load. Exclude result UI rendering from the service metric.

- [ ] **Step 4: Implement the image benchmark.**

Time from bitmap read before decode through preprocessing, inference, normalization, and record creation. Run at least 100 representative images on D1 and D2 after one discarded warmup batch.

- [ ] **Step 5: Run tests and collect raw evidence.**

Run: `android\gradlew.bat -p android testDebugUnitTest connectedDebugAndroidTest`

Run each benchmark on D1 and D2 with at least 200 hot query samples per supported query mode. Pull JSONL through the app-private evidence export action. Do not copy private image names into records.

- [ ] **Step 6: Commit scripts, tests, and sanitized summaries only.**

Run:

```powershell
git add android docs/g0/retrieval-runbook.md evidence/g0
git commit -m "feat: add mobileclip g0 benchmark"
```

### Task 6: Complete G0-04 retrieval decision and policy configuration

**Files:**
- Create: `evidence/g0/retrieval-summary.json`
- Create: `config/g0/retrieval-policy.json`
- Create: `docs/g0/retrieval-decision.md`
- Test: `tools/g0/test_retrieval_decision.py`
- Create: `tools/g0/verify_retrieval_decision.py`

**Interfaces:**
- Policy enum: `DYNAMIC_GO`, `CACHED_GO`, or `LIMITED_SEMANTIC`.
- `verify_retrieval_decision.py` recomputes D1/D2 hot/cold P95 from raw records and compares them with the selected policy.

- [ ] **Step 1: Write failing tests for all three policy outcomes.**

Test that `DYNAMIC_GO` requires both dynamic hot P95 values no more than 300 ms, `CACHED_GO` requires cached hot P95 no more than 300 ms, and `LIMITED_SEMANTIC` is required when cached scanning exceeds 300 ms.

- [ ] **Step 2: Implement the verifier.**

Reject missing D1/D2, fewer than 200 valid samples, mixed build hashes, missing model/corpus hashes, or benchmark success below the recorded sample requirement.

- [ ] **Step 3: Run the verifier against Task 5 evidence.**

Run: `python tools/g0/verify_retrieval_decision.py evidence/g0/retrieval-summary.json`

Expected: exit 0 and one policy value.

- [ ] **Step 4: Write the decision and freeze policy.**

Record all three outcomes, raw P50/P95/max, failures, and scope consequence. No later implementation may silently change the selected policy.

- [ ] **Step 5: Commit.**

Run:

```powershell
git add config/g0 docs/g0/retrieval-decision.md evidence/g0/retrieval-summary.json tools/g0
git commit -m "docs: freeze g0 retrieval decision"
```

### Task 7: Complete G0-05 photo rendering, silent AAC, and subtitle overlay

**Files:**
- Create: `android/app/src/main/java/com/xianying/g0/render/SegmentSpec.kt`
- Create: `android/app/src/main/java/com/xianying/g0/render/AudioTimelinePolicy.kt`
- Create: `android/app/src/main/java/com/xianying/g0/render/PhotoSegmentRenderer.kt`
- Create: `android/app/src/main/java/com/xianying/g0/render/BitmapSubtitleRenderer.kt`
- Test: `android/app/src/test/java/com/xianying/g0/render/AudioTimelinePolicyTest.kt`
- Test: `android/app/src/androidTest/java/com/xianying/g0/PhotoRenderTest.kt`
- Create: `tools/g0/verify_rendered_video.py`
- Test: `tools/g0/test_verify_rendered_video.py`

**Interfaces:**
- `SegmentSpec` pins 720x1280, 30 fps, H.264, AAC 48 kHz, durationMs, captionHash, and cacheKey.
- `AudioTimelinePolicy` returns `VIDEO_ORIGINAL` for clips and `SILENT_AAC` for photos.
- `verify_rendered_video.py <mp4> <expected-duration-ms>` exits 0 only for valid streams, monotonic PTS, allowed duration error, and no excessive black frames.

- [ ] **Step 1: Write failing tests for silent audio duration, caption boundary, and invalid duration.**

Assert photo duration equals video duration, a 30-second composition has 6 to 12 segments, caption visibility starts within one frame and ends within one frame, and missing audio fails output verification.

- [ ] **Step 2: Implement a six-photo composition using the fixture images.**

Create six deterministic 5-second segments and join them into a 30-second MP4. Use Media3 for rendering and MediaMuxer for the primary join. Do not add background music.

- [ ] **Step 3: Render the same composition 10 times on D1 and D2.**

Each output must be playable, around 30 seconds, have H.264 and AAC streams, and contain all six subtitles readable inside the safe region.

- [ ] **Step 4: Verify with Android tests and host ffprobe.**

Run: `python -m unittest tools/g0/test_verify_rendered_video.py -v`

Run: `android\gradlew.bat -p android connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.xianying.g0.PhotoRenderTest`

Run: `python tools/g0/verify_rendered_video.py <output.mp4> 30000`

Expected: all commands exit 0 for successful renders; any codec, stream, duration, PTS, or subtitle failure is emitted in JSONL.

- [ ] **Step 5: Commit.**

Run:

```powershell
git add android tools/g0
git commit -m "feat: add g0 photo renderer"
```

### Task 8: Complete G0-06 mixed-clip normalization and audio-video sync

**Files:**
- Create: `android/app/src/main/java/com/xianying/g0/render/MediaNormalizer.kt`
- Create: `android/app/src/main/java/com/xianying/g0/render/MixedCompositionRenderer.kt`
- Test: `android/app/src/androidTest/java/com/xianying/g0/MixedRenderTest.kt`
- Create: `tools/g0/measure_av_sync.py`
- Test: `tools/g0/test_measure_av_sync.py`

**Interfaces:**
- `MediaNormalizer.normalize(uri, range): NormalizedSegment` always returns a 720x1280, 30 fps, H.264, AAC 48 kHz segment with zero-based PTS.
- `measure_av_sync.py` returns `maxMarkerDeltaMs`, `joinDeltaMs`, `driftMs`, `videoPtsMonotonic`, and `audioPtsMonotonic`.

- [ ] **Step 1: Write failing tests for landscape normalization, 44.1 kHz conversion, non-zero start PTS, and missing-audio clip.**

Each invalid source must be normalized or return a specific error code; silent substitution is allowed only for a photo segment.

- [ ] **Step 2: Implement normalization and the mixed composition.**

Use at least three photos, three normalized clips, and the three sync markers. Apply 10 ms audio fade at segment boundaries. Keep video original audio and do not insert music.

- [ ] **Step 3: Measure PTS and marker synchronization.**

Assert join audio-video difference no more than 33 ms, marker maximum no more than 50 ms, and 30-second drift no more than 40 ms. Report each device and run separately.

- [ ] **Step 4: Run tests on both devices.**

Run: `python -m unittest tools/g0/test_measure_av_sync.py -v`

Run: `android\gradlew.bat -p android connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.xianying.g0.MixedRenderTest`

Run: `python tools/g0/measure_av_sync.py <mixed-output.mp4>`

Expected: thresholds pass or a `NO_GO_VIDEO_MIX` decision record is created.

- [ ] **Step 5: Commit.**

Run:

```powershell
git add android tools/g0
git commit -m "feat: add g0 mixed media sync proof"
```

### Task 9: Complete G0-07 warm replacement and local rerender benchmark

**Files:**
- Create: `android/app/src/main/java/com/xianying/g0/cache/SegmentCache.kt`
- Create: `android/app/src/main/java/com/xianying/g0/render/ReplacementRenderer.kt`
- Create: `android/app/src/main/java/com/xianying/g0/bench/ReplacementBenchmark.kt`
- Test: `android/app/src/test/java/com/xianying/g0/cache/SegmentCacheTest.kt`
- Test: `android/app/src/androidTest/java/com/xianying/g0/ReplacementBenchmarkTest.kt`

**Interfaces:**
- Cache key is `revision + assetFingerprint + inMs + outMs + segmentSpecHash + captionHash`.
- Cache hit requires key equality, expected file length, and SHA-256 equality.
- Warm timing starts when the replacement confirm action is clicked and ends when the new MP4 is playable and registered in MediaStore.

- [ ] **Step 1: Write failing tests for identical reuse, caption change invalidation, duration change invalidation, hash mismatch, and atomic final file registration.**

- [ ] **Step 2: Implement cache validation and atomic replacement.**

Replace only one photo in a six-segment composition with equal duration. Five unchanged segments must be cache hits. Write output under a new revision; never overwrite a valid older final output.

- [ ] **Step 3: Run 10 warm replacements on D1 and D2.**

Before each recorded run, perform one discarded replacement. Pull JSONL and verify 10 successes, P95 no more than 10 seconds, and no duplicate final MediaStore rows.

- [ ] **Step 4: Run cold replacement separately.**

Force-stop before replacement and record cold timing under a different metric. Do not compare cold samples with the 10-second warm threshold.

- [ ] **Step 5: Run tests and verify evidence.**

Run: `android\gradlew.bat -p android testDebugUnitTest connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.xianying.g0.ReplacementBenchmarkTest`

Expected: unit and instrumented tests pass; metric aggregator reports warm P95 and cold results separately.

- [ ] **Step 6: Commit.**

Run:

```powershell
git add android
git commit -m "feat: add g0 replacement benchmark"
```

### Task 10: Add G0 CI, decision report, and release gate

**Files:**
- Create: `.github/workflows/g0.yml`
- Create: `tools/g0/verify_g0.py`
- Test: `tools/g0/test_verify_g0.py`
- Create: `evidence/g0/g0-summary.json`
- Create: `docs/g0/g0-decision.md`

**Interfaces:**
- `verify_g0.py` returns exit 0 only when Tasks 2 to 9 contain a valid decision and all evidence required by the retained scope is present.
- CI unit job runs Python tests, Gradle unit tests, lint, and Debug build.
- Self-hosted device job accepts D1 and D2 evidence artifact directories and runs `verify_g0.py`.

- [ ] **Step 1: Write failing tests for complete Go, Conditional Go, No-Go video mix, and corrupted evidence.**

Assert missing license approval, missing device slot, failed checksum, fewer samples, threshold miss, and dishonest metric labels all return nonzero.

- [ ] **Step 2: Implement the G0 verifier and CI workflow.**

The verifier reads raw summary inputs, recomputes percentiles, verifies model/corpus/build hashes, and outputs one final decision plus retained scope:

- `RETAIN_FULL_G0`
- `RETAIN_CACHED_RETRIEVAL`
- `RETAIN_LIMITED_SEMANTIC`
- `RETAIN_PHOTO_ONLY`
- `STOP_PHOTO_RENDER`

- [ ] **Step 3: Run local automated verification.**

Run:

```powershell
python -m unittest discover -s tools/g0 -p "test_*.py" -v
android\gradlew.bat -p android testDebugUnitTest lintDebug assembleDebug
python tools/g0/verify_g0.py evidence/g0
```

Expected: all unit checks pass; `verify_g0.py` exits nonzero until both device evidence sets are present.

- [ ] **Step 4: Run self-hosted D1 and D2 jobs and collect real evidence.**

Upload raw JSONL as CI artifacts. Commit only sanitized JSON summaries and the written decision. Do not create a passing summary by hand.

- [ ] **Step 5: Write the final G0 decision and scope freeze.**

Record selected model, policy, render path, retained features, removed features, unresolved risks, and the exact next Beta tasks allowed by the result.

- [ ] **Step 6: Commit and tag only after verification exits 0.**

Run:

```powershell
git add .github/workflows/g0.yml tools/g0 evidence/g0 docs/g0
git commit -m "docs: record g0 verified decision"
git tag -a g0-complete -m "G0 technical pre-research verified"
```

## Self-review checklist

- [ ] Every DCL G0 item maps to one task.
- [ ] Device, corpus, model, build, thermal/cache state, and metric timing are recorded.
- [ ] 10,000 performance vectors are constructed exactly and are not used for quality evaluation.
- [ ] Photo audio and mixed video audio have separate normalization rules.
- [ ] Warm local rerender and cold rerender are separate metrics.
- [ ] Evidence collection is automated and release claims require `verify_g0` exit 0.
- [ ] Model, private media, credentials, school names, and member names are absent from Git.
