# 显影 G0 Android实验工程

本工程只用于G0技术预演和证据写入，不含完整六页面产品逻辑。应用ID与命名空间固定为 `com.xianying.beta`，最低API 29，targetSdk 34，compileSdk 35。

## 固定版本

- Gradle 8.9
- Android Gradle Plugin 8.7.3
- Kotlin 2.0.21
- JUnit 4.13.2

Wrapper使用腾讯镜像下载Gradle 8.9。团队机器需要JDK 17或21、Android SDK 35和Build Tools 35.0.0，并通过 `ANDROID_HOME` 指向SDK，不提交 `local.properties`。

## 验证命令

```powershell
.\android\gradlew.bat -p android testDebugUnitTest lintDebug assembleDebug
```

当前诊断Activity只展示模型、查询、照片渲染、混剪、替换和证据导出入口，所有实验按钮保持禁用，等待对应G0任务接入。
