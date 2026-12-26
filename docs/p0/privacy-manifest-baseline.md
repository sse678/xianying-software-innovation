# 隐私与权限清单基线（P0-20）

来源：`android/app/src/main/AndroidManifest.xml` 与合并后的
`android/app/build/intermediates/packaged_manifests/debug/processDebugManifestForPackage/AndroidManifest.xml`
（2026-12-26 构建后静态解析）。

## 1. 应用主动声明的权限

| 权限 | 说明 |
|---|---|
| `READ_EXTERNAL_STORAGE`（maxSdk 32） | API 29–32 读取相册 |
| `READ_MEDIA_IMAGES` / `READ_MEDIA_VIDEO` | API 33+ 图片/视频读取 |
| `READ_MEDIA_VISUAL_USER_SELECTED` | API 34+ 部分照片选择 |
| `FOREGROUND_SERVICE` | 仅以 `tools:node="remove"` 移除 WorkManager 带入项，应用不使用前台服务 |

未声明：`INTERNET`（不联网、不上传）、`ACCESS_MEDIA_LOCATION`（不采集位置；`MediaStoreScanner` 读取
LATITUDE/LONGITUDE 时系统返回空值并回退为时间+视觉事件聚合）。

## 2. 依赖库合并进入的权限（WorkManager 运行所需，保留）

| 权限 | 来源 | 说明 |
|---|---|---|
| `ACCESS_NETWORK_STATE` | WorkManager | 仅读取网络状态以调度约束任务；应用无 INTERNET 权限，无法发起网络请求 |
| `WAKE_LOCK` | WorkManager | 任务执行期间保持唤醒 |
| `RECEIVE_BOOT_COMPLETED` | WorkManager | 重启后恢复未完成的后台任务（断点恢复） |
| `com.xianying.beta.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` | androidx.core | 应用内签名级权限，非系统权限 |

以上为 WorkManager 运行所需；如需完全移除需替换任务调度实现，不在 P0 范围内。

## 3. 组件导出

- `com.xianying.beta.ui.MainActivity`：`exported=true`（LAUNCHER 入口必需）
- `com.xianying.g0.MainActivity`：`exported=false`（G0 实验台仅应用内入口）

## 4. 自动化与待办

- `ManifestPolicyTest`（JVM）断言：源清单权限集合、无 `INTERNET`/`ACCESS_MEDIA_LOCATION`、
  g0 Activity 不导出、`FOREGROUND_SERVICE` 移除声明存在。
- 真机隐私检查（P0-20 完成标准）仍挂起：需 D1/D2 验证运行时授权、无网络请求与匿名导出行为。
