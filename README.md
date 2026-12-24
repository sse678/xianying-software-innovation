# 显影项目策划书

本仓库用于管理全国大学生软件创新大赛 AI+影像方向作品“显影”的策划书和软件框架设计文档。

## 仓库文件

- `CST v0.docx`：当前正式策划书成稿
- `Software Framework Design.docx`：Beta v0 软件框架设计基线
- `软件设计清单.docx`：Beta v0 软件设计实施优先级
- `docs/superpowers/plans/2026-12-23-g0-technical-pre-research.md`：G0-01至G0-07详细预研执行计划
- `tools/g0/`：G0证据契约、汇总器和自动化测试
- `evidence/g0/`：脱敏证据说明与后续汇总目录
- `models/`：模型清单、Schema和模型资产说明
- `licenses/`、`notices/`：第三方许可副本、来源署名和衍生品声明
- `fixtures/g0/`：主机端确定性音画同步与规范化测试素材
- `android/`：G0 Android实验工程、证据写入器和Gradle Wrapper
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

## Git 管理约定

- Word 成稿直接纳入版本管理。
- 每次修改文档后提交一个新版本。
- 提交信息使用 Conventional Commits，例如 `docs: revise CST v0 proposal`。
- `main` 只保存经过复核的稳定稿，个人修改在主题分支完成。
- Word 属于二进制文件，同一时间只安排一名成员编辑同一版本。
- 合并前至少由一名非编辑成员核对内容、格式和版本记录。
- 临时文件、Office 锁文件和本地转换产物不提交。

完整操作步骤见 `CONTRIBUTING.md`。
