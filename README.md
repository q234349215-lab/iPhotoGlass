# iPhotoGlass

iPhotoGlass 是一个面向 Android 的 iOS Photos 风格相册项目，当前开发版本为 **0.2.0（开发中）**。

## 当前已实现
- 读取设备照片与视频媒体库（按系统授权范围）
- 三列照片网格与基础照片预览
- 相簿按媒体库目录分组
- 文件名/相簿名称搜索
- 本地收藏标记
- 隐藏空间：PBKDF2 密码验证、Android BiometricPrompt 生物识别入口
- 隐藏空间导入文件使用 Android Keystore 管理的 AES-256-GCM 密钥加密

## 当前限制
- 这是持续开发中的版本，不是最终完整版。
- 隐藏空间导入的是加密副本；原始照片不会自动从系统图库删除，用户需自行确认并处理原件。
- Android 系统生物识别能力取决于设备是否设置并支持指纹/生物识别。
- 目前加密空间可加密保存图片/视频文件；应用内视频预览、批量迁移、最近删除、照片编辑、完整动画与更细致的 Liquid Glass 视觉效果仍在开发计划中。
- 用户仅授予“所选照片”权限时，应用只能读取被选择的媒体。

## 构建
需要 JDK 17、Android SDK（API 35）与 Gradle 8.9：

```bash
gradle assembleDebug
```

APK 输出位置：`app/build/outputs/apk/debug/app-debug.apk`。

也可以在 GitHub 仓库的 **Actions → Build iPhotoGlass APK** 中运行构建，下载构建产物。

## 安全说明
隐藏空间采用 AES-GCM 认证加密；密钥保存在 Android Keystore 中。卸载应用或清除应用数据会导致本地密钥/数据丢失。请勿将尚未验证的开发版用于唯一备份。
