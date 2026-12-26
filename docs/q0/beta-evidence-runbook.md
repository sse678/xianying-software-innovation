# Beta 证据与发布门运行手册（Q0-06 / Q0-07 / Q0-08 / Q0-09）

> 状态：**未验证（无 D1/D2 真机与 Q0-08 试用数据）**。本文只给出证据格式与执行步骤，不包含任何实测数值。
> 唯一通过依据：`python tools/g0/verify_beta_evidence.py <evidence-dir>` 返回 0。

## 1. 证据目录契约

```text
<beta-evidence-dir>/
  beta-manifest.json          # schemaVersion, buildSha, modelSha, corpusSha, configSha, files{相对路径: sha256}
  junit/TEST-*.xml            # Q0-01/Q0-02/Q0-03 设备与单元测试 JUnit 报告
  gates/Q0-09.jsonl           # D1/D2 各 10 次冷启动离线成片（成功 >=9/台）
  gates/Q0-08.jsonl           # 6 名真实参与者试用记录（成片/替换/字幕/体验评分）
```

- 四个上下文哈希均为 64 位小写 SHA-256；`files` 登记所有被校验文件的相对路径与 SHA-256（文件缺失或不符 → `CHECKSUM_MISMATCH`/`MISSING_EVIDENCE`）。

## 2. 记录格式（`tools/g0/beta_evidence_schema.json`）

- 公共字段：`schemaVersion="1.0.0"`、`runId`、`gate`（`Q0-08`/`Q0-09`）、`deviceSlot`（`D1`/`D2`/`NA`）、`buildSha`、`modelSha`、`corpusSha`、`configSha`、`caseId`、`metric`、`metricType`（`boolean`/`number`）、`unit`（`boolean`/`score`）、`value`、`success`、`errorCode`、`startedAtUtc`、`finishedAtUtc`、`participantIdHash`。
- **Q0-09**（D1/D2 各 10 次冷启动离线成片）：每设备 10 条记录，`gate="Q0-09"`、`metric="beta.offline.coldstart"`、`metricType="boolean"`、`unit="boolean"`、`value=true` 表示成片成功、`success=true`、`caseId="coldstart-<0..9>"`、`deviceSlot="D1"`/`"D2"`。成功次数须 ≥9/台。
- **Q0-08**（6 人试用）：每位参与者（`participantIdHash` 64 位匿名哈希）4 条记录：`beta.trial.film`、`beta.trial.replacement`、`beta.trial.caption`（boolean `value=true`）与 `beta.trial.rating`（number, `unit="score"`, `value` 1–5）。`deviceSlot="NA"`、`gate="Q0-08"`。至少 6 名不同参与者。

## 3. 执行步骤

1. D1/D2 真机到位后执行设备测试（Q0-02/Q0-03/Q0-06），将各套件 JUnit XML 汇总到 `junit/TEST-*.xml`。
2. 每台设备执行 10 次冷启动离线成片（Q0-09），写入 `gates/Q0-09.jsonl`（脱敏、不含私人文件名）。
3. 完成 6 人试用（Q0-08）并记录 `gates/Q0-08.jsonl`（含匿名 participantIdHash 与体验评分）。
4. 生成 `beta-manifest.json`（计算每个文件的 SHA-256）。
5. 运行发布门：

```bash
python tools/g0/verify_beta_evidence.py .beta-evidence --summary-out .beta-evidence/beta-summary.json
```

- 返回 0 且写出 `beta-summary.json` 才可视为 Beta 质量门通过；样本缺失、JUnit 有失败/错误、Q0-09 成功 <9、Q0-08 参与者 <6 或任务/评分不完整、哈希不符均返回非零且不写汇总。
- `beta.yml` 自托管任务 `beta-release-gate` 按同一命令执行并上传 `beta-summary.json`、`gates/*.jsonl`、`junit/*.xml`。

## 4. 未验证项

- 真实 D1/D2 冷启动 10 次、真实 6 人试用、真实 JUnit 设备报告均未产出；当前 `verify_beta_evidence.py` 仅由单测夹具验证。
