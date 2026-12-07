> Historical stage log preserved on 2026-12-07. Superseded by the current root README, checklist and model specification. Earlier claims may be superseded by later corrections.

# 照面

## 当前实现与验证状态

最新[会话实验配置](../会话实验配置与归档兼容.md)已贯通摄像头、三模型、独立服务及归档：支持 1／2 线程、最新帧／阻塞队列 2，v8 设备检查 22/22、桌面检查 27/27 通过。新会话 567 行原始记录与带配置 CSV 逐字段一致；旧三份归档保留，重启后四份记录及配置回读通过。整链路受控性能与 UI 卡顿对照仍待完成。

2026-12-07 新增[固定输入的模型线程对照](../固定输入线程对照.md)：三个模型分别比较 1／2 个算子内线程，18 区块、360 次计时与全部输出比较通过，25 项桌面测试通过。本组固定输入下 2 线程模型耗时较低，保留应用原有 2 线程默认值；摄像头端到端线程／背压与 UI 卡顿对照仍待完成。

截至 2026-12-06 复核，三份模型权重已在本地通过校验并集成；支持前摄检测与五点、授权注册、Keystore AES-GCM 加密模板、本地匹配、单／双进程切换、Semaphore 限流及断连重绑。人脸帧和特征只在本地处理，模型权重、注册数据和测试输出不提交到 Git。模型来源、许可、校验值和输入规范见[模型来源与输入规范](../模型来源与输入规范.md)。

API 35 模拟器 v7 设备检查 19/19 通过；已验收单帧事件、FPS/P50/P95、CSV 实际保存／取消及内容一致性，并采集到双进程 Perfetto Trace。[实验对照页与本机归档](../实验对照页与归档验证.md)已接入真实数据，三份实际会话共 465 帧与 CSV 逐字段一致，进程重启前后文件一致；2026-12-07 已补齐模拟器冷启动后的页面可视回读验收。已完成[模拟器无人脸六轮基线](../模拟器六轮基线-20261205.md)，271 条测量样本通过校验；模式差异方向不一致，尚无性能优劣结论。随后[移除无人脸／多人路径的无效整图旋转](../图像方向处理优化验证.md)，保留后端状态重置，单、双进程诊断均通过。注册与匹配有用户实际使用反馈，但识别准确率、照片／屏幕回放防御、阈值校准、物理设备性能、完整三模型和更严格输入／负载控制的对照仍待完成。

操作系统综合实验的原生 Android 应用，使用 Kotlin、Compose 和 CameraX。开发进度与验收标准见[开发清单](../../开发清单.md)。

验证记录：[注册与匹配](../注册与匹配验证.md) · [双进程与背压](../双进程与背压验证.md) · [时序统计与 CSV](../时序统计与CSV验证.md) · [Perfetto 追踪](../Perfetto追踪验证.md) · [受控对照实验协议与汇总工具](../受控对照实验协议.md)。

已准备 [CPU／内存诊断采样工具](../CPU与内存采样.md)，使用现有 ADB 和 Python 标准库。2026-12-07 在 API 35 模拟器取得 90 份有效内存快照；随后以[进程 CPU 时间差分](../进程CPU差分采样.md)解决原生 cpuinfo 窗口滞后，两种模式各运行 60 秒，共 116 个有效进程区间与原始数据重算一致。21 项桌面测试通过。[实测记录](../资源采样实测-20261207.md)保留完整条件、读取时间界限及纠正记录；当前为无人脸诊断，尚无资源优劣结论。

## 本地人脸检测模型

从 InsightFace 的 `buffalo_sc.zip` 中取出 `det_500m.onnx`，放入 `app/src/main/assets/models/`，然后重新构建 APK。InsightFace 预训练权重仅限非商业研究使用，权重文件保留在开发机本地并由 Git 排除。 [官方发布页](https://github.com/deepinsight/insightface/releases/tag/v0.7) · [权重使用条款](https://github.com/deepinsight/insightface/blob/master/python-package/README.md#license)

当前本机权重的 SHA-256 为 `5e4447f50245bbd7966bd6c0fa52938c61474a04ec7def48753668a9d8b4ea3a`。模型接收 NCHW RGB 浮点输入，像素按 `(pixel - 127.5) / 128` 归一化。动态输入默认使用 640 × 640。输出是步长 8、16、32 的三组分数、框和关键点。

开发验证已覆盖 Kotlin 解码、五点坐标、阈值筛选、NMS 和错误形状。桌面 OpenCV 使用固定为 640 × 640 的临时输入形状跑通九个输出；应用仍使用原始 ONNX 文件。桌面与 Android 的同图校验待真机测量。

## 用 VS Code 构建

在 VS Code 中打开项目根目录后新建 PowerShell 终端。本机工作区已指定 JDK 17 和 Android SDK API 36。换电脑时，在 `local.properties` 指定该电脑的 SDK 目录，并让终端的 `JAVA_HOME` 指向 JDK 17。

```powershell
.\gradlew.bat assembleDebug
```

首次构建可能需要下载尚未缓存的 Gradle 或 Maven 依赖。构建产物位于 `app/build/outputs/apk/debug/app-debug.apk`。

## 安装到真机

在 Android 手机上开启 USB 调试，连接电脑并确认手机上的调试授权。

```powershell
adb devices -l
adb install -r .\app\build\outputs\apk\debug\app-debug.apk
```

打开「照面」，点击「开启摄像头」并授权。检查前摄、暂停和恢复，试单人、无人脸和多人同框；转动设备后确认框和五点关键点与镜像预览仍对齐。

## 本地模型文件

三份模型保留在 `app/src/main/assets/models/`，由 Git 排除。EdgeFace-XXS 摘要为 `dc674de4cbc77fa0bf9a82d5149558ab8581d82a2cd3bb60f28fd1a5d3ff8a2f`（5,133,128 字节）。静态检查报告在 `docs/edgeface-model-inspection.json` 和 `docs/minifasnet-model-inspection.json`。文件校验和合成输入推理已验证，完整精度评估仍需独立测试。
