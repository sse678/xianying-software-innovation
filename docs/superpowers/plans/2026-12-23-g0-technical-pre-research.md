# 显影 Beta G0 技术预研执行计划

> 执行要求：使用 `superpowers:executing-plans` 逐任务执行。步骤使用 `- [ ]` 跟踪。

**目标：** 完成 G0-01 至 G0-07 技术预研，用可复现的真机原始证据决定 MobileCLIP 检索路线、Media3 渲染路线和 Beta 可保留范围。

**架构：** 在一个 Android G0 实验应用内放置最小模型推理、检索和渲染入口，使用独立的 `tools/g0` 证据脚本统一计算指标和检查通过条件。实验应用只验证高风险技术，不实现完整六页面产品。模型、私人素材和原始媒体证据不直接进入普通 Git，仓库保存清单、哈希、脚本和脱敏汇总。

**技术栈：** Kotlin 2.0.21、Android Gradle Plugin 8.7.3、Gradle 8.9、JDK 17、compileSdk 35、targetSdk 34、minSdk 29、ONNX Runtime Android 1.20.0、Media3 1.5.1、Room、WorkManager、Python 3、`jsonschema==4.23.0`、测试主机上的 ffprobe 和 ffmpeg。

**设计依据：** `Software Framework Design.docx` BFD v1.0 与 `软件设计清单.docx` DCL v1.0。

## 全局约束

- D1为API 29、4至6GB内存设备；D2为API 34、6至8GB内存设备。
- 模型加载后，图片编码目标为P95不超过70毫秒，批量吞吐不低于15张每秒。
- 热态查询按 `CreatePlanUseCase` 入口到Top12返回计时，在恰好10000条向量记录上的P95目标不超过300毫秒。
- 冷态查询指强制停止应用后的首次查询，包含模型和索引加载，单独报告。
- C1包含500张授权照片和20个短视频片段。
- C1-Perf精确建立10000条唯一向量记录：按素材ID排序，前120个素材各20条，其余400个各19条，确定性地打乱存储顺序。
- 输出规格为720×1280、30帧、H.264视频和AAC 48kHz音频。
- 照片片段使用等时长静音AAC；短视频保留规范化原声；Beta不添加背景音乐。
- 局部重渲指标采用热态连续10次成功替换单张照片的P95，目标不超过10秒。
- 在真机原始证据通过 `verify_g0` 前，模型性能和效果结论全部为未验证。
- 不提交私人素材、模型权重、访问令牌、学校名称和成员姓名。
- G0门未通过时执行已定义的范围缩减，不增加替代功能。

## 审查重点

- 模型不允许随测试APK分发：停止打包，先形成书面No-Go或替代模型结论。
- 模型在D1上被系统终止或未达到P95：两台设备分别报告，并切换到缓存提示或受限语义检索。
- 测试视频没有音轨、使用44.1kHz、横屏、可变帧率或非零起始PTS：规范化必须生成统一片段，或返回明确错误。
- 照片片段使用静音AAC而相邻视频有原声：每个边界必须保持PTS连续，并测量10毫秒淡入淡出。
- 写入向量或分段后、标记完成前进程被杀：恢复必须复用已提交记录或已校验文件，不产生重复。
- 热态重渲样本意外包含冷态模型加载：证据脚本拒绝该样本并要求重新测试。

---

### 任务 1：建立 G0 证据格式与百分位计算器

**文件：**
- 新建：`tools/g0/requirements.txt`
- 新建：`tools/g0/evidence_schema.json`
- 新建：`tools/g0/summarize_evidence.py`
- 测试：`tools/g0/test_summarize_evidence.py`
- 新建：`tools/g0/testdata/valid_measurements.jsonl`
- 新建：`evidence/g0/README.md`
- 修改：`.gitignore`

**接口：**
- 输入为UTF-8 JSONL，每行一条测量记录。
- `evidence_schema.json` 使用JSON Schema Draft 2020-12，固定 `schemaVersion` 为 `1.0.0`，并设置 `additionalProperties=false`。
- 输出函数为 `summarize_jsonl(text: str) -> dict`。不接受人工填写的P95记录，只接受原始样本。
- 命令为 `python tools/g0/summarize_evidence.py <input.jsonl>`。
- P50、P95、最大值只对 `metricType=latency` 或 `metricType=offset` 的成功样本计算。速率和计数输出成功数、失败数、最小值和均值；布尔指标输出真假数量和成功率。
- P95采用最近秩法：排序后取排名 `ceil(0.95 * n)`，排名从1开始。

- [x] **步骤 1：先写失败测试。**

公共必填字段固定为 `schemaVersion`、`runId`、`sampleIndex`、`gate`、`deviceSlot`、`buildSha`、`appVersion`、`cacheState`、`thermalState`、`caseId`、`metric`、`metricType`、`unit`、`value`、`success`、`errorCode`、`clockSource`、`startedAtUtc`、`finishedAtUtc`。

`gate` 取值为 `G0-02` 至 `G0-07`。`deviceSlot` 取值为 `D1`、`D2` 或 `NA`。`metricType` 取值为 `latency`、`offset`、`rate`、`count` 或 `boolean`。`unit` 取值为 `ms`、`items_per_second`、`count` 或 `boolean`。`cacheState` 取值为 `COLD`、`WARM` 或 `NOT_APPLICABLE`。`thermalState` 取值为 `NORMAL`、`WARM`、`THROTTLED` 或 `NOT_APPLICABLE`。

允许为空的追溯字段为 `modelSha`、`corpusSha`、`fixtureSha`、`configSha`、`outputSha`。非空值必须是64位小写十六进制SHA-256。`G0-03` 和 `G0-04` 必须提供模型、语料和配置哈希；`G0-05` 至 `G0-07` 必须提供测试素材、配置和输出哈希。

成功记录的 `value` 必须是合法数值且 `errorCode=null`；失败记录的 `value=null` 且 `errorCode` 必须为非空错误码。布尔值属于 `boolean` 指标，不得作为数字耗时。时间为带 `Z` 的UTC ISO-8601字符串，结束时间不得早于开始时间。`clockSource` 固定记录 `ANDROID_ELAPSED_REALTIME`、`FFPROBE_PTS` 或 `DEVICE_MONOTONIC` 中的实际来源。

断言 `[1,2,3,4]` 的P50为2，`[1..100]` 的P95为95；重复样本保留在计数中。失败样本进入失败统计，不进入成功耗时P50和P95。

- [x] **步骤 2：运行测试并确认失败。**

运行：`python -m unittest tools/g0/test_summarize_evidence.py -v`

预期：因缺少实现而失败。

- [x] **步骤 3：固定依赖和严格JSON解析。**

在 `tools/g0/requirements.txt` 固定 `jsonschema==4.23.0`。解析JSON时用 `parse_constant` 拒绝 `NaN`、`Infinity` 和 `-Infinity`；布尔值不得作为数值；非法JSON不得进入统计。

- [x] **步骤 4：实现按维度分组和确定性汇总。**

分组键固定为 `gate`、`deviceSlot`、`buildSha`、`appVersion`、`modelSha`、`corpusSha`、`fixtureSha`、`configSha`、`metric`、`metricType`、`unit`、`cacheState`、`thermalState`。空哈希统一为 `null`。

同一 `runId + metric + sampleIndex` 重复出现时失败。分组按上述键的固定字段顺序排序。每组输出 `key`、`sampleCount`、`successCount`、`failureCount`、`successRatio`、`runIds` 和类型对应的统计值。连续毫秒指标输出 `minMs`、`p50Ms`、`p95Ms`、`maxMs`；速率和计数输出 `min`、`mean`、`max`；布尔输出 `trueCount`、`falseCount`。

输出顶层结构为 `schemaVersion`、`toolVersion`、`inputSha256`、`generatedAtUtc`、`recordCount`、`invalidCount`、`groups` 和 `errors`。`inputSha256` 由原始输入字节计算。

- [x] **步骤 5：固定退出码和非有限数测试。**

退出码固定为：0表示输入合法且汇总成功；1表示格式、重复样本或完整性校验失败；2表示CLI参数或文件读取失败。失败时不得输出可被误用为通过结果的统计JSON。

补充测试覆盖：混合D1与D2、冷态与热态、不同指标必须分组；`schemaVersion` 缺失或错误失败；`NaN`、`Infinity`、字符串数字、布尔伪装数字、负数耗时、时间倒置、非法枚举、未知字段、重复样本和错误路径全部失败。

- [x] **步骤 6：运行测试并确认通过。**

运行：`python -m unittest tools/g0/test_summarize_evidence.py -v`

预期：全部测试通过。

- [x] **步骤 7：提交。**

```powershell
git add tools/g0 evidence/g0/README.md .gitignore
git commit -m "feat: add g0 evidence calculator"
```

### 任务 2：完成 G0-01 模型许可与资产清单门

**文件：**
- 新建：`docs/g0/model-license-review.md`
- 新建：`models/README.md`
- 新建：`models/manifest.example.json`
- 修改：`.gitignore`
- 测试：`tools/g0/test_model_manifest.py`
- 新建：`tools/g0/check_model_manifest.py`

**接口：**
- 清单字段为 `name`、`version`、`sourceUrl`、`sourceRevision`、`codeLicense`、`weightLicense`、`dataLicense`、`redistributableInApk`、`fileName`、`fileSize`、`sha256`、`preprocessVersion`。
- `check_model_manifest.py <manifest> <model-file>` 仅在名称和版本非空、允许分发、文件大小一致且SHA-256一致时返回0。

- [ ] **步骤 1：为有效清单、哈希错误、大小错误和禁止分发写失败测试。**

运行：`python -m unittest tools/g0/test_model_manifest.py -v`

- [ ] **步骤 2：记录MobileCLIP代码、权重和数据的官方条款。**

记录来源URL、核对日期、许可证标识、再分发结论、署名义务和转换为ONNX后的分发要求。不得把权重写成普通开源许可。

- [ ] **步骤 3：实现清单检查器并更新忽略规则。**

在 `.gitignore` 中忽略模型文件和下载语料。Git只保存清单示例、脚本和许可说明。

- [ ] **步骤 4：从官方来源取得一个模型并计算SHA-256。**

写入本地清单，不写令牌和私人URL。只有确认允许随测试APK分发时，结论为 `APPROVED_BUNDLE`；否则记录 `BLOCKED_LICENSE`，并在任务4前评估下一个许可通过的模型中英双语方案。

- [ ] **步骤 5：运行检查和测试。**

运行：`python -m unittest tools/g0/test_model_manifest.py -v`

运行：`python tools/g0/check_model_manifest.py models/local-manifest.json models/local-model-file`

预期：测试通过，所选本地模型检查返回0。

- [ ] **步骤 6：提交。**

```powershell
git add .gitignore docs/g0/model-license-review.md models tools/g0
git commit -m "docs: record model license gate"
```

### 任务 3：完成 G0-02 真机基线与确定性测试素材

**文件：**
- 新建：`docs/g0/device-matrix.md`
- 新建：`docs/g0/corpus-manifest.md`
- 新建：`fixtures/g0/README.md`
- 新建：`tools/g0/generate_sync_fixture.py`
- 测试：`tools/g0/test_fixture_manifest.py`
- 新建：`tools/g0/check_media_fixture.py`

**接口：**
- 设备身份记录非敏感安装ID、槽位 `D1` 或 `D2`、型号、SoC、内存、Android版本、SDK、构建指纹哈希和刷新率。
- 同步测试素材为8秒、720×1280、30帧，1.0秒、4.0秒、7.0秒设置1kHz提示音和白色闪光，音频为AAC 48kHz。
- 规范化测试素材为横屏1280×720、25帧、AAC 44.1kHz，并带非零音频起始PTS。

- [ ] **步骤 1：编写设备与语料清单一致性测试。**

覆盖一个D1和一个D2记录、统一模型哈希、统一语料哈希和测试素材哈希。缺失模型哈希、重复槽位、私人绝对路径和真实私人文件名必须失败。

- [ ] **步骤 2：登记真实D1、D2设备。**

通过 `adb shell getprop` 和设备设置取得属性。Git中不保存设备序列号，只保存加盐哈希。

- [ ] **步骤 3：实现确定性测试素材生成。**

ffmpeg只用于主机端生成测试素材。通过ffprobe读回采样率、帧率、尺寸、时长、起始PTS和流数量。生成的二进制测试素材保存在 `fixtures/g0`。

- [ ] **步骤 4：在Git之外准备真实授权语料。**

在 `corpus-manifest.md` 记录数量、媒体哈希、尺寸、时长、日期地点可用性和授权状态。不得提交原始文件。C1必须包含500张照片和20个短视频。按ID排序，前120个素材各生成20条性能记录，其余400个各生成19条，验证总数为10000，并以种子 `20261223` 确定性打乱。

- [ ] **步骤 5：运行测试。**

运行：`python tools/g0/generate_sync_fixture.py fixtures/g0`

运行：`python -m unittest tools/g0/test_fixture_manifest.py -v`

运行：`python tools/g0/check_media_fixture.py fixtures/g0/sync_markers.mp4`

预期：尺寸、帧率、时长、流数量和文本输出符合清单。

- [ ] **步骤 6：提交。**

```powershell
git add fixtures/g0 tools/g0 docs/g0/device-matrix.md docs/g0/corpus-manifest.md
git commit -m "test: add g0 device baselines and fixtures"
```

### 任务 4：建立 Android G0 实验工程和证据写入器

**文件：**
- 新建：`android/settings.gradle.kts`
- 新建：`android/build.gradle.kts`
- 新建：`android/gradle/libs.versions.toml`
- 新建：`android/app/build.gradle.kts`
- 新建：`android/app/src/main/AndroidManifest.xml`
- 新建：`android/app/src/main/java/com/xianying/g0/EvidenceRecorder.kt`
- 新建：`android/app/src/main/java/com/xianying/g0/Clock.kt`
- 新建：`android/app/src/main/java/com/xianying/g0/MainActivity.kt`
- 测试：`android/app/src/test/java/com/xianying/g0/EvidenceRecorderTest.kt`

**接口：**
- `MonotonicClock.elapsedNanos(): Long` 使用 `SystemClock.elapsedRealtimeNanos()`。
- `EvidenceRecorder.start(caseId)` 与 `stop(result)` 以原子方式把JSONL写入应用私有目录。
- `MainActivity` 只提供G0模型、查询、照片渲染、混剪、替换和证据导出入口。

- [ ] **步骤 1：添加依赖和匿名策略测试。**

断言包命名空间为 `com.xianying.beta`，minSdk为29，targetSdk为34，compileSdk为35；不引入云SDK和分析SDK；资源中不含学校或成员名称。

- [ ] **步骤 2：运行Gradle测试并确认工程尚未建立。**

运行：`android\gradlew.bat -p android testDebugUnitTest`

- [ ] **步骤 3：创建最小Gradle工程和证据写入器。**

使用技术栈固定版本。除诊断Activity外不增加Compose业务页面。依赖逐个加入并统一放入version catalog。

- [ ] **步骤 4：测试时间戳单调性和原子行写入。**

未调用 `stop` 时不写记录；正常停止写一条记录；并发写入使用独立运行文件。

- [ ] **步骤 5：运行测试、构建和Lint。**

运行：`android\gradlew.bat -p android testDebugUnitTest assembleDebug lintDebug`

预期：退出码为0。

- [ ] **步骤 6：提交。**

```powershell
git add android
git commit -m "feat: scaffold android g0 lab"
```

### 任务 5：完成 G0-03 MobileCLIP 图片与查询基准

**文件：**
- 新建：`android/app/src/main/java/com/xianying/g0/model/EmbeddingProvider.kt`
- 新建：`android/app/src/main/java/com/xianying/g0/model/OnnxMobileClipProvider.kt`
- 新建：`android/app/src/main/java/com/xianying/g0/bench/ImageEncodingBenchmark.kt`
- 新建：`android/app/src/main/java/com/xianying/g0/bench/QueryBenchmark.kt`
- 新建：`android/app/src/main/java/com/xianying/g0/bench/PerformanceIndex.kt`
- 测试：`android/app/src/test/java/com/xianying/g0/bench/PerformanceIndexTest.kt`
- 新建：`android/app/src/androidTest/java/com/xianying/g0/MobileClipBenchmarkTest.kt`
- 新建：`docs/g0/retrieval-runbook.md`

**接口：**
- `EmbeddingProvider.embedImage(bitmap: Bitmap): FloatArray`
- `EmbeddingProvider.embedText(prompt: String): FloatArray`
- `CachedPromptProvider.lookup(themeKey: String): FloatArray`
- `PerformanceIndex.build(baseVectors, orderedAssetIds): List<IndexedVector>` 精确生成10000条记录。
- 查询模式为 `DYNAMIC_PROMPT` 和 `CACHED_PROMPT`，分别记录指标。

- [ ] **步骤 1：为10000条构造、确定性打乱、单位范数和缓存一致性写失败测试。**

断言前120个素材各20条，后400个各19条，总数为10000；两次构造顺序一致；缓存向量不可变。

- [ ] **步骤 2：实现ONNX推理器和诊断入口。**

仅在清单校验通过后从应用资产加载模型。单独记录模型加载。输入尺寸、张量形状或输出维度不符合清单时立即失败。

- [ ] **步骤 3：实现冷热查询测量。**

热态从解析或提示查找前开始，到评分和MMR返回Top12结束。冷态在 `adb shell am force-stop` 后首次调用，包含模型和索引加载。结果界面首帧不计入服务指标。

- [ ] **步骤 4：实现图片编码基准。**

从位图读取和解码前开始，到向量归一化和记录生成结束。D1、D2各运行至少100张代表素材，并先丢弃一组预热样本。

- [ ] **步骤 5：运行测试并收集原始证据。**

运行：`android\gradlew.bat -p android testDebugUnitTest connectedDebugAndroidTest`

每种支持的查询模式在D1、D2各采集至少200个有效热态样本。通过应用私有证据导出获得JSONL，记录中不写私人文件名。

- [ ] **步骤 6：只提交脚本、测试和脱敏汇总。**

```powershell
git add android docs/g0/retrieval-runbook.md evidence/g0
git commit -m "feat: add mobileclip g0 benchmark"
```

### 任务 6：完成 G0-04 检索决策与策略配置

**文件：**
- 新建：`evidence/g0/retrieval-summary.json`
- 新建：`config/g0/retrieval-policy.json`
- 新建：`docs/g0/retrieval-decision.md`
- 测试：`tools/g0/test_retrieval_decision.py`
- 新建：`tools/g0/verify_retrieval_decision.py`

**接口：**
- 策略取值为 `DYNAMIC_GO`、`CACHED_GO` 或 `LIMITED_SEMANTIC`。
- 验证器从原始记录重新计算D1、D2冷热P95，并与所选策略比较。

- [ ] **步骤 1：为三种结果写失败测试。**

`DYNAMIC_GO` 要求两种动态模式热态P95均不超过300毫秒；`CACHED_GO` 要求缓存模式不超过300毫秒；缓存扫描仍超过300毫秒时必须选择 `LIMITED_SEMANTIC`。

- [ ] **步骤 2：实现验证器。**

缺失D1或D2、有效样本少于200、构建哈希混杂、模型或语料哈希缺失时拒绝。

- [ ] **步骤 3：对任务5证据运行验证器。**

运行：`python tools/g0/verify_retrieval_decision.py evidence/g0/retrieval-summary.json`

预期：返回0并产生一个策略值。

- [ ] **步骤 4：记录并冻结决策。**

记录三种结果的P50、P95、最大值、失败项和范围影响。后续实现不得静默修改策略。

- [ ] **步骤 5：提交。**

```powershell
git add config/g0 docs/g0/retrieval-decision.md evidence/g0/retrieval-summary.json tools/g0
git commit -m "docs: freeze g0 retrieval decision"
```

### 任务 7：完成 G0-05 照片渲染、静音AAC和字幕叠加

**文件：**
- 新建：`android/app/src/main/java/com/xianying/g0/render/SegmentSpec.kt`
- 新建：`android/app/src/main/java/com/xianying/g0/render/AudioTimelinePolicy.kt`
- 新建：`android/app/src/main/java/com/xianying/g0/render/PhotoSegmentRenderer.kt`
- 新建：`android/app/src/main/java/com/xianying/g0/render/BitmapSubtitleRenderer.kt`
- 测试：`android/app/src/test/java/com/xianying/g0/render/AudioTimelinePolicyTest.kt`
- 测试：`android/app/src/androidTest/java/com/xianying/g0/PhotoRenderTest.kt`
- 新建：`tools/g0/verify_rendered_video.py`
- 测试：`tools/g0/test_verify_rendered_video.py`

**接口：**
- `SegmentSpec` 固定720×1280、30帧、H.264、AAC 48kHz、durationMs、captionHash和cacheKey。
- `AudioTimelinePolicy` 对视频返回 `VIDEO_ORIGINAL`，对照片返回 `SILENT_AAC`。
- `verify_rendered_video.py <mp4> <expected-duration-ms>` 仅在流有效、PTS单调、时长误差合规和黑帧合规时返回0。

- [ ] **步骤 1：为静音时长、字幕边界和非法时长写失败测试。**

照片音频时长必须等于视频时长；30秒成片有6至12个镜头；字幕开始和结束误差各不超过1帧；缺少音轨时输出检查失败。

- [ ] **步骤 2：实现六张照片的分段成片。**

建立六个5秒片段并拼接为30秒MP4。主路径使用Media3渲染、MediaMuxer拼接，不添加背景音乐。

- [ ] **步骤 3：在D1、D2各渲染10次。**

每次输出必须可播放，时长约30秒，包含H.264和AAC，六条字幕完整位于安全区。

- [ ] **步骤 4：使用Android测试和主机ffprobe验证。**

运行：`python -m unittest tools/g0/test_verify_rendered_video.py -v`

运行：`android\gradlew.bat -p android connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.xianying.g0.PhotoRenderTest`

运行：`python tools/g0/verify_rendered_video.py <output.mp4> 30000`

- [ ] **步骤 5：提交。**

```powershell
git add android tools/g0
git commit -m "feat: add g0 photo renderer"
```

### 任务 8：完成 G0-06 混剪规范化与音画同步

**文件：**
- 新建：`android/app/src/main/java/com/xianying/g0/render/MediaNormalizer.kt`
- 新建：`android/app/src/main/java/com/xianying/g0/render/MixedCompositionRenderer.kt`
- 测试：`android/app/src/androidTest/java/com/xianying/g0/MixedRenderTest.kt`
- 新建：`tools/g0/measure_av_sync.py`
- 测试：`tools/g0/test_measure_av_sync.py`

**接口：**
- `MediaNormalizer.normalize(uri, range): NormalizedSegment` 总是生成720×1280、30帧、H.264、AAC 48kHz、起始PTS为0的片段。
- `measure_av_sync.py` 返回 `maxMarkerDeltaMs`、`joinDeltaMs`、`driftMs`、`videoPtsMonotonic` 和 `audioPtsMonotonic`。

- [ ] **步骤 1：为横屏、44.1kHz、非零起始PTS和无音轨视频写失败测试。**

规范化必须成功或返回明确错误码。只有照片片段允许生成静音替代音轨。

- [ ] **步骤 2：实现规范化和混合成片。**

使用至少三张照片、三个规范化视频和三个同步标记。边界应用10毫秒音频淡入淡出。视频保留原声，不添加音乐。

- [ ] **步骤 3：测量PTS和标记同步。**

拼接点音视频差不超过33毫秒；标记最大偏差不超过50毫秒；30秒漂移不超过40毫秒。每台设备、每次运行分别报告。

- [ ] **步骤 4：在两台设备上运行。**

运行：`python -m unittest tools/g0/test_measure_av_sync.py -v`

运行：`android\gradlew.bat -p android connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.xianying.g0.MixedRenderTest`

运行：`python tools/g0/measure_av_sync.py <mixed-output.mp4>`

预期：达到阈值，或生成 `NO_GO_VIDEO_MIX` 决策记录。

- [ ] **步骤 5：提交。**

```powershell
git add android tools/g0
git commit -m "feat: add g0 mixed media sync proof"
```

### 任务 9：完成 G0-07 热态替换与局部重渲基准

**文件：**
- 新建：`android/app/src/main/java/com/xianying/g0/cache/SegmentCache.kt`
- 新建：`android/app/src/main/java/com/xianying/g0/render/ReplacementRenderer.kt`
- 新建：`android/app/src/main/java/com/xianying/g0/bench/ReplacementBenchmark.kt`
- 测试：`android/app/src/test/java/com/xianying/g0/cache/SegmentCacheTest.kt`
- 测试：`android/app/src/androidTest/java/com/xianying/g0/ReplacementBenchmarkTest.kt`

**接口：**
- 缓存键为 `revision + assetFingerprint + inMs + outMs + segmentSpecHash + captionHash`。
- 缓存命中必须同时满足键、文件长度和SHA-256一致。
- 热态从点击确认替换开始，到新MP4可播放并登记MediaStore结束。

- [ ] **步骤 1：为相同缓存复用、字幕变化失效、时长变化失效、哈希错误和原子登记写失败测试。**

- [ ] **步骤 2：实现缓存校验与原子替换。**

在六镜头成片中替换一个等时长照片镜头。其余五段必须命中缓存。新输出写为新修订，不覆盖旧成片。

- [ ] **步骤 3：在D1、D2各执行10次热态替换。**

记录前先执行一次不纳入统计的替换。拉取JSONL，验证10次成功、P95不超过10秒、MediaStore无重复最终记录。

- [ ] **步骤 4：单独执行冷态替换。**

每次先强制停止应用。冷态使用不同指标，不与10秒热态阈值混合。

- [ ] **步骤 5：运行测试和证据验证。**

运行：`android\gradlew.bat -p android testDebugUnitTest connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.xianying.g0.ReplacementBenchmarkTest`

- [ ] **步骤 6：提交。**

```powershell
git add android
git commit -m "feat: add g0 replacement benchmark"
```

### 任务 10：增加 G0 CI、决策报告与发布门

**文件：**
- 新建：`.github/workflows/g0.yml`
- 新建：`tools/g0/verify_g0.py`
- 测试：`tools/g0/test_verify_g0.py`
- 新建：`evidence/g0/g0-summary.json`
- 新建：`docs/g0/g0-decision.md`

**接口：**
- `verify_g0.py` 仅在任务2至9有有效决策，且保留范围所需的全部证据齐全时返回0。
- CI单元任务运行Python测试、Gradle单元测试、Lint和Debug构建。
- 自托管真机任务读取D1、D2证据目录并运行 `verify_g0.py`。

- [ ] **步骤 1：为完整Go、Conditional Go、混剪No-Go和损坏证据写失败测试。**

缺失许可、缺失设备槽位、校验失败、样本不足、阈值未达和指标标签不实都必须返回非零。

- [ ] **步骤 2：实现验证器和CI工作流。**

验证器从原始输入重新计算百分位，检查模型、语料和构建哈希，输出最终决策和保留范围：`RETAIN_FULL_G0`、`RETAIN_CACHED_RETRIEVAL`、`RETAIN_LIMITED_SEMANTIC`、`RETAIN_PHOTO_ONLY` 或 `STOP_PHOTO_RENDER`。

- [ ] **步骤 3：运行本地自动验证。**

```powershell
python -m unittest discover -s tools/g0 -p "test_*.py" -v
android\gradlew.bat -p android testDebugUnitTest lintDebug assembleDebug
python tools/g0/verify_g0.py evidence/g0
```

预期：单元测试通过；D1、D2证据不齐时 `verify_g0.py` 返回非零。

- [ ] **步骤 4：运行自托管D1、D2任务并采集真实证据。**

原始JSONL作为CI产物上传。Git只提交脱敏JSON汇总和书面决策，不手工制作通过结果。

- [ ] **步骤 5：编写最终G0决策与范围冻结。**

记录模型、检索策略、渲染路径、保留功能、移除功能、遗留风险和允许进入的Beta任务。

- [ ] **步骤 6：验证通过后提交并打标签。**

```powershell
git add .github/workflows/g0.yml tools/g0 evidence/g0 docs/g0
git commit -m "docs: record g0 verified decision"
git tag -a g0-complete -m "G0 technical pre-research verified"
```

## 自检清单

- [ ] DCL中的每个G0项均对应一个任务。
- [ ] 证据记录包含设备、语料、模型、构建、温度与缓存状态和计时口径。
- [ ] 10000条性能向量精确构造，不进入质量评测。
- [ ] 照片音频和混合视频音频使用分别定义的规则。
- [ ] 热态局部重渲与冷态替换分开统计。
- [ ] 证据采集自动化，完成结论必须由 `verify_g0` 返回0支持。
- [ ] Git不含模型、私人媒体、凭据、学校名称和成员姓名。
