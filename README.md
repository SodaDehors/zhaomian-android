# 照面

iPhone 个人测试版位于 [ios/](ios/README.md)，包含 Xcode 工程、权重复用和真机验收说明。

2026-12-07 新增开发检查点：iOS 独立推理进程，以及两端的前后摄像头切换、相册图片识别和一键四组性能对比。使用方法及本轮验证进度见[图片工具与摄像头切换](docs/图片工具与摄像头切换.md)。iOS 新版 Debug／Release 编译通过；新增功能的完整真机验证、Android 新版编译和设备测试尚未完成。下文既有测试数字属于此前基线，不代表本次新增功能已全部通过。

操作系统综合实验的原生 Android 应用。围绕本地人脸检测、活体与身份识别，展示进程隔离、线程调度、信号量限流、CameraX 背压和可追溯的实验记录。

当前为 **2026-12-07 开发检查点**，应用版本 0.1.0，尚未完成最终课程验收。使用 VS Code、Android SDK 和 API 35 模拟器开发，不要求安装 Android Studio。

[开发清单](开发清单.md) · [文档导航](docs/README.md) · [本版验证与限制](docs/版本状态-20261207.md) · [Figma 设计](https://www.figma.com/design/S71ybgeBlwUNGSv9eRCWpi?node-id=2-22)

仓库内设计材料见[设计说明](docs/design/README.md)，包括页面状态、组件参数和配色快照；可编辑原稿保留在上述 Figma 链接中。

## 已实现

| 模块 | 当前能力 |
|---|---|
| 识别与注册 | CameraX 前摄、SCRFD 框与五点、MiniFASNet 多帧门控、EdgeFace 512 维特征、本地匹配与未知身份反馈 |
| 本地模板 | 授权后注册、命名、重复提示、删除；Android Keystore AES-GCM 加密，不保存原始摄像头帧 |
| 进程与线程 | 本地后台串行执行／独立 `:inference` AIDL 服务；独立 PID、请求编号、超时、重连及迟到回调隔离 |
| 流量控制 | 单请求 Semaphore；1／2 个算子内线程；最新帧／阻塞生产者队列深度 2 |
| 测量与归档 | 单帧时序、分析 FPS、均值／P50／P95、CSV、最近六份归档、重启回读及配置比较保护 |
| 实验工具 | Perfetto 标记与对账、CPU 时间差分、PSS／RSS 快照、固定输入线程对照、CSV 校验与汇总 |

最新设备检查 **23/23**、桌面测试 **37/37** 通过。模拟器通过识别页完成一轮无人脸采集，**483 行、21 列** CSV 与归档核对一致，原有四份归档保留。固定输入线程对照包含 **360 次**计时及输出一致性检查。模拟器已分别验证[窗口渲染与卡顿](docs/UI绘制与卡顿采集.md)及[分析回调到叠层实际呈现](docs/Perfetto追踪验证.md#识别叠层呈现复核)。

尚未完成参考实现数值对照、识别／活体准确率及阈值校准、完整受控线程／背压对照、采集至屏幕实际呈现的时序、物理 Android 设备和最终视觉验收。无人脸摄像头测试不执行完整活体／特征计算；模型层合成张量对照不能替代真实识别性能。

## 技术环境

Kotlin 2.2.20、Compose、CameraX 1.5.1、ONNX Runtime Android 1.22.0、Service/AIDL、ExecutorService、Semaphore、Perfetto。

构建使用 JDK 17、Gradle Wrapper 8.13、AGP 8.11.1、compile/target SDK 36、Build Tools 36.0.0，最低 API 26。依赖以 [app/build.gradle.kts](app/build.gradle.kts) 为准。

## 在 VS Code 构建

1. 配置 JDK 17 与 Android SDK，在终端设置 `JAVA_HOME`，将 SDK 的 platform-tools 加入 PATH。
2. 在根目录创建不提交的 `local.properties`，例如 `sdk.dir=D:/DevTools/AndroidSDK`，替换为本机目录。
3. 按[模型规范](docs/模型来源与输入规范.md)取得三份模型、核对 SHA-256，放入 `app/src/main/assets/models/`。仓库不分发权重；缺少模型时应用不能完成推理。
4. 构建与安装：

```powershell
.\gradlew.bat assembleDebug
adb devices -l
adb -s emulator-5554 install -r .\app\build\outputs\apk\debug\app-debug.apk
```

首次构建需获取 Gradle／Maven 依赖；缓存完整后可添加 `--offline`。覆盖安装需与现有应用签名一致，不应通过卸载来保留既有模板／归档。APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。

没有安卓手机时参照[模拟器开发](docs/模拟器开发.md)。脚本默认路径针对原开发机，换电脑需按参数及环境变量配置。

## 验证与实验

```powershell
# Python 标准库测试，不需要 Android 设备
python -W error::ResourceWarning -m unittest discover -s scripts/tests -v

# 构建、安装应用与测试 APK，执行设备检查
.\scripts\Test-Models.ps1 -Serial emulator-5554
```

设备检查见[模型设备检查](docs/模型设备检查.md)，其他命令和指标口径见[文档导航](docs/README.md)。从新会话开启联合推理，应用单独保留 15 秒预热、30 秒测量和用于确认覆盖的边界帧。切换配置后重新采集。

新版 CSV 为 21 列，增加三个模型计时。旧 16／18 列 CSV 和 schema=1／2 归档仍可读取，未知配置不补默认值。新保存使用 schema=3。采集与比较步骤见[真机采集与对照](docs/真机采集与对照.md)。

## 仓库范围

提交源代码、构建包装器、测试、实验模板与文档。不提交权重、APK、签名材料、本地配置、SDK／AVD／Gradle 缓存、注册数据、原始测试输出或 Trace。`test-results/` 只保留在开发机；文档记录验证结果和复现入口，不把克隆仓库当作已重新验收。

模型来源、许可提示、输入输出及哈希统一维护在[模型规范](docs/模型来源与输入规范.md)。本项目用于课程实验，不用于真实门禁或身份认证决策。
