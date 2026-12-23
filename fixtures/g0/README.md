# G0主机测试素材

本目录包含由主机ffmpeg确定性生成的测试素材和清单，不含私人照片或视频。

## 文件

- `sync_markers.mp4`：8秒、720×1280、30帧、H.264、AAC 48kHz；1.0、4.0、7.0秒设置白色闪光和1kHz提示音。
- `normalization_source.mp4`：3秒、1280×720、25帧、AAC 44.1kHz，音频起始PTS非零。
- `manifest.json`：文件大小、SHA-256和ffprobe规格。

## 生成与检查

```powershell
python tools/g0/generate_sync_fixture.py fixtures/g0
python -m unittest tools/g0/test_fixture_manifest.py -v
python tools/g0/check_media_fixture.py fixtures/g0/sync_markers.mp4
python tools/g0/check_media_fixture.py fixtures/g0/normalization_source.mp4
```

生成器使用ffmpeg bitexact选项、固定参数和单线程编码。测试验证两次生成字节一致、清单哈希一致、损坏素材被拒绝以及ffprobe规格通过。
