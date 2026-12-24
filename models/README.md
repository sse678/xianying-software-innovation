# 模型资产目录

本目录只提交模型清单、Schema和说明，不提交模型权重、训练数据或转换工具缓存。

## 当前模型

- 基础模型：Apple MobileCLIP-S0
- 官方模型来源：`https://huggingface.co/apple/MobileCLIP-S0`
- 模型仓库修订：`71aa3e13dda93115871afbd017336535ba29886c`
- 官方实现修订：`48faa0fea4b08d74188b3841771aca6ff2c92852`
- 当前清单：`local-manifest.json`
- 运行时图像塔：`mobileclip_s0_image_fp32.onnx`
- 运行时文本塔：`mobileclip_s0_text_int8.onnx`
- 预研失败资产：`mobileclip_s0_image_int8.onnx`，真实图片平均余弦约0.388，不进入运行时默认路径
- 权重许可：Apple Machine Learning Research Model License
- 批准范围：仅限非商业学术研究与竞赛Beta测试，不得用于商业产品或服务

## 本地生成与校验

模型权重保存在仓库之外的本地缓存目录。G0-03取得真机结果前，当前量化模型只视为可运行候选资产，不作为效果合格结论。

双塔资产、分词器和缓存提示向量哈希统一记录在 `runtime-assets.json`。Gradle在打包前强制校验图像塔和文本塔SHA-256。

本地校验命令：

```powershell
python tools/g0/check_model_manifest.py --root . models/local-manifest.json <model-file>
```

检查器固定退出码：0批准、2命令行错误、10资产缺失、20许可阻断、30清单错误、40必选文件缺失、50完整性错误、60内部错误。
