# MobileCLIP-S0 模型许可审查

审查编号：G0-MCLIP-S0-20261223-01  
审查日期：2026-12-23  
审查范围：非商业学术竞赛Beta测试APK的模型衍生品分发

## 官方来源

- 模型页：`https://huggingface.co/apple/MobileCLIP-S0`
- 模型仓库修订：`71aa3e13dda93115871afbd017336535ba29886c`
- 原始权重：`mobileclip_s0.pt`
- 原始权重大小：215934653字节
- 原始权重SHA-256：`809b408eff74f8058843e86a1f92967097d42ba782450e85b8f4867b7f0ca0b7`
- 代码仓库：`https://github.com/apple-aiml-research/ml-mobileclip`
- 代码仓库修订：`48faa0fea4b08d74188b3841771aca6ff2c92852`

## 条款核对

1. 代码使用MIT许可，分发代码副本时保留版权和许可声明。
2. 模型权重使用Apple Machine Learning Research Model License Agreement，不是MIT或普通开源许可。
3. 许可范围明确授予为Research Purposes使用、复制、修改、分发和创建模型衍生品的权利。
4. Research Purposes限定为非商业科学研究与学术开发、实验、分析和测试，不包含商业利用、产品开发或商业产品服务。
5. 分发模型或衍生品必须附带许可协议，保留规定的Apple归属文字，并明确标识衍生品及修改。
6. 项目不下载或分发训练数据，`dataIncluded`固定为false。

## 人工结论

结论：`APPROVED_RESEARCH_BETA`。

批准仅覆盖本项目的非商业学术研究、竞赛Beta测试和效果评估。Apple名称、MobileCLIP名称及许可协议不得用于暗示Apple对本项目的认可。

该结论只处理许可与分发条件，不证明模型性能或量化效果。当前静态QDQ图像塔在官方示例图片上的FP32/INT8平均余弦约为0.388，最低约0.285，未通过质量门，因此Android运行时改用FP32图像塔；文本INT8/FP32样例余弦约为0.605，仍需真机语义质量验证。图像编码速度、文本质量和设备兼容性继续由G0-03在D1、D2上验证。

## 随附文件

- `licenses/MobileCLIP-Code-MIT.txt`
- `licenses/Apple-ML-Research-Model-License.txt`
- `notices/MobileCLIP-Source-Notice.txt`
- `notices/MobileCLIP-ONNX-Derivative-Notice.txt`

模型权重和ONNX文件不进入Git，项目只保存清单、哈希、许可和非商业研究用途结论。
