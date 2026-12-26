# Q0-10 许可与授权清单（模型 / 组件 / 素材 / 参与者）

> 状态：**进行中（组件与模型许可已可自动校验；C1 素材授权与参与者知情同意待人工补齐）**。
> 本清单只记录仓库内可核实并带自动校验的来源；不以公开常识代替逐项核对。

## 1. 模型与代码许可（已闭环，G0-01）

| 资产 | 许可/条件 | 证据 |
|---|---|---|
| MobileCLIP-S0 模型（ONNX 转换产物） | Apple ML Research Model License（**仅限研究/非商业 Beta**，`APPROVED_RESEARCH_BETA`；不得用于商业分发） | `licenses/Apple-ML-Research-Model-License.txt`、`docs/g0/model-license-review.md` |
| MobileCLIP 代码 | MIT | `licenses/MobileCLIP-Code-MIT.txt` |
| 源模型署名 | — | `notices/MobileCLIP-Source-Notice.txt` |
| ONNX 衍生/转换声明 | — | `notices/MobileCLIP-ONNX-Derivative-Notice.txt` |
| 运行时清单与打包 | SHA-256 固定并随 APK 打包到 `assets/mobileclip/` | `models/local-manifest.json`、`models/runtime-assets.json`、`android/app/build.gradle.kts`、`AssetPackagingTest` |

## 2. 运行时组件许可（离线自动核验已实现，待真机构建后 APK 内复核）

**解析口径**：`./gradlew --offline :app:dependencies --configuration debugRuntimeClasspath` 实际解析结果（快照：`docs/q0/runtime-dependencies.txt`），共 **142 个 `group:artifact:version` 坐标**（142 个不同 `group:artifact`），全部经本地 Gradle 缓存中的 POM/父 POM `<licenses>` 元数据核对：

| 许可 | 组件数 | 说明 | 许可证原文（已归档，SHA-256 固定） |
|---|---|---|---|
| Apache-2.0 | 141 | AndroidX（Compose/Material3/Room/WorkManager/Media3/lifecycle 等）、Kotlin stdlib、kotlinx.coroutines、kotlinx.serialization、Coil、OkHttp、Okio、Guava（33.3.1-android）、JetBrains annotations 等 | `licenses/Apache-2.0.txt`（SHA-256 `50e6751797c50dedd75ef1b8a0d9e42f5f8472e9fbce91f34718e9f97b0c780a`） |
| MIT | 1 | `com.microsoft.onnxruntime:onnxruntime-android:1.20.0`（POM 声明 `MIT License`） | `licenses/MIT.txt`（SHA-256 `2f07c72751aed99790b8a4869cf2311df85a860b22ded05fa22803587a48922c`，来自本机 ONNX Runtime 分发包 `onnxruntime/LICENSE` 原文） |

- **逐项映射清单**：`licenses/component-inventory.json`（记录每个组件 `license`、`licenseFile`、`resolvedVersions`、`pomLicenseNames`、许可证文本 SHA-256）。
- **自动校验器**：`tools/g0/check_component_licenses.py`（单测 `test_check_component_licenses.py` 12 用例）。校验：坐标与快照双向一致、无未映射/版本漂移/陈旧组件、许可证原文哈希与关键条款标记、4 份模型许可/署名文件存在；传 `--apk` 时还校验 APK 内 `assets/mobileclip/licenses/...` 与 `notices/...` 实际打包条目。
- **APK 打包**：`prepareMobileClipAssets` 现已额外打包 `licenses/Apache-2.0.txt` 与 `licenses/MIT.txt` 到 `assets/mobileclip/licenses/`（每次构建强校验 SHA-256），`AssetPackagingTest` 同步断言生成目录文件哈希。
- **托管 CI 门禁（Q0-05）**：`.github/workflows/g0.yml` hosted-unit 新增：
  - 仓库级组件许可校验（构建前）与 APK 内许可条目校验（构建后）；
  - Room Schema 一致性（`git diff --exit-code -- android/app/schemas`，因 KSP `room.schemaLocation` 直接写 `schemas/`）；
  - EDL/资产/清单套件真实执行断言（解析 `testDebugUnitTest` JUnit XML，确认 `EdlValidatorTest`、`AssetPackagingTest`、`ManifestPolicyTest` 执行且 0 failures/0 errors）；
  - 上传 JUnit XML、lint 报告、`app-debug.apk` 与许可报告 artifact（`q0-hosted-evidence`）。
- **非运行时依赖说明**：JUnit 4.13.2（EPL-1.0）与 AGP/KSP 为 `testImplementation` / 构建期工具，不在 `debugRuntimeClasspath` 142 个运行时坐标内，不随 APK 分发。
- **诚实边界**：Apache-2.0 文本取自本地 `guava` jar 内 `META-INF/LICENSE` 标准全文；组件许可原文已随 APK assets 打包，但 App 界面（关于页）是否提供用户可点击查阅入口未实现，当前通过 APK 内 assets 路径追溯。真实 CI runner 运行与 APK 内复核以本地 Gradle 重跑和 CI 执行记录为准。

## 3. 素材授权（C1 语料与演示素材）

- 仓库 `fixtures/g0/*.mp4` 为合成夹具（程序生成），非真实用户素材，无第三方版权。
- C1 授权语料（500 照片 + 20 短视频）尚未就绪（`docs/g0/corpus-manifest.md` 状态 `BLOCKED_EXTERNAL_AUTHORIZED_CORPUS`），授权书/匿名清单待补。

## 4. 参与者授权（Q0-08 试用）

- 6 人真实素材试用的知情同意/匿名化记录尚未开始（Q0-08 未开始）；不得伪造参与者记录或体验指标。

## 5. 结论

- 模型许可（研究/非商业限制明确）与 142 项运行时组件许可已建立可自动校验的追溯链并打包进 APK 资产。
- **C1 素材授权书、Q0-08 参与者知情同意与匿名哈希记录仍需人工补齐** → **Q0-10 仍为进行中（未通过）**。
