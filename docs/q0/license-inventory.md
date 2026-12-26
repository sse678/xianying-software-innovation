# Q0-10 许可与授权清单（模型 / 组件 / 素材 / 参与者）

> 状态：**进行中（待复核/待人工授权材料）**。本清单仅记录当前仓库可核实的来源；
> 每个依赖的 LICENSE 文本未随仓库分发，发布前须按锁定版本核对实际 POM/仓库许可证并留存副本。

## 1. 模型与代码许可（已闭环，G0-01）

| 资产 | 许可/条件 | 证据 |
|---|---|---|
| MobileCLIP-S0 模型（ONNX 转换产物） | Apple ML Research Model License（研究/非商业 Beta，`APPROVED_RESEARCH_BETA`） | `licenses/Apple-ML-Research-Model-License.txt`、`docs/g0/model-license-review.md` |
| MobileCLIP 代码 | MIT | `licenses/MobileCLIP-Code-MIT.txt` |
| 源模型署名 | — | `notices/MobileCLIP-Source-Notice.txt` |
| ONNX 衍生/转换声明 | — | `notices/MobileCLIP-ONNX-Derivative-Notice.txt` |
| 运行时清单与打包 | SHA-256 固定并随 APK 打包到 `assets/mobileclip/` | `models/local-manifest.json`、`models/runtime-assets.json`、`android/app/build.gradle.kts`、`AssetPackagingTest` |

## 2. 主要依赖组件（按 `android/gradle/libs.versions.toml` 锁定版本）

| 组件 | 版本 | 公开许可（待发布前复核 LICENSE 副本） |
|---|---|---|
| Kotlin / kotlinx.coroutines | 2.0.21 / 1.9.0 | Apache-2.0 |
| AndroidX：core-ktx、activity-compose、navigation-compose、lifecycle、Compose BOM/Material3、Room、WorkManager、Media3 | 见 `libs.versions.toml` | Apache-2.0 |
| Coil | 2.7.0 | Apache-2.0 |
| ONNX Runtime Android | 1.20.0 | MIT |
| JUnit | 4.13.2 | EPL-1.0 |
| AGP / KSP / Gradle（构建期，不随 APK 分发） | 8.7.3 / 2.0.21-1.0.28 | Apache-2.0 |

**待办**：发布前对每个已锁定依赖核对实际 `LICENSE`/`NOTICE` 并归档到 `docs/q0/licenses/`（或第三方 NOTICE 文档）；本表仅列举公开许可，尚未逐项留存原件。

## 3. 素材授权（C1 语料与演示素材）

- 仓库 `fixtures/g0/*.mp4` 为合成夹具（程序生成），非真实用户素材，无第三方版权。
- C1 授权语料（500 照片 + 20 短视频）尚未就绪（`docs/g0/corpus-manifest.md` 状态 `BLOCKED_EXTERNAL_AUTHORIZED_CORPUS`），授权书/匿名清单待补。

## 4. 参与者授权（Q0-08 试用）

- 6 人真实素材试用的知情同意/匿名化记录尚未开始（Q0-08 未开始）；不得伪造参与者记录或体验指标。

## 5. 结论

- 模型许可与 APK 署名条件可追溯（G0-01 已批、APK 内含 4 份文件并经 `AssetPackagingTest` 校验）。
- 组件 LICENSE 原件、C1 素材授权与参与者同意记录仍需人工补齐 → **Q0-10 未通过（进行中）**。
