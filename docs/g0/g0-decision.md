# G0 发布门与保留范围决策

> 状态：**未验证（等待真机证据）**。
> 当前 D1/D2 真机、C1 授权语料与原始 JSONL 证据尚未齐备；本文不包含任何实测数值，也不宣称任何保留范围已通过。唯一通过依据是 `verify_g0.py` 返回 0。

## 1. 唯一通过依据

```bash
python tools/g0/verify_g0.py <evidence-dir> [--summary-out <path>]
```

- 默认证据目录为 `evidence/g0`；仅当全部校验 `issues` 为空且保留范围不是 `STOP_PHOTO_RENDER` 时返回 0。
- `--summary-out` 仅在证据有效时写入 `g0-summary.json`；证据无效时不写汇总文件。
- 所有百分位都由 `summarize_evidence.py` 从原始 JSONL 重新计算（最近秩法，失败样本不计入 P50/P95/max），不接受人工填写的通过数值。
- 校验项：
  - `manifest.json` 结构、构建/模型/语料/配置哈希与 `files` 的 SHA-256 绑定；
  - 统一清单 `device-inventory.json` / `corpus-inventory.json` / `fixture-manifest.json`（由 `check_input_manifests.validate_input_manifests` 校验，见第 2 节）及它们与 `manifest.json` 的 `modelSha` / `corpusSha` 绑定；
  - 模型许可审查文件 `model-license-review.md`；
  - `gates/G0-02.jsonl`、`gates/G0-03.jsonl`、`gates/G0-05.jsonl`、`gates/G0-06.jsonl`、`gates/G0-07.jsonl` 非空且与 `manifest.json` 哈希一致；
  - 每条记录与 `manifest.json` 的上下文哈希绑定（见第 3 节）；
  - 样本数、BFD 阈值；
  - 指标标签审计：所有记录的 `cacheState`/`thermalState` 必须属于 schema 枚举且不得含占位串；同一 `runId` 内 `cacheState` 或 `thermalState` 出现不同取值视为标签矛盾（`FALSIFIED_METRIC_LABELS`）；**全部证据为合法 `NORMAL` 或恒定合法取值不再被判为不实标签**；
  - G0-04 检索决策由 `gates/G0-03.jsonl` 原始记录重新计算（`verify_g0` 不再要求也不读取 `gates/G0-04.jsonl`）。

## 2. 证据目录契约

```text
<evidence-dir>/
  manifest.json               # schemaVersion=1.0.0, buildSha, modelSha, corpusSha, configSha, files{相对路径: sha256}
  device-inventory.json       # 统一设备清单：schemaVersion=1.0.0, modelAssetSha256, fixtureManifestSha256,
                              #   devices[]（每项含 slot/status/model/soc/ramGb/androidRelease/sdk/
                              #   buildFingerprintSha256/refreshRateHz/installationIdHash；
                              #   D1=API29 且 4–6GB，D2=API34 且 6–8GB，status=REGISTERED）
  corpus-inventory.json       # 统一语料清单：schemaVersion=1.0.0, corpusId=C1, status=REGISTERED,
                              #   modelAssetSha256, fixtureManifestSha256, corpusSha256, assets[]（500 PHOTO + 20 VIDEO）
  fixture-manifest.json       # fixtures/g0/manifest.json 的副本，用于核对 fixtureManifestSha256
  model-license-review.md     # 模型许可人工结论，须为 APPROVED_RESEARCH_BETA 或 APPROVED_BUNDLE
  gates/
    G0-02.jsonl               # 设备基线
    G0-03.jsonl               # 查询热/冷、图片编码延迟与吞吐（同时用于重算 G0-04 检索决策）
    G0-05.jsonl               # 30 秒照片成片渲染
    G0-06.jsonl               # 混剪音视频同步
    G0-07.jsonl               # 热态替换
```

- 清单是唯一 schema：不得再使用旧版 `device-inventory.json`（`devices` 对象、`buildFingerprintSha`）或旧版 `corpus-inventory.json`（`photoCount`/`videoCount`/`perfVectorCount`/`shuffleSeed`/`items`）；出现未知字段、私有路径/真实文件名、占位符或非法哈希都会产生结构化 issue。
- `device-inventory.json` 与 `corpus-inventory.json` 的 `modelAssetSha256` 必须等于 `manifest.json` 的 `modelSha`；`corpus-inventory.json` 的 `corpusSha256` 必须等于 `manifest.json` 的 `corpusSha`。
- 缺失清单分别记为 `INVALID_DEVICE_INVENTORY` / `INVALID_CORPUS_INVENTORY` / `MISSING_FIXTURE_MANIFEST`；内容不是 JSON 对象记为对应 `INVALID_*`（`fixture-manifest.json` 非对象为 `INVALID_FIXTURE_MANIFEST`）。
- 任一 gate 文件缺失、不可读（`OSError`）或内容为空/仅空白，一律记 `MISSING_GATE_EVIDENCE`，不会落入 `EMPTY_INPUT`。
- `gates/G0-04.jsonl` 不再必需也不参与校验；若 CI 仍生成该文件，只要 `manifest.json` 列出的文件都存在即可，`verify_g0.py` 不读取它。

### 2.1 输入清单校验 CLI

```bash
python tools/g0/check_input_manifests.py \
  <device-inventory.json> <corpus-inventory.json> <fixture-manifest.json>
```

- 读取三个文件（读取/解析失败返回 2，stderr 输出 JSON `{"code":"CLI_ERROR",...}`）；
- 调用 `validate_input_manifests`，stdout 输出 JSON（`valid`、`issues`、`counts`、`fixtureManifestSha256`）；
- `valid=true` 返回 0，`valid=false` 返回 1。

原始 JSONL 作为自托管 CI 产物上传，不提交 Git；Git 仅保存脚本、本文档与经复核的脱敏汇总。

## 3. 上下文哈希绑定

对 `verify_g0.py` 读取的每个 gate（G0-02/G0-03/G0-05/G0-06/G0-07）的每条记录：

| 字段 | 要求 | 违反错误码 |
|---|---|---|
| `buildSha` | 64 位小写 hex，且等于 `manifest.buildSha` | `CONTEXT_HASH_MISMATCH` |
| `configSha` | 64 位小写 hex，且等于 `manifest.configSha` | `CONTEXT_HASH_MISMATCH` |
| `modelSha`、`corpusSha`（G0-02/G0-03） | 必填，64 位小写 hex，且等于 `manifest` 对应字段 | `CONTEXT_HASH_MISMATCH` |
| `modelSha`、`corpusSha`（G0-05/G0-06/G0-07） | 若记录中非 `null`，必须有效且等于 `manifest` 对应字段 | `CONTEXT_HASH_MISMATCH` |
| `fixtureSha`、`outputSha`（G0-05/G0-06/G0-07） | 必填 64 位小写 hex | `CONTEXT_HASH_MISMATCH` |
| `success=false` 的记录 | 不允许 | `FAILED_SAMPLES` |

G0-02 记录按证据 schema 同样必须携带 `modelSha`、`corpusSha`、`configSha`。

## 4. 五种保留范围判据与退出码

| 保留范围 | 判据 | 退出码 |
|---|---|---|
| `RETAIN_FULL_G0` | 许可通过；清单齐全；G0-02 至 G0-07 全部达门槛；检索策略为 `DYNAMIC_GO` | 0 |
| `RETAIN_CACHED_RETRIEVAL` | 同上，但冻结检索策略为 `CACHED_GO`（仅缓存提示热态达标，动态文本提示降级） | 0 |
| `RETAIN_LIMITED_SEMANTIC` | 同上，但冻结检索策略为 `LIMITED_SEMANTIC`（缓存扫描超 300 ms 或触发编码/扫描 No-Go） | 0 |
| `RETAIN_PHOTO_ONLY` | 许可、编码与照片渲染通过，但混剪同步或热态替换触发降级（`NO_GO_VIDEO_MIX` / `NO_GO_REPLACEMENT`），仅保留照片成片 | 0 |
| `STOP_PHOTO_RENDER` | 许可未通过或照片渲染样本不足/未达门槛 | 1（非 0） |

退出码约定：

- `0`：`status=VERIFIED`、`verdict=GO`，`issues` 为空且保留范围不是 `STOP_PHOTO_RENDER`。G0-06 同步超限与 G0-07 热态替换 P95 超限仅置 `gateChecks` 对应项为 `false` 并把保留范围降级为 `RETAIN_PHOTO_ONLY`、`noGoReasons` 列出原因，**不写 `THRESHOLD_NOT_MET` issue，进程退出码仍为 0**。
- `1`：证据无效（`status=INVALID`、`verdict=NO_GO`），包括任一结构化 issue（含样本不足 `INSUFFICIENT_SAMPLES`、G0-03 阈值未达 `THRESHOLD_NOT_MET`、缺许可、清单/哈希/标签问题）或保留范围为 `STOP_PHOTO_RENDER`。
- `2`：CLI 参数错误或 `verify_g0.py` 运行期无法处理的读取/解析错误（stderr 输出 JSON 错误）。
- `check_input_manifests.py`：0 合法，1 清单无效，2 读取/参数错误。

关键门槛（BFD 表 5-1）：动态/缓存热态 P95 ≤ 300 ms（每模式每设备 ≥ 200 样本），冷态 P95 ≤ 1.5 s，界面可见 ≤ 200 ms，单张图片编码 P95 ≤ 70 ms 且吞吐 ≥ 15 张/秒（≥ 100 样本），混剪拼接点音视频差 ≤ 33 ms、标记偏差 ≤ 50 ms、30 秒漂移 ≤ 40 ms，热态替换 P95 ≤ 10 秒（每设备 ≥ 10 次）。扫描 > 300 ms 或编码 > 150 ms 为 No-Go。

### 4.1 结构化 issues 错误码

`verify_g0.py` 直接产生：

- `INVALID_MANIFEST`、`MISSING_LICENSE_REVIEW`、`LICENSE_NOT_APPROVED`
- `INVALID_DEVICE_INVENTORY`、`INVALID_CORPUS_INVENTORY`、`MISSING_FIXTURE_MANIFEST`、`INVALID_FIXTURE_MANIFEST`、`MISSING_DEVICE_SLOT`
- `MISSING_GATE_EVIDENCE`、`CHECKSUM_MISMATCH`、`INVALID_JSON`、`CONTEXT_HASH_MISMATCH`、`FAILED_SAMPLES`
- `INSUFFICIENT_SAMPLES`、`THRESHOLD_NOT_MET`、`FALSIFIED_METRIC_LABELS`
- `RETRIEVAL_DECISION_FAILED`、`POLICY_MISMATCH`

`verify_g0.py` 合并 `check_input_manifests.validate_input_manifests` 的 issues（原样并入 `code`/`message`，`details.subject` 为受影响对象）：

- `FIXTURE_MANIFEST_MISSING`、`MANIFEST_INVALID`、`PRIVATE_OR_UNKNOWN_FIELD`、`SCHEMA_VERSION_INVALID`
- `HASH_MISSING_OR_INVALID`、`CROSS_MANIFEST_MISMATCH`、`DEVICE_SLOT_INVALID`、`DEVICE_NOT_REGISTERED`
- `PRIVATE_PATH_OR_FILENAME`、`DEVICE_CLASS_INVALID`、`CORPUS_NOT_REGISTERED`
- `ASSET_ID_DUPLICATE`、`ASSET_SPEC_INVALID`、`CORPUS_COUNTS_INVALID`、`CORPUS_HASH_MISMATCH`

`summarize_evidence.py` 的 schema/语义校验错误码（经 `_load_gates` 并入）：

- `SCHEMA_VALIDATION`、`SEMANTIC_VALIDATION`、`DUPLICATE_SAMPLE`、`INVALID_UTF8`

## 5. CI 流程

`.github/workflows/g0.yml` 分两阶段：托管任务运行 `python -m unittest discover -s tools/g0 -p "test_*.py" -v` 与 `android/gradlew -p android testDebugUnitTest lintDebug assembleDebug`（设置 `XIANYING_MODEL_DIR`、`GRADLE_USER_HOME`）；自托管真机任务读取 D1/D2 证据目录，运行 `run_android_benchmarks.ps1`、组装 gate 证据与哈希清单、执行 `verify_g0.py`，并上传原始 JSONL 产物。哈希与设备序列号由 runner 变量注入，工作流不硬编码任何密钥或私有路径。

证据组装契约：**仅在收集到非空记录时才写入 `gates/<gate>.jsonl`**（非空 gate 才写文件）；`verify_g0.py` 对缺失、不可读或空/仅空白的 gate 文件统一记 `MISSING_GATE_EVIDENCE`。G0-04 决策由 `gates/G0-03.jsonl` 重算，组装步骤无需再单独生成 `gates/G0-04.jsonl`。

## 6. 复评条件

在以下任一情况发生后，必须重采 D1/D2 原始 JSONL 并重跑 `verify_g0.py`：

1. D1/D2 真机或 C1 授权语料首次登记完成。
2. 设备固件、内存档位、模型权重、ONNX 转换或语料内容变化。
3. 构建哈希、配置哈希、检索策略或渲染/规范化实现变化。
4. 任一 gate 出现样本不足、阈值未达、No-Go、校验失败或指标标签不实。

在 `verify_g0.py` 返回 0 之前，Beta 可保留范围仍为未验证；不得依据人工汇总或单项脚本输出宣布通过。
