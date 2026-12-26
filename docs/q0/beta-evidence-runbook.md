# Beta 证据与发布门运行手册（Q0-06 / Q0-07 / Q0-08 / Q0-09）

> 状态：**脚本与单测已离线验证；未在真实 D1/D2 上执行，也尚无真实 Q0-08 试用数据**。本文不包含任何实测数值。
> 唯一通过依据：`python tools/g0/verify_beta_evidence.py <evidence-dir>` 返回 0 且写出 `beta-summary.json`。

## 1. 谁产出 `.beta-evidence` 目录

`verify_beta_evidence.py` 只校验、不生成证据。证据目录由 **`tools/g0/collect_beta_evidence.py`** 在连接真实 D1/D2 的自托管机器上产出并沉淀到宿主机持久目录，再由 CI 复制进 fresh checkout 的工作区：

- `junit` / `run-instrumentation`：收集 Gradle 单测 JUnit XML 或执行设备 instrumentation 并转换成合法 JUnit XML，写入 `junit/TEST-*.xml`。
- `q09`：在指定设备（`--serial` + `--slot D1|D2`）上真实执行飞行模式冷启动离线成片，写入/合并 `gates/Q0-09.jsonl`，并把拉回的成片归档到 `films/<slot>-attempt-<i>.mp4`。**绝不伪造 `value=true`**：只有 instrumentation 成功、设备上有 `.mp4` 输出、成功 `adb pull` 且可播放校验通过才记 `value=true`。
- `Q0-08`（`gates/Q0-08.jsonl`）：**生产代码绝不自动生成**。必须来自真实的 6 人试用记录（例如试用现场通过 App `EvidenceRecorder` 或外部试用记录脚本按 schema 落盘的 JSONL），通过 `manifest --trial-jsonl <真实文件>` 原样复制为 `gates/Q0-08.jsonl` 并纳入 `files`。
- `manifest`：最后一步扫描 `gates/*.jsonl`、`junit/TEST-*.xml`、`films/*.mp4`（正斜杠相对路径）计算 SHA-256 写入 `beta-manifest.json`。所有被绑定文件定稿后**必须重新生成 manifest**，否则会出现 `CHECKSUM_MISMATCH` 或 `NOT_IN_MANIFEST`。

目录契约：

```text
<beta-evidence-dir>/            # 宿主机沉淀目录（CI 中对应 BETA_EVIDENCE_HOST_DIR）
  beta-manifest.json            # schemaVersion=1.0.0, buildSha, modelSha, corpusSha, configSha, files{相对路径: sha256}
  junit/TEST-*.xml              # Q0-01/Q0-02/Q0-03 设备与单元测试 JUnit 报告
  gates/Q0-09.jsonl             # D1/D2 各 >=10 次冷启动离线成片（成功 >=9/台）
  gates/Q0-08.jsonl             # 6 名真实参与者试用记录（成片/替换/字幕/体验评分）
  films/<slot>-attempt-<i>.mp4  # Q0-09 拉回的真实成片（纳入 manifest.files 与 CI 归档上传）
  logs/*.log                    # instrumentation / q09 原始输出日志（便于排查，不纳入 manifest）
```

- 四个上下文哈希均为 64 位小写 SHA-256；`files` 登记所有被校验文件的相对路径与 SHA-256（文件缺失或不符 → `CHECKSUM_MISMATCH`/`MISSING_EVIDENCE`）。
- 四个上下文哈希在所有 `Q0-09.jsonl`、`Q0-08.jsonl` 记录与 `beta-manifest.json` 中必须完全一致，否则 `verify_beta_evidence.py` 报 `CONTEXT_HASH_MISMATCH`。因此 D1、D2 两次 `q09` 与最终 `manifest` 必须传同一组哈希，且若在两次 `q09` 之间修改了 Q0-08 文件，最后都要重跑 `manifest`。

## 2. 记录格式（`tools/g0/beta_evidence_schema.json`）

- 公共字段：`schemaVersion="1.0.0"`、`runId`、`gate`（`Q0-08`/`Q0-09`）、`deviceSlot`（`D1`/`D2`/`NA`）、`buildSha`、`modelSha`、`corpusSha`、`configSha`、`caseId`、`metric`、`metricType`（`boolean`/`number`）、`unit`（`boolean`/`score`）、`value`、`success`、`errorCode`、`startedAtUtc`、`finishedAtUtc`、`participantIdHash`。
- **Q0-09**：`metric="beta.offline.coldstart"`、`metricType="boolean"`、`unit="boolean"`、`caseId="coldstart-<0..9>"`、`deviceSlot="D1"`/`"D2"`、`participantIdHash=null`。每次采样动作完成都记 `success=true`：成片成功 `value=true, errorCode=null`；渲染/拉取/可播放校验失败记 `value=false, success=true, errorCode="RENDER_FAILED"|"PULL_FAILED"|"NO_OUTPUT_FILE"|"FILM_NOT_PLAYABLE"`（避免 `FAILED_SAMPLES`，但失败次数仍使成功数低于门槛而被拒）；只有 harness 本身异常才记 `success=false`（会被判 `FAILED_SAMPLES`）。每设备至少 10 次且成功 ≥9。
- **Q0-08**：每位参与者（`participantIdHash` 为 64 位小写 hex 匿名哈希）4 条记录：`beta.trial.film`、`beta.trial.replacement`、`beta.trial.caption`（boolean `value=true`）与 `beta.trial.rating`（number, `unit="score"`, `value` 1–5）。`deviceSlot="NA"`、`gate="Q0-08"`、`success=true`。至少 6 名不同参与者。`--trial-jsonl` 传入前会校验 UTF-8、非空、逐行 JSON 且 `gate=="Q0-08"`。

### buildSha 口径核实

- `android/app/src/main/java/com/xianying/g0/EvidenceRecorder.kt` 的 `validateContext()` 只要求 `buildSha` 匹配 `[0-9a-f]{64}`（64 位小写 hex），本身不计算哈希；`tools/g0/run_android_benchmarks.ps1` 也是接收外部传入的 `BuildSha`，同时传给 instrumentation（`-e buildSha`）与 manifest。
- 因此 `buildSha` 是外部冻结并全程一致的构建摘要（推荐直接使用已签名发布 APK 的 SHA-256，或团队约定的 64hex 构建上下文摘要），不是直接填写 40 位 git commit。
- 子命令 `q09` / `manifest` / `all` 的 `--build-sha` 参数支持两种输入：64 位小写 hex 原样使用；其他 git commit-ish（如 `HEAD`、短 SHA）先执行 `git rev-parse --verify <ref>^{commit}` 解析完整 commit，再取 `sha256(完整commit字符串ASCII)` 得到 64hex（确定性派生，同样须全程与 manifest 使用同一输入方式）。

## 3. 真实执行步骤

以下命令均在仓库根目录执行，`<HOST_DIR>` 替换为自托管机器上的持久证据目录绝对路径（如 Windows `D:\beta-evidence\store` 或 POSIX `/srv/xianying/beta-evidence`）。先安装 Debug APK 与 AndroidTest APK（`applicationId` 为 `com.xianying.beta`，若测试 APK runner 组件为 `com.xianying.beta.test/...` 请通过 `--runner` 显式覆盖）。

```bash
PY=python
EV=<HOST_DIR>
BUILD_SHA=$(sha256sum app-release.apk | cut -d' ' -f1)   # 或显式 64hex 常量
MODEL_SHA=<64hex>
CORPUS_SHA=<64hex>
CONFIG_FILE=config/g0/retrieval-policy.json
CONFIG_SHA=$(sha256sum "$CONFIG_FILE" | cut -d' ' -f1)
```

### 3.1 JUnit（本地单测 + 真机 instrumentation）

```bash
# 本地 Gradle 单测（默认读 android/app/build/test-results/testDebugUnitTest 下的 TEST-*.xml）
./gradlew :app:testDebugUnitTest
$PY tools/g0/collect_beta_evidence.py junit --evidence-dir "$EV"

# 真机 instrumentation 执行并直接转换 JUnit（原始日志保存到 logs/）
$PY tools/g0/collect_beta_evidence.py run-instrumentation \
  --evidence-dir "$EV" --serial <D1_SERIAL> \
  --class com.xianying.beta.BetaE2ETest \
  --runner com.xianying.beta/androidx.test.runner.AndroidJUnitRunner

# 或将已有 am instrument -w -r 日志离线转换为 JUnit（容错解析多行 stack=）：
$PY tools/g0/collect_beta_evidence.py junit --evidence-dir "$EV" --skip-local \
  --from-instrumentation-log /path/to/instrumentation.log
```

发布门要求所有 `junit/TEST-*.xml` 合计 `tests > 0`、`failures == 0`、`errors == 0`。若某份 XML 有失败，须修复后重新执行并清理旧的失败 XML 再重跑 `junit`。

### 3.2 Q0-09：D1/D2 各 10 次飞行模式冷启动离线成片

脚本在采样前强制执行并验证飞行模式：
`settings put global airplane_mode_on 1` → 广播 `android.intent.action.AIRPLANE_MODE` → `settings get global airplane_mode_on` 必须读回 `"1"`。读回不为 `"1"` 时立即以退出码 2 报错（stderr 为 JSON，错误码 `AIRPLANE_MODE_NOT_ENABLED`），**且不写/不改 `Q0-09.jsonl`**。设备序列号离线/不在线报 `ADB_UNAVAILABLE`（退出码 2）。

每次 attempt 依次：`am force-stop <package>` → `am start -W -n <activity>` 冷启动 → 独立 `am instrument -w -r -e class <render-test> <runner>`（默认方法 `com.xianying.beta.BetaE2ETest#fullVerticalChainScanPlanRenderEditReexport`）→ `ls -t <output-dir>` 取最新 `.mp4` → `adb pull` 到 `films/<slot>-attempt-<i>.mp4` → 用 `ffprobe` + `verify_rendered_video` 纯函数校验可播放（不启用要求 6 镜头的 `--gate-mode`）。

```bash
# D1（10 次；默认输出目录 /sdcard/Movies/Xianying；--restore-network 在结束时关闭飞行模式）
$PY tools/g0/collect_beta_evidence.py q09 \
  --evidence-dir "$EV" --serial <D1_SERIAL> --slot D1 --attempts 10 \
  --build-sha "$BUILD_SHA" --model-sha "$MODEL_SHA" \
  --corpus-sha "$CORPUS_SHA" --config-sha "$CONFIG_SHA" --restore-network

# D2（与 D1 记录合并保存，各 10 条；重复跑同一 slot 只替换该 slot 的记录，不累加）
$PY tools/g0/collect_beta_evidence.py q09 \
  --evidence-dir "$EV" --serial <D2_SERIAL> --slot D2 --attempts 10 \
  --build-sha "$BUILD_SHA" --model-sha "$MODEL_SHA" \
  --corpus-sha "$CORPUS_SHA" --config-sha "$CONFIG_SHA" --restore-network
```

可选参数：`--package`（默认 `com.xianying.beta`）、`--activity`（默认 `com.xianying.beta/.ui.MainActivity`）、`--render-test`、`--runner`、`--output-dir`。`--attempts <10` 允许采集调试，但发布门仍会因不足 10 次拒绝。`films/` 会随重跑覆盖对应 `<slot>-attempt-<i>.mp4`，因此定稿后应检查目录中没有多余的历史 mp4（否则也会计入 manifest 与上传）。

### 3.3 导入真实 Q0-08 试用记录并生成 manifest

```bash
$PY tools/g0/collect_beta_evidence.py manifest \
  --evidence-dir "$EV" \
  --build-sha "$BUILD_SHA" --model-sha "$MODEL_SHA" --corpus-sha "$CORPUS_SHA" \
  --config-sha "$CONFIG_SHA" \
  --trial-jsonl /path/to/real-q008-trial.jsonl
# 若省略 --config-sha，可用 --config-file 自动计算文件 SHA-256（默认 config/g0/retrieval-policy.json）：
#   --config-file config/g0/retrieval-policy.json
```

也可以一条命令跑完 junit → q09（单 slot）→ manifest → 发布门（`all` 模式只跑一个 `--slot`，双设备场景建议按 3.1→3.2→3.3 分步执行，最后单独跑发布门）：

```bash
$PY tools/g0/collect_beta_evidence.py all \
  --evidence-dir "$EV" --serial <D1_SERIAL> --slot D1 --attempts 10 \
  --build-sha "$BUILD_SHA" --model-sha "$MODEL_SHA" \
  --corpus-sha "$CORPUS_SHA" --config-sha "$CONFIG_SHA" \
  --trial-jsonl /path/to/real-q008-trial.jsonl \
  --summary-out "$EV/beta-summary.json"
```

CLI 退出码与输出约定：
- `0`：子命令采集成功；`all` 模式下表示发布门也通过并写出 `beta-summary.json`。
- `1`：`all` 模式采集完成但 `verify_beta_evidence` 判定证据不通过（stdout 为 verdict JSON，`BETA_NO_GO`）。
- `2`：参数错误（如缺 `--serial`、哈希非 64 位小写 hex）、adb 不可用、飞行模式开启失败、配置/IO 写失败等。所有错误均以单行 JSON `{"code":..., "message":...}` 写到 stderr，不打印 traceback。

手动跑发布门：

```bash
python tools/g0/verify_beta_evidence.py "$EV" --summary-out "$EV/beta-summary.json"
```

返回 0 且写出 `beta-summary.json` 才可视为 Beta 质量门通过；样本缺失、JUnit 有失败/错误、Q0-09 成功 <9、Q0-08 参与者 <6 或任务/评分不完整、哈希不符均返回非零且不写汇总。

## 4. `beta.yml` 与 `BETA_EVIDENCE_HOST_DIR` 配置

1. 在连接 D1/D2 的自托管 runner 机器上按第 3 节持续沉淀证据到固定宿主机目录 `<HOST_DIR>`。每次任何证据文件变动后，最后都要重新执行 `manifest`（发布门不做自动重哈希，以校验沉淀后的文件未被篡改）。
2. 在 GitHub 仓库 **Settings → Secrets and variables → Actions → Variables** 新建仓库变量 `BETA_EVIDENCE_HOST_DIR`，值为该宿主机目录的绝对路径（若自托管 runner 是 Windows 服务/容器，路径需对 runner 进程可见）。
3. `beta-release-gate` 执行流程：
   - 若 `BETA_EVIDENCE_HOST_DIR` 为空或目录不存在，显式报错退出 2 并提示生成方法（修复了此前 fresh checkout 下 `.beta-evidence` 永远为空的问题）。
   - 将该宿主机目录完整复制到 `$GITHUB_WORKSPACE/.beta-evidence`（在工作区副本上校验，`beta-manifest.json` 中的正斜杠相对路径保持不变），并删除副本里可能残留的旧 `beta-summary.json`。
   - 执行 `python tools/g0/verify_beta_evidence.py <workspace>/.beta-evidence --summary-out .../beta-summary.json`；退出码非 0 或 `beta-summary.json` 未生成都会让 job 失败（绝不静默通过）。
   - `if: always()` 上传 `beta-summary.json`、`gates/*.jsonl`、`junit/*.xml`、`films/*.mp4` 作为 `beta-gate-evidence` artifact（`if-no-files-found: warn`，因为失败时本就无 `beta-summary.json`，失败原因看 job 日志中的 issues JSON）。
4. **发布标签阻止（Q0-07）**：`beta.yml` 的 `push` 触发器同时包含 `branches: ["main"]` 与 `tags: ["v*"]`，因此推送 `v*` 标签也会运行 `beta-release-gate`。`create-tag-release` job 声明 `needs: beta-release-gate` 且 `if: startsWith(github.ref, 'refs/tags/v')`：只有 Beta 门禁返回 0 且 `beta-summary.json` 存在时，才用 `gh release create` 发布 GitHub Release；样本缺失或阈值不达标时门禁失败，Release 创建被跳过。该结构由 `tools/g0/test_beta_workflow_gate.py` 静态断言保护。

## 5. 离线验证情况与未验证项

- 已离线验证：`test_collect_beta_evidence.py`（20 个用例，覆盖 instrumentation 解析、q09 成功/失败/可播放/飞行模式/双槽合并、manifest 哈希与真实 `verify_beta_evidence` 端到端夹具、CLI 错误 JSON 与真实子进程退出码）及 `tools/g0` 全部单测通过；`beta.yml` 经 PyYAML 解析通过。
- 未验证项：未在真实 D1/D2 真机上执行过 `q09` / `run-instrumentation`，没有真实冷启动 10 次实测数值；真实 6 人试用 Q0-08 数据尚未产出；`BETA_EVIDENCE_HOST_DIR` 尚未在真实自托管 runner 上配置跑通 CI。
