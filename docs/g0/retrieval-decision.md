# G0-04 检索决策与冻结策略

> 状态：**未验证（等待 D1/D2 真机与 C1 语料证据）**。
> 当前 `config/g0/retrieval-policy.json` 的 `status` 仍为 `UNVERIFIED_PENDING_REAL_DEVICE_EVIDENCE`，`verification` 为 `null`。
> 本文只包含判据、两态冻结流程与验证口径，不包含任何实测 P95 数值，也不宣称任何模式已通过。

## 1. 冻结策略与两态 status

策略配置文件为 `config/g0/retrieval-policy.json`，当前冻结目标为 `DYNAMIC_GO`。策略取值仅允许：

| 策略 | 含义 | 对应保留范围 |
|---|---|---|
| `DYNAMIC_GO` | D1、D2 上动态文本提示与缓存提示两种热态模式 P95 均达门槛，冷态达门槛 | 动态检索可用，不降级 |
| `CACHED_GO` | 缓存提示热态达门槛，动态文本提示热态未达门槛，冷态达门槛 | 仅缓存提示检索 |
| `LIMITED_SEMANTIC` | 缓存提示热态未达门槛，或触发 No-Go，或冷态未达门槛 | 受限语义检索 |

策略文件使用两态 `status`，合法取值由 `allowedStatuses` 声明：

```json
"allowedStatuses": ["UNVERIFIED_PENDING_REAL_DEVICE_EVIDENCE", "FROZEN_VERIFIED"]
```

| `status` | `verification` | 含义 | 验证器输出 |
|---|---|---|---|
| `UNVERIFIED_PENDING_REAL_DEVICE_EVIDENCE` | 可为 `null` 或缺省（不得为非空对象） | 目标策略已登记，但尚无通过真机原始证据复核的绑定记录 | `policyStatus` 为上值、`policyFrozen: false`、`verifiedAtUtc: null` |
| `FROZEN_VERIFIED` | 必须为对象，且 `policyHash` 必须等于当前策略正文哈希 | 该策略已由一份真机原始证据验证通过并冻结 | `policyStatus` 为 `FROZEN_VERIFIED`、`policyFrozen: true`、`verifiedAtUtc` 为冻结时间 |

### 1.1 `verification` 三字段

`FROZEN_VERIFIED` 时 `verification` 必须且只承载以下三项语义：

- `verifiedAtUtc`：验证通过并写出冻结策略的时刻，ISO-8601 UTC、以 `Z` 结尾（写出时为毫秒精度，如 `2026-12-26T11:00:11.478Z`）。载入时必须能解析为合法 UTC 时间，且不得晚于当前时间（未来时间一律 `POLICY_INVALID`）。
- `inputSha256`：本次验证输入的 64 位小写十六进制 SHA-256。原始 JSONL 输入取原始字节的 SHA-256，汇总 JSON 输入取汇总对象自身的 `inputSha256`（即原始 JSONL 的 SHA-256）。验证时当前实际输入的该值必须与 `verification.inputSha256` 完全一致，否则返回 `POLICY_VERIFICATION_MISMATCH`，避免冻结策略被挪用于另一份证据。
- `policyHash`：策略正文的 64 位小写十六进制 SHA-256，必须等于 `policy_hash(policy)`，否则 `POLICY_INVALID`。

### 1.2 `policyHash` 计算口径

`policy_hash(policy)` 的口径固定为：先剔除策略对象顶层的 `verification` 字段（其内容不参与哈希，因此 `verification.policyHash` 可自洽而不递归），再对剩余对象做规范 JSON 序列化：

```text
json.dumps(body, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
```

对上述字符串按 UTF-8 编码后取 SHA-256 十六进制（小写）。`body` 包含 `status` 在内的全部其余字段，因此未验证态与已验证态即使只差 `status`，哈希也不同：`verification.policyHash` 始终是“冻结后整份策略正文（去掉 `verification`）”的哈希。未验证态下验证器输出的 `policyHash` 使用同一函数，其计算结果不含 `verification`。

### 1.3 `frozenAtUtc` 语义

`frozenAtUtc` 是配置文件所载目标策略的登记/修订时刻，只描述该策略文档本身的目标登记时间，**不是**证据采集时间，也不代表验证通过时间；它不参与 `policyHash` 的特殊豁免（作为正文一部分被哈希覆盖），也不能替代 `verification.verifiedAtUtc`。本次修订把该字段更新为实际修订时刻 `2026-12-26T11:00:11.478Z`；它不构成任何验证结论。真正的验证时间与证据绑定只存在于 `FROZEN_VERIFIED` 的 `verification` 中。

### 1.4 两态冻结流程

1. 在 D1、D2 真机采集 G0-04 原始 JSONL（`buildSha`、`modelSha`、`corpusSha`、`configSha` 齐全且一致，`metricType` 仅允许 `latency` / `offset`）。
2. 以未验证态策略运行验证器：`python tools/g0/verify_retrieval_decision.py <raw.jsonl>`，仅在返回 0（且重算策略与 `policy` 一致）时才可进入下一步。
3. 带 `--write-frozen-policy <path>` 再次运行同一验证器：仅在验证返回 0 时，把升级后的策略 JSON 原子写入 `<path>`（临时文件 + 原子替换，父目录不存在时创建）。写出内容保留原字段，`status` 改为 `FROZEN_VERIFIED`，`verification` 写入本次 `verifiedAtUtc`、`inputSha256`、`policyHash`。验证失败时不会写出任何文件。
4. 显式审阅并把写出的冻结策略作为 `config/g0/retrieval-policy.json` 的修订（不得静默覆盖），随后用两个验证器复核：`verify_retrieval_decision.py --policy <frozen> <同一份证据>` 与 `verify_g0.py --policy <frozen> <evidence dir>` 均须返回 0。

未提供 `--write-frozen-policy` 时验证器行为与输出不变（仅新增 `policyFrozen`、`verifiedAtUtc` 两个字段）。若验证器重算结论与配置中的 `policy` 不一致，直接返回非零 `POLICY_MISMATCH`；任何对策略阈值或结论的变更都必须重新在真机原始 JSONL 上运行验证器并显式修订配置文件与本文档。

## 2. 判据（BFD 表 5-1）

- 热态查询 P95 ≤ 300 ms：D1、D2 上 `DYNAMIC_PROMPT` 与 `CACHED_PROMPT` 各自至少 200 个有效成功样本（最近秩法，失败样本不计入 P50/P95/max）。
- 冷态查询 P95 ≤ 1.5 s（1500 ms）：D1、D2 各自至少 1 个有效成功样本，冷热分开统计，不得混算。
- No-Go：扫描 P95 > 300 ms，或单张图片编码 P95 > 150 ms，一律降为 `LIMITED_SEMANTIC`。
- 所有样本必须绑定同一 `buildSha`、`modelSha`、`corpusSha`、`configSha`（64 位小写十六进制 SHA-256）；同组不得混装多个 `runId`，不得存在失败样本，P95 不得为空。
- G0-04 检索决策证据只接受 `metricType` 为 `latency` 或 `offset` 的指标；`rate`、`count`、`boolean` 等非时延指标一律返回 `INVALID_METRIC_TYPE`，不参与毫秒分位统计。

## 3. 验证器命令

```bash
python tools/g0/verify_retrieval_decision.py <summary-or-jsonl> [--policy <policy.json>] [--write-frozen-policy <out.json>]
python tools/g0/verify_g0.py <evidence-dir> [--policy <policy.json>]
```

输入可以是 `summarize_evidence.py` 输出的汇总 JSON，也可以是原始 JSONL；验证器按 `summarize_evidence.py` 的分组与最近秩口径从原始样本重新计算 D1、D2 冷热 P50/P95/max，不信任任何手填 P95。成功时输出结构化 JSON（含各模式 P50/P95/max、成功样本数、最终策略、策略哈希、`policyStatus`、`policyFrozen`、`verifiedAtUtc`）；拒绝时向 stderr 输出结构化 JSON 错误码并以非零退出，任何输入都不会输出 traceback。

常见错误码：`INVALID_METRIC_TYPE`（非 `latency`/`offset` 指标）、`POLICY_VERIFICATION_MISMATCH`（冻结策略绑定的 `inputSha256` 与当前输入不符）、`POLICY_INVALID`（状态/阈值/`verification` 字段非法、`policyHash` 不符或 `verifiedAtUtc` 在未来）、`POLICY_MISMATCH`（重算结论与 `policy` 不符）、`MISSING_DEVICE_SLOT`、`MISSING_HOT_EVIDENCE`、`INSUFFICIENT_SAMPLES`、`MISSING_P95`、`MIXED_RUN_ID`、`MIXED_BUILD_SHA`、`MIXED_CONTEXT_HASH`。

汇总 JSON 的分组键不含 `caseId`；若动态与缓存模式共用同一指标名，汇总 JSON 无法区分两模式，验证器返回 `MODE_UNRESOLVABLE`，此时必须提供原始 JSONL 或在指标名/分组键中显式区分模式。

## 4. 复评条件

在以下任一情况发生后，必须重新采集 D1、D2 原始 JSONL 并重跑验证器；已冻结的 `FROZEN_VERIFIED` 策略因 `verification.inputSha256` 绑定旧证据，不能直接复用，必须显式重新冻结并修订：

1. D1 或 D2 真机证据首次齐备，或设备固件、可用性档位变化。
2. 构建哈希、模型哈希、C1 语料哈希或配置哈希任一变化。
3. 检索索引规模、提示缓存策略或评分/重排口径变化。
4. 出现热态超 300 ms、冷态超 1.5 s、扫描超 300 ms、编码超 150 ms，或样本不足 200。

在 `verify_retrieval_decision.py` 返回 0 且 `verify_g0.py` 返回 0 之前，所有性能与效果结论保持未验证状态；当前仓库不包含任何真实 D1/D2 证据，因此策略仍处于 `UNVERIFIED_PENDING_REAL_DEVICE_EVIDENCE`。
