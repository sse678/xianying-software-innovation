# G0-03 MobileCLIP检索基准运行手册

## 设备与素材

- D1：API 29，4至6GB内存。
- D2：API 34，6至8GB内存。
- 图片样本：至少100张授权照片，建议覆盖横竖屏和不同拍摄时间。
- 查询样本：至少200条有效热态样本，分别运行动态文本与缓存提示模式。
- 计时前清除后台视频、渲染和下载任务，关闭省电模式，保持充电状态一致。

## 模型资产

构建前设置 `XIANYING_MODEL_DIR` 指向Git之外的模型目录。Gradle任务会验证以下SHA-256后打包：

- `mobileclip_s0_image_int8.onnx`
- `mobileclip_s0_image_fp32.onnx`
- `mobileclip_s0_text_int8.onnx`

分词器、缓存提示向量和运行时清单位于Android assets。模型缺失或哈希不一致时构建失败。当前运行时默认加载FP32图像塔和INT8文本塔；图像塔INT8在官方示例图片上的平均余弦约0.388，已拒绝进入默认路径。

## 热态查询

热态样本从提示查找或文本编码前开始，到加权检索、MMR和Top12返回结束，不包含结果页首帧。动态与缓存模式必须分别记录：

- D1、D2各至少200个有效样本。
- 构建SHA、模型SHA、语料SHA和配置SHA保持一致。
- 记录P50、P95和最大值；目标为10000条向量热态P95不超过300毫秒。
- 结果是否符合门槛由任务6统一判定，运行脚本不修改原始样本。

## 冷态查询

冷态由主机对每台设备执行：

1. 安装Debug APK。
2. 确认 `ColdQueryTest` 被安装。
3. 执行 `adb shell am force-stop com.xianying.beta`。
4. 使用 `am instrument` 传入 `coldRun=true`、设备槽位、构建、模型、语料和配置哈希，以及指向 C1 授权语料的 `corpusDir`。
5. 真实 C1 素材的 512 维向量在计时外预先编码并缓存（禁止合成向量）；冷态计时从证据 `start` 开始，覆盖双塔加载、分词器与缓存读取、10000 条索引构建及首次缓存查询，至 `stop` 结束。
6. 从应用外部证据目录拉取JSONL；原始媒体和证据不提交Git。

冷态结果单独报告，不与300毫秒热态门槛混合。

完整自动化入口为 `tools/g0/run_android_benchmarks.ps1`。脚本依次执行 5 个 instrumentation 类（`ColdQueryTest`、`HotQueryBenchmarkTest`、`ImageEncodingBenchmarkTest`、`MixedRenderTest`、`ReplacementBenchmarkTest`），并将每轮证据按 `<OutputDirectory>/<DeviceSlot>/<runId>/<mode>-evidence` 分目录拉取。调用前安装 Debug APK 与 AndroidTest APK，且提供真实参数：`buildSha`、`modelSha`、`corpusSha`、`configSha`、`fixtureSha` 均为 **64 位小写十六进制 SHA-256**（与 `tools/g0/evidence_schema.json` 及 `EvidenceRecorder.validateContext()` 一致）；`CorpusDir` 与 `FixtureDir` 分别指向设备可读的 C1 授权语料目录与 G0 fixtures 目录。脚本在调用 `am instrument` 前校验哈希格式，位数不符直接以非零退出；每轮显式指定 `-e class` 与同一个 `-e runId`、清空远端证据目录，先校验 `am instrument` 的测试方法输出（`OK (N tests)`、失败与跳过均为 0），再独立统计拉回 JSONL 的有效样本数（冷态 ≥1、热态 dynamic/cached 各 ≥200、图片 ≥100、替换 ≥10）并核对四项哈希与 `runId`，任一不符以非零退出。

## 图片编码

模型预热后，计时从读取位图开始，经过缩放裁剪、推理、归一化和记录生成，目标为单张P95不超过70毫秒、批量不低于15张每秒。首次模型加载不计入单张指标，但单独报告。

## 质量门

必须比较真实照片上的FP32与INT8向量余弦、TopK一致率和召回变化。当前主机验证只证明ONNX图可执行，不构成真机质量通过。
