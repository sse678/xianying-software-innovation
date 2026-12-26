# Q0 质量与验收执行状态（DCL 表 4-1）

> 状态使用 DCL 第八章五态：**未开始 / 进行中 / 阻塞 / 待评审 / 通过**。
> 完成以测试证据、生成文件或正式结论为依据；当前无任何 Q0 项为「通过」——真机与人工试用证据未就绪。
> 最近更新：2026-12-26（Q0 阶段首轮执行）。

## 1. 五态总览

| 状态 | 数量 | 项目 |
|---|---|---|
| 通过 | 0 | — |
| 待评审 | 1 | Q0-01（本地测试证据齐备，无覆盖率/真机证据） |
| 进行中 | 4 | Q0-03、Q0-05、Q0-07、Q0-10 |
| 阻塞 | 4 | Q0-02、Q0-04、Q0-06、Q0-09（依赖 D1/D2 真机、adb、C1 语料） |
| 未开始 | 1 | Q0-08（6 人真实素材试用，需真人参与与授权） |

## 2. 逐项状态（Q0-01 至 Q0-10）

| 编号 | 任务 | DCL 完成标准 | 状态 | 实现/测试证据 | 未闭合缺口 |
|---|---|---|---|---|---|
| Q0-01 | 单元测试 | 覆盖意图、评分、事件、锚点、EDL、字幕和状态迁移 | 待评审 | 本地执行：Gradle 32 套件/218 tests/0 failures；Python 256 tests OK（含 beta 证据门禁 35 用例）。覆盖：`IntentParserTest`、`QualityScorerTest`、`EventBuilderTest`、`AnchorPlannerTest`、`EdlValidatorTest`、`CaptionServiceTest`、`ProjectStateMachineTest` 等；PS 断言 29/0 | 无覆盖率报告/门限（JaCoCo 未接入）；真机未跑 |
| Q0-02 | 设备测试 | 覆盖 Room、MediaStore、权限、模型推理和 Media3 | 阻塞 | `androidTest/` 7 套件已编译（`XianyingDaoTest`、`MediaStoreScannerTest`、`MediaSyncRecoveryTest`、`RenderWorkerRecoveryTest`、`PermissionMatrixTest`、`BetaE2ETest`、`PhotoRenderTest`、`ReplacementBenchmarkTest`、`MixedRenderTest`） | 无 D1/D2/adb，未执行；缺 API33 设备 |
| Q0-03 | 故障注入 | 权限撤销、损坏素材、空间不足、编码失败和进程被杀 | 进行中 | JVM 层：`TaskFailurePolicyTest`（PERMISSION→`PERMISSION_REVOKED`、`ASSET_MISSING`、`STORAGE_FULL`、ENCODER 重试耗尽→`ENCODER_FAILED`、INTERNAL）；`SegmentCacheVerifierTest` 损坏文件校验；设备层：`RenderWorkerRecoveryTest`/`MediaSyncRecoveryTest` 检查点已编译 | 进程被杀的设备执行未跑；Worker 级注入（classify→policy 链路）无集成测试 |
| Q0-04 | 性能证据采集 | 保存设备、构建、模型、数据集、冷热状态和原始耗时 | 阻塞 | 工具链：`evidence_schema.json`、`summarize_evidence.py`、`run_android_benchmarks.ps1`、`PhotoRenderTest` 写 G0-05 证据；`verify_g0.py` 从原始 JSONL 重算 | 无真机原始 JSONL；C1/C2 语料未就绪 |
| Q0-05 | 建立托管 CI | 单元测试、Lint、EDL、Room Schema、Debug APK 和许可 | 进行中 | `.github/workflows/g0.yml` hosted-unit：Python 全量测试、PS 断言、**Q0 hosted checks（Room schema 导出校验、模型清单/许可文件校验、`test_verify_beta_evidence.py`）**、模型 SHA 准备、Gradle `testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest`；新增 `.github/workflows/beta.yml` 的 `beta-evidence-unit` | 未在真实 GitHub runner 执行（仅本地静态 YAML 校验）；需配置 `vars.G0_MODEL_SOURCE_DIR`；未上传 JUnit/lint artifact |
| Q0-06 | 建立 D1/D2 真机任务 | 输出 JSONL、JUnit XML 和可播放成片证据 | 阻塞 | `run_android_benchmarks.ps1` 已支持 6 类（Cold/Hot/Image/Photo/Mixed/Replacement）采集 JSONL 与成片（`evidence/g0-05/film-*.mp4`、`g0-06/mixed-output.mp4`） | 缺专用 Q0 设备任务（执行全部 androidTest 并产 JUnit XML）；D1/D2 未就绪 |
| Q0-07 | 实现 verifyBetaEvidence 发布门 | 样本缺失或阈值不达标时阻止发布标签 | 进行中 | 新建 `tools/g0/beta_evidence_schema.json`、`tools/g0/verify_beta_evidence.py`、`tools/g0/test_verify_beta_evidence.py`（35 tests OK，覆盖缺失设备、样本不足、JUnit 失败、参与者不足/任务缺失、哈希不符、summary 仅有效时原子写）；`beta.yml` 的 `beta-release-gate` 调用；规则：manifest 哈希、JUnit 零失败/零错误、Q0-09 D1/D2 各 ≥10 次且成功 ≥9、Q0-08 ≥6 参与者每人成片/替换/字幕/体验评分齐备、上下文哈希一致；`verify_beta_evidence.py evidence/beta` 无目录时返回 exit 2 结构化错误 | 无真实 Beta 证据（Q0-08/09 未产出），门禁按设计返回非零；发布标签流程尚未在真实 runner 演练 |
| Q0-08 | 完成 6 人真实素材试用 | 完成成片、镜头替换、字幕修改并记录体验指标 | 未开始 | `verify_beta_evidence.py` 已定义 Q0-08 证据契约（`beta.trial.film/replacement/caption/rating`） | 需 6 名真人、知情同意与真实素材；不得伪造参与者或体验数据 |
| Q0-09 | 完成离线稳定性验证 | D1、D2 各 10 次冷启动离线成片，每台至少成功 9 次 | 阻塞 | `verify_beta_evidence.py` 已实现 Q0-09 样本阈值校验（D1/D2 各 ≥10 次、成功 ≥9） | 无真机；冷启动成片 10 次未执行 |
| Q0-10 | 完成许可与素材授权检查 | 模型、组件、演示素材和参与者授权可追溯 | 进行中 | 模型/代码许可与 APK 署名已闭环（`licenses/`、`notices/`、`models/local-manifest.json`、`AssetPackagingTest`）；新增 `docs/q0/license-inventory.md`（依赖组件许可清单、素材/参与者授权状态） | 组件 LICENSE 原件未逐项归档；C1 语料授权未就绪；参与者同意记录未开始 |

## 3. 本轮新增/修改

- 新增 `tools/g0/verify_beta_evidence.py`、`tools/g0/beta_evidence_schema.json`、`tools/g0/test_verify_beta_evidence.py`（Q0-07 门禁与测试）。
- 新增 `.github/workflows/beta.yml`（`beta-evidence-unit` + 自托管 `beta-release-gate`）。
- `.github/workflows/g0.yml` hosted-unit 增加 Q0 hosted checks 步骤（Room schema 导出、许可清单、Beta 门禁测试）。
- 新增 `docs/q0/license-inventory.md`、`docs/q0/beta-evidence-runbook.md`、本状态文档。

## 4. 下一批（按优先级）

1. **阻塞解封准备**：D1/D2（含 API33 设备）接入后执行 Q0-02/Q0-03 设备测试与 Q0-06 任务；Q0-09 冷启动 10 次采集并由 `verify_beta_evidence.py` 判定；Q0-04 采集原始 JSONL。
2. **Q0-08**：组织 6 人试用（知情同意、匿名化 participantIdHash、成片/替换/字幕/评分记录）。
3. **Q0-05**：真实 runner 上跑通 `g0.yml`/`beta.yml` 并留存 JUnit/lint/APK artifact；补齐 `G0_MODEL_SOURCE_DIR` 等变量文档（HX-P0-12 关联）。
4. **Q0-01/Q0-03/Q0-10 补强**：接入覆盖率统计；Worker 级故障注入单测；依赖 LICENSE 原件归档与素材/参与者授权材料。
