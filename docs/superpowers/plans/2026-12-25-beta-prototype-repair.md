# 显影 Beta 修缮执行计划：1·15 初赛原型

> 状态图例：`- [ ]` 未完成；`- [x]` 已完成。验收以命令退出码与真机证据为准，代码完成不等于验收通过。

**目标：** 按 BFD v1.0 落地五层架构与照片成片纵向真链（授权→扫描索引→意图→锚点→规划→渲染→编辑→导出），交付 2027-01-15 初赛"策划书 + 有限原型"。

**硬约束（用户锁定）：**
1. G0-05（照片渲染、静音AAC、字幕叠加）为硬阻断门禁：真机证据通过前，渲染路径不得标记验收通过。
2. 性能与效果结论必须有真机原始证据；本轮无真机，全部标注"未验证"。
3. 代码完成不代替验收；G0 计划任务 5 步骤 5 与任务 6–10 保持未勾选。
4. 项目与任务状态来自持久化九状态机，不允许界面内存态冒充。
5. UI 只调用用例层，业务逻辑不下沉到 Composable。
6. 先通一条真实纵向链，再扩展页面细节。
7. 禁止假数据、禁止空按钮；每个可见入口必须连接真实用例。
8. 无证据事实不进入字幕与成片。
9. 编辑只重渲受影响分段（增量重渲），缓存键+大小+SHA-256 三重校验。
10. 强杀后从数据库断点恢复，无重复、无损坏。
11. 异常提示脱敏：不暴露文件路径、模型内部地址、私人文本。
12. 本地单元测试与真机测试分离；真机测试本轮编写、设备到位后执行。
13. 不自动 commit / push。

**环境事实（已核实）：**
- SDK：`C:\Users\ZR\Documents\Codex\2026-12-23\new-chat\work\android-sdk`（local.properties 指向，不入库）。
- 模型：`XIANYING_MODEL_DIR=...\work\models\mobileclip-s0`；Gradle 缓存：`GRADLE_USER_HOME=...\work\gradle-home`。
- 真机：D1/D2 未连接（device-matrix 保持 BLOCKED_EXTERNAL_DEVICE）；C1 语料缺失。
- ffprobe/ffmpeg：测试主机 PATH 未发现，主机侧视频校验工具的本机实测挂起。

## 任务 A：工程基线（配置）

- [x] 步骤 1：local.properties 指向现有 SDK；基线 `testDebugUnitTest` exit 0。
- [x] 步骤 2：版本目录与构建脚本加入 Compose/Room/WorkManager/Media3/Coil/KSP（锁定版本）。
- [x] 步骤 3：`assembleDebug testDebugUnitTest` exit 0（新依赖解析通过）。

## 任务 B：领域层（TDD，纯 Kotlin）

- [x] 步骤 1：核心对象与 EDL 契约（MediaAsset、EmbeddingRecord、EventCluster、IntentSpec、AnchorCandidate、EDL、Shot、CaptionEvidence）。
- [x] 步骤 2：IntentParser + 中文概念词典（FULL/PARTIAL/UNSUPPORTED；主题/时间/对象/风格）。
- [x] 步骤 3：EventBuilder（时间+地点+视觉，增量日期邻域）。
- [x] 步骤 4：RetrievalService（版本化配置 0.65/0.20/0.15 + MMR Top12）。
- [x] 步骤 5：AnchorPlanner（1–3 锚点带理由）。
- [x] 步骤 6：NarrativePlanner + 时长归一（6–12 镜、25–35s、单镜 1–8s、角色约束、同事件≤3）。
  - 已定规则：素材≥6 但同事件≤3 约束下选不满 6 镜时，返回失败 INSUFFICIENT_EVENT_DIVERSITY（提示扩大时间范围），不放宽约束、不造假。
- [x] 步骤 7：EdlValidator（violations、单次模板回退、FAILED）。
- [x] 步骤 8：CaptionService（证据门禁）。
- [x] 步骤 9：九状态机（纯迁移函数 + reasonCode）。

## 任务 C：数据层与恢复

- [x] 步骤 1：Room 实体/DAO/数据库（幂等键按 BFD 表 8-1，schema 导出）。
- [x] 步骤 2：MediaStore 增量扫描（FULL/SELECTED/IMPORTED，DATE_MODIFIED−60s，7 天全量核对）。代码+JVM 单测 GREEN；MediaStoreScannerTest 编译通过，真机执行挂起。
- [x] 步骤 3：media-sync-coordinator 唯一任务（desiredGeneration/completedGeneration）。窗口轮内固定；MediaSyncRecoveryTest 覆盖索引流三检查点各 3 次，编译通过，真机执行挂起。
- [x] 步骤 4：render-{projectId}-{revision} 唯一任务与断点恢复。RenderWorkerRecoveryTest 覆盖渲染流两检查点各 3 次+局部重渲+失败脱敏，编译通过，真机执行挂起。
- [x] 步骤 5：分段缓存（键+大小+SHA-256）与原子相册登记。SegmentCacheVerifier/ExportRegistrar 完成；XianyingDaoTest 幂等语义编译通过，真机执行挂起。

## 任务 D：G0-05 渲染引擎代码（门禁保持阻断）

- [x] 步骤 1：AudioTimelinePolicy、SegmentSpec 单元测试先行（G0 任务 7 步骤 1）。
- [x] 步骤 2：PhotoSegmentRenderer + BitmapSubtitleRenderer（Media3 + MediaMuxer，G0 任务 7 步骤 2）。代码完成：SilentWavWriter/PtsOffsetPlanner JVM 单测 GREEN，Media3 1.5.1 API 经 javap 核实；MediaMuxer 失败回退整片 Composition 重渲已实现。真机验收挂起，G0-05 门禁保持阻断。
- [x] 步骤 3：tools/g0/verify_rendered_video.py + 测试（25 个 fixture 单测 GREEN；主机 ffprobe 实测挂起）。
- [x] 步骤 4：PhotoRenderTest 编写完成并编译通过（androidTest，真机到位后执行；G0 任务 7 步骤 3–4 保持未勾选）。

## 任务 E：用例层

- [x] 步骤 1：StartScanUseCase、CreatePlanUseCase、EditPlanUseCase、RetryTaskUseCase、ExportUseCase（fake DAO 单元测试 17 个 + QueryUseCase 3 个，RED→GREEN，189 tests exit 0；另含只读 QueryUseCase 与选择器兜底 ImportAssetsUseCase）。
- [x] 步骤 2：编辑约束（单镜头替换、有证据字幕、25–35s、新修订不覆盖旧成片）。EditPlanUseCase 经 EdlValidator 校验，新修订 ABORT 防覆盖，测试覆盖同事件≤3 与字幕长度门禁。

## 任务 F：六页面 UI（薄表现层）

- [x] 步骤 1：主题 + 导航骨架 + Application 容器；G0 实验入口保留（beta/ui/Theme、MainActivity+AppNav、AppContainer；欢迎页 G0 入口）。
- [x] 步骤 2：欢迎与权限（Permissions.kt 按 29/33/34 请求最小集；FULL/SELECTED 映射；拒绝后仅显示说明与手动入口，不自动重弹；OpenMultipleDocuments 持久化授权走 IMPORTED；系统设置入口）。
- [x] 步骤 3：扫描索引进度（QueryUseCase.syncStatus 1s 轮询真实计数；FAILED 显示脱敏原因码并可重试）。
- [x] 步骤 4：意图输入（三个可解析示例 chips；INTENT_INCOMPLETE 提示补主题；UNSUPPORTED 停止不建项目；模型异常统一显示 MODEL_UNAVAILABLE）。
- [x] 步骤 5：事件与锚点确认（真实 EDL 修订列表：缩略图+角色+时长+字幕；确认进预览；指定/替换经编辑页 replaceShot 实现。锚点删除未提供：EDL 6 镜头与 25–35s 校验约束下用例层无删除能力，不做空按钮）。
- [x] 步骤 6：结构预览与成片播放（轮询持久化状态机；手动渲染导出；RENDERING 进度；EXPORTED 后 ExoPlayer+PlayerView 播放真实成片，DisposableEffect 释放；FAILED 重试）。
- [x] 步骤 7：镜头与字幕编辑（镜头选择、字幕≤24 字保存/删除、同事件 INDEXED 照片替换；每次保存新修订 ABORT 防覆盖；重导出经预览页渲染按钮）。
- [x] 步骤 8：异常脱敏与空态审查（界面仅显示原因码与中文文案，不暴露路径/模型地址/私人文本；空态均有说明文案；全部按钮连接真实用例）。

## 任务 G：验证与文档

- [x] 步骤 1：本地门禁 `testDebugUnitTest lintDebug assembleDebug` exit 0（2026-12-25：199 tests 0 failures；lint 0 errors；app-debug.apk 产出。修复：media3 @OptIn 标注、SegmentConcatenator 采样标志→codec 标志映射）。复审修复：分段复用改为缓存键白名单校验、回退清理本轮渲染分段、回退原因脱敏（PhotoSegmentRendererTest 10 例）；新增 assembleDebugAndroidTest exit 0。
- [x] 步骤 2：真机 androidTest 编写完成（权限矩阵、五检查点强杀恢复、E2E、局部重渲）。已编写并编译：DAO 契约 6 测试、真实 MediaStore 扫描、CP1–CP5 强杀恢复各×3、局部重渲+ASSET_MISSING 脱敏、G0-05 PhotoRenderTest、权限矩阵（最小权限集/授权映射/首组合仅手动入口）、E2E 纵向真链（真实 MediaStore 扫描→规划→渲染导出→有证据字幕编辑→再导出旧成片保留+失败原因码脱敏）；assembleDebugAndroidTest exit 0；全部真机执行挂起，通过不构成 G0-05 验收。
- 真机执行编排（设备到位后）：逐套件 run 并即时采集证据，BetaE2ETest 最后执行；权限矩阵三档 API 需在 29/33/34 各一台设备各跑一次才构成完整矩阵覆盖。
- [ ] 步骤 3：功能冒烟（emulator 经批准安装后执行；否则明确挂起）。当前挂起：无真机/模拟器，未安装未冒烟。
- [x] 步骤 4：README 修正与原型状态节；所有性能数字标注"待真机验证"（README 新增 Android 原型状态节，真机挂起与 G0-05 阻断如实记录）。

## 挂起项（不在本轮伪造）

- G0 任务 5 步骤 5：D1/D2 真机采样（缺设备与 C1 语料）。
- G0 任务 6–10：检索决策、照片渲染真机证据、混剪、局部重渲基准、verify_g0 与 CI 门禁。
- 短视频混剪与"10 秒局部重渲"承诺：接口预留，G0-06/07 证据前不启用。

## 任务 H：P0 收口（2026-12-26，本轮）

- [x] 步骤 1：P0-16 判据收紧——`tools/g0/verify_rendered_video.py` 时长容差 33ms、黑帧 ≥0.034s、检查 ffmpeg/ffprobe 返回码、`N/A` PTS 归 `PTS_MISSING`、镜头 6–12 / 帧对齐 / 字幕窗口 ≤1 帧校验；`PhotoRenderTest` 33 333µs、`RenderWorker.verifyDuration` 33ms。
- [x] 步骤 2：`SegmentConcatenator` 不再吞 `muxer.stop()` 异常与改写 PTS，新增 `PTS_NON_MONOTONIC` / `SEGMENT_FORMAT_MISMATCH` 显式失败。
- [x] 步骤 3：`EvidenceRecorder` 按 gate 强制必填哈希与 `outputSha`；`OnnxMobileClipProvider` 加载前校验模型/分词器 SHA-256；`CachedPromptProvider` 校验 6 主题与 schema/modelFile。
- [x] 步骤 4：APK 打包 4 份模型许可/署名，静态资产哈希纳入构建校验；`AssetPackagingTest` 契约测试（`app-debug.apk` 已含 `assets/mobileclip/licenses|notices`）。
- [x] 步骤 5：本地门禁 `testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest` exit 0（32 套件/218 tests/0 failures，lint 0 errors）；Python 全量 221 tests OK；PS 断言 29/0；真机项全部挂起，状态见 `docs/p0/p0-execution-status.md`。
- 第二轮（P0 审查后按优先级修复）：`verify_rendered_video.py` 帧对齐/黑帧/AV 拼接/字幕区间/gate-mode 判据闭合（113 tests）；`PhotoRenderTest` 写 G0-05 证据与成片、PS 增 `photoRun`；移除 `ACCESS_MEDIA_LOCATION`、g0 实验台非导出、`FOREGROUND_SERVICE` 移除；`prepareMobileClipAssets` 强制重跑并固定 `runtime-assets.json` 哈希；`verify_g0.py` None 比较修复；`SegmentConcatenator`/`MediaNormalizer` 严格校验与 release 保证。仍缺项见 `docs/p0/p0-execution-status.md` 第 4 节。
- [ ] 步骤 6：P0 真机验收（D1/D2、adb、C1 语料未就绪；P0-10/P0-16/P0-18/P0-19 需实机）。




