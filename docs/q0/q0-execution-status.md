# Q0 质量与验收执行状态（DCL 表 4-1）

> 状态使用 DCL 第八章五态：**未开始 / 进行中 / 阻塞 / 待评审 / 通过**。
> 完成以测试证据、生成文件或正式结论为依据；当前无任何 Q0 项为「通过」——真机与人工试用证据未就绪。
> 最近更新：2026-12-26（Q0 阶段第二轮执行，全部本地数字均为本轮实际运行结果）。

## 1. 五态总览

| 状态 | 数量 | 项目 |
|---|---|---|
| 通过 | 0 | — |
| 待评审 | 1 | Q0-01（本地测试证据齐备，无覆盖率报告/真机证据） |
| 进行中 | 4 | Q0-03、Q0-05、Q0-07、Q0-10（离线缺口显著收敛，仍缺真机或真实 CI/授权材料） |
| 阻塞 | 4 | Q0-02、Q0-04、Q0-06、Q0-09（依赖 D1/D2 真机、adb、C1 语料；采集工具链已就绪） |
| 未开始 | 1 | Q0-08（6 人真实素材试用，需真人参与与授权） |

## 2. 逐项状态（Q0-01 至 Q0-10）

| 编号 | 任务 | DCL 完成标准 | 状态 | 实现/测试证据 | 未闭合缺口 |
|---|---|---|---|---|---|
| Q0-01 | 单元测试 | 覆盖意图、评分、事件、锚点、EDL、字幕和状态迁移 | 待评审 | 本地实际执行：Gradle `testDebugUnitTest` **34 套件 / 232 tests / 0 failures / 0 errors / 0 skipped**；Python `unittest discover` **292 tests OK（0 跳过）**；PS 断言 29/0（前轮实跑）。意图/评分/事件/锚点/EDL/字幕/状态迁移均有对应套件（`IntentParserTest`、`QualityScorerTest`、`EventBuilderTest`、`AnchorPlannerTest`、`EdlValidatorTest`、`CaptionServiceTest`、`ProjectStateMachineTest` 等） | 无覆盖率报告/门限（JaCoCo 未接入）；真机未跑 |
| Q0-02 | 设备测试 | 覆盖 Room、MediaStore、权限、模型推理和 Media3 | 阻塞 | `assembleDebugAndroidTest` / `compileDebugAndroidTestKotlin` 编译通过；设备用例覆盖 `XianyingDaoTest`（Room）、`MediaStoreScannerTest`、`PermissionMatrixTest`（权限）、`BetaE2ETest`/模型推理链路、`PhotoRenderTest`/Media3 及新增 `FaultInjectionDeviceTest` | 无 D1/D2/adb，设备测试未执行；缺 API33 设备验证图片范围路径 |
| Q0-03 | 故障注入 | 权限撤销、损坏素材、空间不足、编码失败和进程被杀 | 进行中 | **HX-P0-06 已修复**：`AssetEncodeBatchRunner` 单张 `Exception` 隔离为 FAILED + 脱敏 reasonCode（`CancellationException`/`Error` 不吞、持久化异常如 SQLITE_FULL 原样上抛），`AssetEncoder` 接入，`MediaSyncWorker` 用 `classifyWorkerFailure` 分类并重抛取消异常。**JVM 故障注入实跑通过**：`AssetEncoderFaultIsolationTest`（8 用例）+ `FaultInjectionMatrixTest`（6 用例，覆盖权限撤销/损坏/空间不足/编码重试/断点恢复不重复）。**设备层**：`FaultInjectionDeviceTest.kt` 编译通过（`pm revoke` 后 finally 恢复、`PRAGMA max_page_count` 触发真实 SQLITE_FULL、损坏解码断言、`TestWorkerBuilder` 断点恢复） | 设备故障注入未在 D1/D2 实跑；真机 `pm revoke` 若触发系统杀进程需外部 adb 兜底恢复；Worker→UI 降级链路集成测试未跑 |
| Q0-04 | 性能证据采集 | 保存设备、构建、模型、数据集、冷热状态和原始耗时 | 阻塞 | `EvidenceRecorder` 静态核实含 `deviceSlot`（设备槽位）、`buildSha`（构建）、`modelSha`（模型）、`corpusSha`（数据集）、`configSha`、`thermalState`（热状态）、逐样本原始 `value`（耗时）与 UTC 起止时间；冷热状态通过 metric 名 cold/hot 记录并由 `verify_g0.py` `_audit_metric_labels` 审计；`EvidenceRecorderTest` 覆盖字段校验 | 无 D1/D2 真机原始 JSONL 产物；C1/C2 语料未就绪 |
| Q0-05 | 建立托管 CI | 单元测试、Lint、EDL、Room Schema、Debug APK 和许可 | 进行中 | `.github/workflows/g0.yml` hosted-unit 已包含完整 6 要素：Python 全量单测 + PS 断言、模型 SHA 准备、Gradle `testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest`、**Room Schema 门**（`git diff --exit-code -- android/app/schemas`，本地构建后 schema 无 diff 已核实）、**EDL/资产/清单套件实跑断言**（解析 JUnit XML 验证 `EdlValidatorTest` 等执行且 0 失败）、**许可门**（`check_component_licenses.py` 构建前仓库级 + 构建后 `--apk` 级）、上传 `q0-hosted-evidence` artifact（JUnit XML、lint 报告、`app-debug.apk`、许可报告）。PyYAML 解析通过 | 未在真实 GitHub hosted runner 执行（需配置 `vars.G0_MODEL_SOURCE_DIR`；当前本地离线验证 YAML 与全部命令） |
| Q0-06 | 建立 D1/D2 真机任务 | 输出 JSONL、JUnit XML 和可播放成片证据 | 阻塞 | **采集生产链已建立**：`tools/g0/collect_beta_evidence.py` 提供 `junit`（复制真实 Gradle JUnit XML）、`run-instrumentation`（执行 `am instrument -w -r` 并把原始输出转合法 JUnit XML，含多行 stack/失败/跳过解析）、`q09`（拉取成片至 `films/<slot>-attempt-<i>.mp4` 并做可播放校验）、`manifest`（SHA-256 清单）与 `all`；`run_android_benchmarks.ps1` 继续输出基准 JSONL。`test_collect_beta_evidence.py` 20 用例全过 | 未在 D1/D2 真机执行，未产出真实设备 JUnit XML 与可播放成片；需配置 D1/D2 接入与 adb |
| Q0-07 | 实现 verifyBetaEvidence 发布门 | 样本缺失或阈值不达标时阻止发布标签 | 进行中 | 门禁本体 `verify_beta_evidence.py` + schema（35 用例全过）；**标签阻止链路已补齐**：`beta.yml` `on.push` 同时匹配 `branches:["main"]` 和 `tags:["v*"]`（修复原仅 main 分支触发导致推标签不触发门禁的缺陷）；`beta-release-gate` 从 `vars.BETA_EVIDENCE_HOST_DIR` 拷贝持久化证据（为空/不存在 exit 2），校验非零退出码透传并断言 `beta-summary.json` 存在；新增 `create-tag-release` job：`needs: beta-release-gate` + `if: startsWith(github.ref, 'refs/tags/v')` 才执行 `gh release create`，门禁失败则 Release 创建被跳过。`test_beta_workflow_gate.py` 4 用例静态断言通过；`requirements.txt` 已固定 `pyyaml==6.0.4` | 未在真实 GitHub 自托管 runner 上推送测试标签演练一次拦截与放行 |
| Q0-08 | 完成 6 人真实素材试用 | 完成成片、镜头替换、字幕修改并记录体验指标 | 未开始 | `verify_beta_evidence.py` 与 `beta_evidence_schema.json` 已定义并校验 Q0-08 契约；`collect_beta_evidence.py manifest --trial-jsonl <真实记录>` 仅导入外部真实记录，绝不自动生成 | 需 6 名真人、知情同意与真实素材；不得伪造参与者或体验数据 |
| Q0-09 | 完成离线稳定性验证 | D1、D2 各 10 次冷启动离线成片，每台至少成功 9 次 | 阻塞 | `collect_beta_evidence.py q09` 已实现：执行前开启飞行模式并读回 `airplane_mode_on==1`（失败 exit 2 且不写记录），每次 `am force-stop` → `am start -W` 冷启动计时 → 独立进程仪器渲染 → 拉取 MP4 → 可播放校验 → 写 `beta.offline.coldstart` 布尔记录（支持 D1/D2 同文件合并）；`verify_beta_evidence.py` 校验每设备 ≥10 次且成功 ≥9；mock runner 20 用例验证（含 8/10 被拒） | 无 D1/D2 真机实跑；脚本默认渲染测试 `BetaE2ETest#fullVerticalChainScanPlanRenderEditReexport` 是否完全等价于「冷启动离线成片」需真机评审确认 |
| Q0-10 | 完成许可与素材授权检查 | 模型、组件、演示素材和参与者授权可追溯 | 进行中 | **模型 + 组件许可已闭环自动校验**：`debugRuntimeClasspath` 解析出 142 个运行时坐标（141 Apache-2.0 + 1 MIT `onnxruntime-android`），经 POM/父 POM 核实并逐项登记 `licenses/component-inventory.json`；Apache-2.0 与 MIT 原文归档到 `licenses/` 且 SHA-256 固定；两份原文已打包进 APK（`assets/mobileclip/licenses/Apache-2.0.txt`、`MIT.txt`），本轮重打包后真实 APK 校验 `check_component_licenses.py --apk` 返回 `VERIFIED`（APK 共 6 份法律文件），单测 12 用例全过。文档 `docs/q0/license-inventory.md`、`docs/q0/runtime-dependencies.txt` | C1 语料授权书未就绪；Q0-08 参与者知情同意与匿名哈希记录未开始；App 内关于页许可展示入口未做（通过 APK assets 追溯）；Apple 模型许可限研究/非商业 |

## 3. 第二轮实际执行记录（2026-12-26）

- Gradle 离线（设置 `XIANYING_MODEL_DIR` 与 `GRADLE_USER_HOME`）：`testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest` → **BUILD SUCCESSFUL（exit 0）**；JVM 单测 **34 套件 / 232 tests / 0 failures / 0 errors / 0 skipped**；lint **0 errors, 18 warnings**；`android/app/schemas` 构建后 **无 git diff**。
- 真实 APK 内容核查：`assets/mobileclip/licenses/` 与 `notices/` 下共 **6 份**法律文件（4 份模型 + Apache-2.0 + MIT）；`check_component_licenses.py --apk ...` 返回 `status=VERIFIED, coordinateCount=142, apkChecked=true, issues=[]`。
- Python 全量（Python 3.12，PATH 默认 3.13 缺 jsonschema 故指定 3.12）：`unittest discover -s tools/g0 -p "test_*.py"` → **Ran 292 tests OK，0 跳过，exit=0**（含 beta 门禁 35、采集链 20、组件许可 12、工作流标签门 4 等）。
- 两个 `.github/workflows/*.yml` 经 PyYAML 解析通过；`test_beta_workflow_gate.py` 验证 `v*` tag 触发与 `create-tag-release needs: beta-release-gate`。

## 4. 下一批（按优先级）

1. **外部阻塞解封**：D1/D2（含一台 API33 设备）与 adb、C1 授权语料到位后，运行 `collect_beta_evidence.py`（junit/run-instrumentation、D1/D2 各 q09 10 次）与 `run_android_benchmarks.ps1` 产出真实证据，再由 `verify_beta_evidence.py` 判定。
2. **人工授权与试用**：C1 素材授权书；组织 Q0-08 六人真实试用（知情同意、匿名 `participantIdHash`），严禁伪造。
3. **真实 CI 演练**：配置 `G0_MODEL_SOURCE_DIR` 与 `BETA_EVIDENCE_HOST_DIR`、注册带 `[self-hosted, android, g0]`/`[self-hosted, android, q0]` 标签的 runner，跑一次分支推送与测试用 `v*` 标签，验证 Q0-05 与 Q0-07 的实际拦截/放行并留存 artifact。
4. **可选补强**：JaCoCo 覆盖率报告与门限；App 关于页展示第三方许可文本；Worker 故障→UI 降级链路集成测试。
