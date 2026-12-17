# 见微 Jianwei · 端侧人脸识别系统

西南大学《操作系统》综合实验 · 邓思礼、李浩

见微在手机上完成人脸检测、活体判断和身份匹配。Android 是课程实验平台，iOS 客户端用于对比两套系统的进程通信与相机处理方式。两端都使用 ONNX Runtime 1.22.0，模型和模板均在本地运行或存储。

| 实时识别 | 人员注册 | 系统状态 |
| :---: | :---: | :---: |
| ![暂停预览和活体开关](docs/design/scan.png) | ![注册入口与本地模板](docs/design/people.png) | ![推理耗时和进程配置](docs/design/system.png) |

iPhone 真机截图，注册信息已遮挡。界面设计见 [Figma 原型](https://www.figma.com/design/S71ybgeBlwUNGSv9eRCWpi?node-id=2-22) 和 [配色与布局参数](docs/design/tokens.json)。

## 从注册到识别

1. 打开「注册」，经本人同意后采集单人正脸，确认保存加密特征。应用会检查重名和相似模板，用户可随时删除模板。
2. 在「识别」页授权相机，开启「活体与身份匹配」。系统自动判断人数，仅在单人场景继续匹配。相册图片可单独分析，不能用于证明现场活体。
3. 在「系统」页选择单进程或双进程、1 或 2 个模型算子线程。重新采集后查看阶段耗时、帧率和 IPC 往返时间，或导出 CSV。

「一键性能对比」使用同一张图片，组合两种进程模式与两种线程数。每组预热 2 次、计时 10 次。静态图片的处理速度与相机实时帧率分开统计。

## 一帧图像如何处理

```mermaid
flowchart LR
    A[相机回调] --> B[SCRFD 检测与五点定位]
    B -->|单人| C[MiniFASNetV2 活体判断]
    B -->|无人或多人| F[更新界面]
    C -->|连续三帧通过| D[人脸对齐与 EdgeFace 特征提取]
    C -->|未通过| F
    D --> E[本地余弦匹配]
    E --> F
```

检测输入边长在 Android 上默认为 640，在 iOS 上为 320。活体模型输入为 80 × 80，特征模型输入为 112 × 112，输出 512 维向量。活体阈值 0.90 和身份余弦阈值 0.55 用于教学实验，尚未通过大规模样本校准。

| 机制 | [Android](app/src/main/java/com/zhaomian/oslab) | [iOS](ios/Zhaomian) |
| --- | --- | --- |
| 界面与采集 | Kotlin、Compose、CameraX | Swift、SwiftUI、AVFoundation |
| 双进程分工 | 主进程检测人脸，`:inference` 服务执行活体判断与特征提取 | 独立扩展执行三个模型，主应用负责相机、匹配与界面 |
| 进程通信 | [Binder / AIDL](app/src/main/aidl/com/zhaomian/oslab) | [ExtensionFoundation / XPC](ios/ZhaomianInference) |
| 任务调度 | 分析与远程推理分别使用单线程执行器，进程内以 Semaphore 限制在途请求 | 后台串行队列分析视频帧，XPC 请求设有超时处理 |
| 相机背压 | 保留最新帧，或使用深度为 2 的阻塞队列 | 丢弃过期帧 |
| 模板保护 | Android Keystore 与 AES-GCM | Keychain 与 AES-GCM |

Android 的[远程调用](app/src/main/java/com/zhaomian/oslab/RemoteInferenceClient.kt)记录请求编号与超时，系统页可模拟服务终止并观察重连。[帧计时](app/src/main/java/com/zhaomian/oslab/FrameMeasurements.kt)记录从相机回调到界面状态提交的耗时，屏幕绘制时间另计。资源采集与设备检查工具位于 [scripts](scripts)。

## 准备模型

仓库不包含模型权重。按下表获取文件，遵守各来源的使用与分发许可。创建 `app/src/main/assets/models/` 并将三个文件放入其中。iOS 构建会优先读取 `ios/Models/`，缺少时复用 Android 目录中的对应文件。

| 文件 | 大小 bytes | 来源 |
|---|---:|---|
| `det_500m.onnx` | 2524817 | [InsightFace v0.7](https://github.com/deepinsight/insightface/releases/tag/v0.7) 的 `buffalo_sc.zip` |
| `edgeface_xxs.onnx` | 5133128 | [yakhyo/edgeface-onnx weights](https://github.com/yakhyo/edgeface-onnx/releases/tag/weights)，上游 [Idiap EdgeFace-XXS](https://huggingface.co/Idiap/EdgeFace-XXS) |
| `minifasnet_v2.onnx` | 1744116 | [garciafido ONNX 模型](https://huggingface.co/garciafido/minifasnet-v2-anti-spoofing-onnx)，上游 [Silent-Face-Anti-Spoofing](https://github.com/minivision-ai/Silent-Face-Anti-Spoofing) |

<details>
<summary>模型文件 SHA-256 校验值</summary>

| 文件 | SHA-256 |
|---|---|
| `det_500m.onnx` | `5e4447f50245bbd7966bd6c0fa52938c61474a04ec7def48753668a9d8b4ea3a` |
| `edgeface_xxs.onnx` | `dc674de4cbc77fa0bf9a82d5149558ab8581d82a2cd3bb60f28fd1a5d3ff8a2f` |
| `minifasnet_v2.onnx` | `d7b3cd9ba8a7ceb13baa8c4720902e27ca3112eff52f926c08804af6b6eecc7b` |

</details>

## 构建与安装

### Android · API 26 及以上

使用 JDK 17、Android SDK 36、Build Tools 36.0.0 和仓库自带的 Gradle 8.13。设置 `ANDROID_HOME` 或在根目录的 `local.properties` 中指定 `sdk.dir`。将 SDK 的 `platform-tools` 加入 PATH，连接开启 USB 调试的手机。

在项目根目录执行以下命令。Windows PowerShell 下将 `./gradlew` 换为 `./gradlew.bat`。

```sh
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### iOS · iOS 17 及以上，双进程需 iOS 26 及以上

在安装了 Xcode 26 或更新版本及 CocoaPods 的 Mac 上执行以下命令。

```sh
cd ios
pod install
open Zhaomian.xcworkspace
```

在 Xcode 中为 `Zhaomian` 和 `ZhaomianInference` 选择同一签名团队，选中 iPhone 后运行。如更改 Bundle Identifier，需同步更新主应用与扩展的标识、两端 XPC 校验代码和扩展的 `Info.plist`。

若无法下载 ONNX Runtime，可在 `ios/` 下用 `python3 prepare-local-runtime.py` 准备本地依赖，再执行 `ZHAOMIAN_ORT_LOCAL_ROOT=.build pod install --no-repo-update`。
