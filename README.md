# 显影项目策划书

本仓库用于管理全国大学生软件创新大赛 AI+影像方向作品“显影”的策划书和软件框架设计文档。

## 仓库文件

- `CST v0.docx`：当前正式策划书成稿
- `Software Framework Design.docx`：Beta v0 软件框架设计基线
- `软件设计清单.docx`：Beta v0 软件设计实施优先级
- `docs/superpowers/plans/2026-12-23-g0-technical-pre-research.md`：G0-01至G0-07详细预研执行计划
- `docs/superpowers/plans/2026-12-25-beta-prototype-repair.md`：Beta修缮执行计划（五层架构与照片成片纵向真链）
- `tools/g0/`：G0证据契约、汇总器和自动化测试
- `evidence/g0/`：脱敏证据说明与后续汇总目录
- `models/`：模型清单、Schema和模型资产说明
- `licenses/`、`notices/`：第三方许可副本、来源署名和衍生品声明
- `fixtures/g0/`：主机端确定性音画同步与规范化测试素材
- `android/`：Android工程（G0实验台 + 显影Beta五层原型）、证据写入器和Gradle Wrapper
- `models/runtime-assets.json`：图像塔、文本塔、分词器和缓存向量的运行清单
- `CHANGELOG.md`：版本修改记录
- `CONTRIBUTING.md`：团队分支、提交和评审规范
- `.githooks/`：提交信息检查钩子
- `.github/`：修订任务与合并请求模板

## 当前文档

- 文件：`CST v0.docx`
- 版本：CST v0
- 状态：初版完整稿
- 内容口径：项目尚未开展实验，研发、测试、试用、进度和预算均按阶段计划撰写
- 软件框架文件：`Software Framework Design.docx`
- 软件框架版本：BFD v1.0
- 软件框架状态：Beta v0 设计基线，性能与效果指标均为待验证目标
- 实施清单文件：`软件设计清单.docx`
- 实施清单版本：DCL v1.0
- 实施清单状态：依据BFD v1.0确定的G0、P0、Q0、P1和P2优先级

## 文档范围

`CST v0.docx` 包含十章正文、三线表、图位名称、静态目录和页眉页码。参考文献目录暂未填写，正文保留政策与公开数据的引用编号。

`Software Framework Design.docx` 包含十三章软件框架设计，明确产品范围、模块接口、MobileCLIP检索门槛、Media3渲染与音轨、WorkManager恢复、九状态迁移、Android权限矩阵、测试证据、CI发布门和七周范围控制。

`软件设计清单.docx` 将框架要求拆分为技术预研门G0、发布阻断项P0、质量验收Q0、稳定增强P1和后置能力P2，并规定立即执行顺序与优先级调整规则。

## Android 原型状态（Beta 0.2.0-alpha）

- 工程：`android/`，applicationId `com.xianying.beta`，minSdk 29 / targetSdk 34；入口 `com.xianying.beta.ui.MainActivity`（应用名"显影"），欢迎页保留 G0 实验台入口。
- 架构：domain / data / usecase / ui 四层加 g0 模型适配；UI 只调用用例层（含只读 QueryUseCase），项目状态来自持久化九状态机，界面不持有业务状态。
- 已实现纵向链：权限授权（API 29/33/34 矩阵、部分照片选择器兜底）→ MediaStore 扫描索引（数据库断点恢复）→ 意图解析 → 检索/锚点/叙事 → EDL 校验与修订持久化 → 手动渲染导出（分段缓存增量重渲，缓存键+大小+SHA-256 校验）→ ExoPlayer 成片播放 → 单镜头替换与有证据字幕编辑（新修订不覆盖旧成片）。
- 本地门禁（2026-12-26，含 Q0 第二轮）：`testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest` exit 0；JVM 单测 232 个（34 套件）、失败 0；Python `unittest discover` 292 tests OK（0 跳过）；lint 错误 0；产出 `app-debug.apk`（内含 4 份模型许可/署名 + `Apache-2.0.txt` + `MIT.txt`，共 6 份法律文件）与 `app-debug-androidTest.apk`；清单权限与隐私基线见 `docs/p0/privacy-manifest-baseline.md`，Q0 状态见 `docs/q0/q0-execution-status.md`。
- 真机验收全部挂起：当前无连接真机；androidTest（DAO 契约、真实 MediaStore 扫描、五检查点强杀恢复、局部重渲、G0-05 渲染、权限矩阵、E2E 纵向真链）已编写并编译通过，设备到位后执行（逐套件 run、即时采集证据、E2E 最后；权限矩阵三档 API 需 29/33/34 各一台设备分别验证）；G0-05 门禁保持阻断，渲染路径未标记验收。
- 所有性能与效果数字（索引耗时、渲染耗时、局部重渲 10 秒等）均为待真机验证目标，当前没有任何已验证结论。
- 构建要求：环境变量 `XIANYING_MODEL_DIR` 指向 MobileCLIP-S0 模型目录（构建时 SHA-256 校验），`GRADLE_USER_HOME` 指向 Gradle 缓存；命令 `.\android\gradlew.bat -p android testDebugUnitTest lintDebug assembleDebug`。

## Git 管理约定

- Word 成稿直接纳入版本管理。
- 每次修改文档后提交一个新版本。
- 提交信息使用 Conventional Commits，例如 `docs: revise CST v0 proposal`。
- `main` 只保存经过复核的稳定稿，个人修改在主题分支完成。
- Word 属于二进制文件，同一时间只安排一名成员编辑同一版本。
- 合并前至少由一名非编辑成员核对内容、格式和版本记录。
- 临时文件、Office 锁文件和本地转换产物不提交。

完整操作步骤见 `CONTRIBUTING.md`。
