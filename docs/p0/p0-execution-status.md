# P0 核心闭环执行状态（DCL 表 3-1）

> 状态图例：`代码完成` / `本地验证通过` / `真机挂起`（无 D1/D2 与 adb）。
> 完成以测试证据、生成文件或正式结论为依据；**本轮所有真机验收项均未执行**，不构成验收通过。

## 1. 逐项状态（P0-01 至 P0-20）

| 编号 | 任务 | 实现与测试证据 | 状态 |
|---|---|---|---|
| P0-01 | Android 工程骨架 | `android/`（Kotlin/Compose/AGP）、`app-debug.apk`；`testDebugUnitTest` 31 套件/215 tests 0 失败 | 本地验证通过 |
| P0-02 | API 29/33/34 权限 | `beta/ui/Permissions.kt`、`beta/ui/WelcomeScreen.kt`、`androidTest/.../ui/PermissionMatrixTest.kt`（编译通过） | 代码完成，真机挂起 |
| P0-03 | MediaStore 增量扫描 | `beta/data/scan/*`（ScanQueryBuilder/ScanRowMapper/ScanReconciler/QualityScorer + 单测）、`MediaStoreScannerTest` | 代码完成，真机挂起 |
| P0-04 | Room 数据模型 | `beta/data/db/*`、`schemas/` 导出、`XianyingDaoTest`（编译通过） | 代码完成，真机挂起 |
| P0-05 | 唯一 media-sync-coordinator | `beta/data/sync/MediaSyncWorker.kt`、`ScanReconciler`、`MediaSyncRecoveryTest` | 代码完成，真机挂起 |
| P0-06 | 九状态机与任务恢复 | `beta/domain/state/ProjectStateMachine.kt` + 单测、`RenderResumePlanner`、`RenderWorkerRecoveryTest` | 代码完成，真机挂起 |
| P0-07 | 图片向量编码与幂等入库 | `beta/data/index/AssetEncoder.kt`；本轮：`EvidenceRecorder` 按 gate 强制必填哈希与 `outputSha`、`OnnxMobileClipProvider` 加载前校验模型/分词器/静态资产 SHA-256、`CachedPromptProvider` 完整性（6 主题/512 维/schema/modelFile） | 代码完成，真机推理挂起 |
| P0-08 | 事件图谱 | `beta/domain/event/EventBuilder.kt` + 单测 | 本地验证通过 |
| P0-09 | 中文意图解析 | `beta/domain/intent/{IntentParser,ConceptDictionary}.kt` + 单测 | 本地验证通过 |
| P0-10 | 语义/时间/质量检索 | `beta/domain/retrieval/RetrievalService.kt`（0.65/0.20/0.15 + MMR Top12）+ 单测 | 本地验证通过，真机性能未测 |
| P0-11 | 锚点选择与事件扩展 | `beta/domain/anchor/AnchorPlanner.kt` + 单测 | 本地验证通过 |
| P0-12 | 本地模板叙事规划 | `beta/domain/narrative/NarrativePlanner.kt` + 单测 | 本地验证通过 |
| P0-13 | 确定性 EDL 校验器 | `beta/domain/edl/EdlValidator.kt` + 单测 | 本地验证通过 |
| P0-14 | 证据字幕 | `beta/domain/caption/CaptionService.kt` + 单测 | 本地验证通过 |
| P0-15 | 照片与短视频分段渲染 | 照片：`g0/render/PhotoSegmentRenderer.kt`；短视频：G0-06 `MediaNormalizer`/`MixedCompositionRenderer` 代码存在但 G0-06 决策未验证，**Beta `RenderWorker` 仅走照片路径（BFD 13.4 降级，不启用视频）** | 照片代码完成，混剪待 G0-06，真机挂起 |
| P0-16 | 字幕叠加与音画同步 | 本轮收紧：`tools/g0/verify_rendered_video.py`（时长容差 33ms、黑帧 ≥0.034s、检查 ffmpeg/ffprobe 返回码、`N/A` PTS 归 PTS_MISSING、镜头 6–12、帧对齐、字幕窗口 ≤1 帧）；`PhotoRenderTest` 容差 33 333µs；`RenderWorker.verifyDuration` 33ms；`SegmentConcatenator` 不吞 muxer 异常、非单调 PTS 抛 `PTS_NON_MONOTONIC`、段间格式校验 | 代码+单测通过，真机成片挂起 |
| P0-17 | 镜头替换与字幕修改 | `beta/usecase/EditPlanUseCase.kt`（新修订、ABORT 防覆盖）+ 用例单测 | 本地验证通过 |
| P0-18 | 局部重渲与重新导出 | `beta/data/cache/SegmentCacheVerifier.kt`、`RenderResumePlanner`、`ExportRegistrar`（原子登记）；10 秒局部重渲指标未测 | 代码完成，真机挂起 |
| P0-19 | 六页面完整流程 | `beta/ui/{Welcome,Scan,Intent,Anchors,Preview,Edit}Screen.kt`、`BetaE2ETest`（编译通过） | 代码完成，冒烟/真机挂起 |
| P0-20 | 隐私与匿名控制 | `AndroidManifest.xml` 最小权限、无网络权限、`ProjectPolicyTest`；本轮：APK 打包 4 份模型许可/署名（`assets/mobileclip/licenses|notices`，`AssetPackagingTest` 校验哈希） | 本地验证通过，真机隐私检查挂起 |

## 2. 本轮（2026-12-26）新增/修改与验证

- `tools/g0/verify_rendered_video.py` + `test_verify_rendered_video.py`：判据收紧到 BFD 表 7-1（≤1 帧/黑帧 ≤1 帧），新增镜头数、帧对齐、字幕窗口校验；69 tests OK。
- `SegmentConcatenator.kt`、`PhotoRenderTest.kt`、`RenderWorker.kt`：P0-16 判据与异常语义修复。
- `EvidenceRecorder.kt`：gate 必填哈希契约（G0-02/03/04 需 model/corpus/config；G0-05/06/07 需 fixture/config/output；G0-05/06/07 需 `outputSha`）。
- `OnnxMobileClipProvider.kt`、`EmbeddingProvider.kt`：模型/分词器哈希校验与缓存向量完整性校验。
- `android/app/build.gradle.kts`：许可/署名打包进 APK、静态模型资产哈希校验、测试依赖 `prepareMobileClipAssets`。
- `AssetPackagingTest.kt`（新）、`EvidenceRecorderTest.kt`（+1）、`CachedPromptProviderTest.kt`（+1）。
- 本地门禁：`testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest` exit 0；31 套件 / 215 tests / 0 failures；lint 0 errors；APK 内含 4 份许可/署名。

## 3. 未执行 / 待真机与外部依赖

- P0-02/03/04/05/06/07/15/16/18/19/20 的真机测试与验收（D1/D2、adb、C1 语料均未就绪）。
- P0-18 "10 秒局部重渲" 指标与 P0-10 检索 P95 性能门槛需真机证据（G0-06/07 决策未验证）。
- P0-15 短视频混剪在 G0-06 通过前按 BFD 13.4 降级为照片路径，不启用视频段渲染。
- P0-19 页面冒烟（emulator/真机）未执行；P0 质量项 Q0-01~10 见 `软件设计清单.docx` 与 `docs/g0/` 对应记录。
