# 照面 APK 本地核验

2026-12-07 核验开发机上的 [app-debug.apk](../../app/build/outputs/apk/debug/app-debug.apk)。

| 项目 | 核验结果 |
|---|---|
| 包名 | `com.zhaomian.oslab` |
| 版本 | `0.1.0`，versionCode `1` |
| Android API | 最低 `26`，目标 `36` |
| 原生架构 | `arm64-v8a`、`armeabi-v7a`、`x86`、`x86_64` |
| 大小 | 97,088,047 字节 |
| SHA-256 | `0948b4f769f6503cb478e13b6d7edaac463fc1f30f5c41591ac5800e9f91c59a` |
| 签名 | `apksigner` 验证通过，APK Signature Scheme v2，1 个签名者 |
| 内置模型 | 从包中分别核对 `det_500m.onnx`、`edgeface_xxs.onnx`、`minifasnet_v2.onnx` 的 SHA-256，三份均与模型规范一致 |

这是开发机的调试 APK。复建时按[工程说明](../../README.md#在-vs-code-构建)配置 JDK 17 和 Android SDK，按[模型来源与输入规范](../模型来源与输入规范.md)准备权重，从仓库根目录执行 `.\gradlew.bat assembleDebug`。重新构建后应核对新产物的签名和哈希。权重及含权重 APK 的分发范围遵循模型来源说明。

本轮只连接了 `emulator-5554`。物理设备连接后，按[真机验收记录模板](../真机验收记录模板.md)记录覆盖安装、离线运行、相机和完整三模型链路，随后确认最终提交包。
