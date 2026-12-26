# P0 核心闭环执行状态（DCL 表 3-1）

> 状态一律使用 DCL 第八章五态：**未开始 / 进行中 / 阻塞 / 待评审 / 通过**。
> 「完成以测试证据、生成文件或正式结论为依据」：当前无任何 P0 项为「通过」——所有真机验收（D1/D2、adb、C1 语料）未执行，本地结果仅为离线构建/单测，且尚未形成 CI artifact 留档。
> 最近更新：2026-12-26（P0 审查后按优先级第二轮修复）。

## 1. 五态总览

| 状态 | 数量 | 项目 |
|---|---|---|
| 通过 | 0 | — |
| 待评审（本地证据齐备，缺真机/评审） | 7 | P0-04、P0-05、P0-09、P0-10、P0-12、P0-13、P0-17 |
| 进行中（有代码/单测，完成标准有缺口） | 12 | P0-01、P0-02、P0-03、P0-06、P0-07、P0-08、P0-11、P0-14、P0-16、P0-18、P0-19、P0-20 |
| 阻塞 | 1 | P0-15（视频混剪受 G0-06 未验证，按 BFD 13.4 冻结为照片路径） |
| 未开始 | 0 | — |

## 2. 逐项状态（P0-01 至 P0-20）

| 编号 | 任务 | DCL 完成标准 | 状态 | 实现证据 | 测试证据 | 未闭合缺口 |
|---|---|---|---|---|---|---|
| P0-01 | Android 工程骨架 | Kotlin/Compose/Navigation/ViewModel，离线可构建 | 进行中 | `android/app/build.gradle.kts`（Compose/Nav/ViewModel 依赖）；`beta/ui/MainActivity.kt` 六路由 | 本地 `testDebugUnitTest` 32 套件/218 tests/0 失败、lint 0 errors、`assembleDebug`/`assembleDebugAndroidTest` 通过 | **ViewModel 未落地**（HX-P0-13）；真机未跑 |
| P0-02 | API 29/33/34 权限处理 | 完整、部分、拒绝和文件导入路径可用 | 进行中 | `Permissions.kt`（已移除 ACCESS_MEDIA_LOCATION；API33+ 仅图片→SELECTED 图片范围）；`WelcomeScreen.kt`；`ImportAssetsUseCase.kt` | `PermissionMatrixTest.kt` 编译通过（含 image-only 用例）；JVM 单测通过 | 需 API33/34 真机验证部分范围与 UI 隐藏视频入口 |
| P0-03 | MediaStore 增量扫描 | 新增、修改、删除核对、存储代次和访问范围 | 进行中 | `beta/data/scan/*`、`MediaSyncWorker.kt`、`ScanReconciler.kt` | JVM 单测（`ScanQueryBuilderTest`/`ScanReconcilerTest` 等）通过；`MediaStoreScannerTest` 编译通过 | 缺**存储代次/卷变化全量核对**与扫描统计字段（B-P0-07）；真机未跑 |
| P0-04 | Room 数据模型 | 素材、向量、事件、EDL、字幕、任务和缓存状态 | 待评审 | `beta/data/db/{Entities,Daos,Mappers,XianyingDatabase}.kt`；`schemas/.../1.json` | `MappersTest`/`ScanReconcilerTest` 等 JVM 通过；`XianyingDaoTest` 编译通过 | 真机 DAO 契约未执行 |
| P0-05 | 唯一 media-sync-coordinator | desiredGeneration 与 completedGeneration 持续收敛 | 待评审 | `MediaSyncWorker.kt`（`media-sync-coordinator` 唯一任务、代次收敛循环） | JVM 单测通过；`MediaSyncRecoveryTest` 编译通过 | 真机三检查点未执行 |
| P0-06 | 九状态机和任务恢复 | 状态附 flowType/reasonCode，恢复无重复 | 进行中 | `ProjectStateMachine.kt`、`RenderResumePlanner.kt`、`RenderWorker.kt` | `ProjectStateMachineTest`/`RenderResumePlannerTest` JVM 通过；`RenderWorkerRecoveryTest` 编译通过 | `CreatePlanUseCase` 跨 DAO 写入非事务（HX-P0-14）；`RenderWorker` fallback 后 DB 片段记录不一致（HX-P0-08）；真机检查点未执行 |
| P0-07 | 图片向量编码和幂等入库 | 相同指纹、模型和预处理版本不重复编码 | 进行中 | `AssetEncoder.kt`（fingerprint+modelVersion+preprocessVersion 幂等查重）；`OnnxMobileClipProvider.kt`（模型/分词器 SHA-256 校验） | JVM 单测（`CachedPromptProviderTest` 等）通过 | `AssetEncoder` 单张异常隔离不足且无测试（HX-P0-06）；`prompt_vectors.json` 运行时未哈希校验（B-P0-09）；真机推理未跑 |
| P0-08 | 事件图谱 | 增量邻域更新，失败不阻塞基础检索 | 进行中 | `EventBuilder.kt`（时间/地点/视觉邻域） | `EventBuilderTest` JVM 通过 | **`MediaSyncWorker.rebuildEvents` 无隔离，异常会使同步 FAILED 阻断检索**（B-P0-08）；无失败隔离测试 |
| P0-09 | 本地中文意图解析 | 完整/部分识别/暂不支持三状态 | 待评审 | `IntentParser.kt`、`ConceptDictionary.kt` | `IntentParserTest` JVM 通过；`UseCasesTest` 覆盖 | 仅本地单测，无真机/评审记录 |
| P0-10 | 语义/时间和质量检索 | 初始权重 0.65/0.20/0.15，MMR 与 Top12 | 待评审 | `RetrievalService.kt` | `RetrievalServiceTest` JVM 通过 | 真机性能门槛未测（G0-04 未验证） |
| P0-11 | 锚点选择与事件扩展 | 1–3 个锚点、得分理由及扩展集合 | 进行中 | `AnchorPlanner.kt`（1–3 锚点+reasons）；`NarrativePlanner.kt`（隐式扩展） | `AnchorPlannerTest` JVM 通过 | **结果无「扩展集合」字段**；`AnchorsScreen` 不展示锚点/理由/证据事实（B-P0-11） |
| P0-12 | 本地模板叙事规划 | 开场、铺垫、展开、高点和收束，不依赖云端 | 待评审 | `NarrativePlanner.kt`（五角色模板） | `NarrativePlannerTest` JVM 通过 | 真机未跑 |
| P0-13 | 确定性 EDL 校验器 | 数量、时长、角色、重复、事件与授权约束 | 待评审 | `EdlValidator.kt` | `EdlValidatorTest` JVM 通过 | 真机未跑 |
| P0-14 | 证据字幕 | 绑定用户输入、元数据、事件或待确认建议 | 进行中 | `CaptionService.kt`（仅 CONFIRMED 入片）；`EditPlanUseCase.kt`、`UseCaseSupport.kt` | `CaptionServiceTest` JVM 通过 | 仅 USER_INPUT/LOCAL_METADATA 两种来源，缺 EVENT_TAG/MODEL_SUGGESTION/PENDING 流程（B-P0-12） |
| P0-15 | 照片与短视频分段渲染 | 照片静音 AAC，视频保留原声，不加背景音乐 | 阻塞 | 照片：`PhotoSegmentRenderer.kt`；视频规范化/混剪：`MediaNormalizer.kt`、`MixedCompositionRenderer.kt` 存在但未接入 `RenderWorker` | 照片路径 JVM/编译通过 | **G0-06 未验证，按 BFD 13.4 冻结为照片路径**；短视频保留原声未交付 |
| P0-16 | 字幕叠加和音画同步 | 字幕误差≤1帧，拼接点同步偏差≤33ms | 进行中 | `verify_rendered_video.py`（帧严格判定、镜头 6–12、字幕窗口按时间区间、AV 拼接点 ≤33.3ms、`--gate-mode`、ffmpeg/ffprobe 返回码、`N/A` PTS）；`PhotoRenderTest.kt`（33 333µs、写 G0-05 证据与 film）；`SegmentConcatenator.kt`（严格异常/释放）；`RenderWorker.kt` | `test_verify_rendered_video.py` 113 tests OK；JVM 218 tests OK | 主机 `verify_rendered_video.py --gate-mode` 尚未接入 CI/编排；`PhotoRenderTest` 6 镜头/字幕起止未做设备实拍检测；真机 D1/D2 10 次成片未执行；G0-05 证据需 `verify_g0.py` 复核 |
| P0-17 | 镜头替换与字幕修改 | 生成新修订，保留其他镜头和有效缓存 | 待评审 | `EditPlanUseCase.kt`（新修订、ABORT 防覆盖） | `UseCasesTest` JVM 通过 | 真机编辑流程未跑 |
| P0-18 | 局部重渲与重新导出 | 分段校验、拼接并原子写入系统相册 | 进行中 | `SegmentCacheVerifier.kt`、`RenderResumePlanner.kt`、`ExportRegistrar.kt` | `SegmentCacheVerifierTest` JVM 通过；`RenderWorkerRecoveryTest` 编译通过 | `ExportRegistrar` 未回读校验/忽略 `update` 返回值且无测试（B-P0-10）；导出非幂等、非原子（HX-P0-07）；10 秒指标未测 |
| P0-19 | 六页面完整流程 | 权限、进度、意图、锚点、成片、编辑形成闭环 | 进行中 | 六路由存在（`MainActivity.kt`）；`ScanScreen`/`IntentScreen`/`AnchorsScreen`/`PreviewScreen`/`EditScreen`/`WelcomeScreen` | 页面 UI 测试（PermissionMatrixTest 部分）编译通过；`BetaE2ETest` 编译通过 | `AnchorsScreen` 缺锚点候选/理由/证据事实展示（B-P0-11）；页面冒烟/E2E 未执行 |
| P0-20 | 隐私与匿名控制 | Beta 不联网，不上传素材，界面和包体匿名 | 进行中 | 源清单仅 4 项媒体权限+1 项移除声明，无 INTERNET/ACCESS_MEDIA_LOCATION；g0 实验台 `exported=false`；APK 打包 4 份许可/署名与 pinned `runtime-assets.json`；`prepareMobileClipAssets` 强制重跑校验并校验 `runtime-assets.json` SHA | `ManifestPolicyTest`、`AssetPackagingTest` JVM 通过（32 套件/218 tests） | 合并清单仍含 WorkManager 注入的 `ACCESS_NETWORK_STATE/WAKE_LOCK/RECEIVE_BOOT_COMPLETED`（已在 `docs/p0/privacy-manifest-baseline.md` 登记）；未做 APK 层自动断言；真机隐私检查未执行 |

## 3. 本轮（2026-12-26 第二轮）已关闭/推进的问题

- **B-P0-01 / B-P0-03 / B-P0-05 / HX-P0-09 / HX-P0-10**：`verify_rendered_video.py` 统一 FPS=30 推导的帧容差（1000/30ms）、黑帧 >1 帧失败（`blackdetect d=0.0335`）、严格帧对齐（>0.03 帧即 `SHOT_FRAME_ALIGNMENT`）、字幕窗口按时间区间匹配、`--gate-mode` 强制 shots/subtitles、`check_av_joins` 校验拼接点 A/V ≤33.3ms、`--help` 返回 0、`duration=N/A` 归 `DURATION_MISSING`；`test_verify_rendered_video.py` 113 tests OK。
- **B-P0-02（部分）**：`PhotoRenderTest` 10 次循环每轮写 G0-05 证据（`render.photo.latency`，带 fixture/config/outputSha）并把成片保存到 `evidence/g0-05/film-<i>.mp4`；`run_android_benchmarks.ps1` 新增 `photoRun`（要求 10 样本 + 10 成片）与 29 条 PS 断言（已跑 29/0）。主机的 `verify_rendered_video.py --gate-mode` 接入 CI 待补。
- **B-P0-13（部分）**：移除 `ACCESS_MEDIA_LOCATION`（清单/Permissions/测试），`com.xianying.g0.MainActivity` 改 `exported=false`，移除 WorkManager 注入的 `FOREGROUND_SERVICE`；`ManifestPolicyTest` 固化源清单；合并清单剩余权限登记到 `docs/p0/privacy-manifest-baseline.md`。
- **B-P0-14 / HX-P0-04**：`prepareMobileClipAssets` 增加 `outputs.upToDateWhen { false }` + `inputs.property` 强制重跑；校验并固定 `runtime-assets.json` SHA-256（`f1a279…`）；`AssetPackagingTest` 读取 `models/runtime-assets.json` 核对生成资产与静态资产哈希。
- **B-P0-06（代码）**：API33+ 仅图片授权映射为图片范围（`SELECTED` + `includeVideo=false`），`PermissionMatrixTest` 新增 image-only / video-only 用例（真机待跑）。
- **HX-P0-01 / HX-P0-02 / HX-P0-11（部分）**：`SegmentConcatenator` 比较 `csd-0/csd-1`/帧率/AAC profile、要求每段音视频轨均存在；`SegmentConcatenator` 与 `MediaNormalizer` 的 `finally` 保证 `release()` 总被执行（主异常保留、次生 `addSuppressed`）。
- **HX-P0-03**：`verify_g0.py` 在 `p95Ms`/`mean` 为 `None` 时不比较；新增 3 个全失败样本用例，无 `GATE_ERROR`/exit 2 崩溃。
- **B-P0-15（部分）**：本文件按 DCL 五态重写，删除超证据的「本地验证通过」表述，改为列出证据与缺口。

## 4. 仍未关闭（下一批，按优先级）

- **阻断级残留**：B-P0-02 的主机校验接入（`g0.yml` 中用 `verify_rendered_video.py --gate-mode` 校验拉回的 `g0-05/film-*.mp4`）与真机 10 次实测。
- **严重**：B-P0-04（严格异常无纯函数/设备测试）；B-P0-06（API33 真机验证）；B-P0-07；B-P0-08；B-P0-09（G0-02 证据写入端、`prompt_vectors` 运行时哈希、G0-05 证据已写但发布门校验链未跑）；B-P0-10；B-P0-11；B-P0-14（APK 层自动断言）；HX-P0-05、HX-P0-06、HX-P0-07、HX-P0-08、HX-P0-12、HX-P0-13、HX-P0-14。
- **一般**：B-P0-12、B-P0-16、HX-P0-15（执行产物留档）。
- **外部阻塞**：D1/D2 真机、adb、C1 语料、API33 设备；G0-05/06/07 决策未验证前 P0-15 继续冻结为照片路径。
