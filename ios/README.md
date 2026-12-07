# 照面 iOS 真机测试版

`ios/` 与 Android 的 `app/` 并列。iOS 使用 SwiftUI、AVFoundation 和 ONNX Runtime 1.22.0，支持 iOS 17 及以上的 iPhone 竖屏；双进程需要 iOS 26 或更新系统。三个主页面沿用 Compose 版的紫白配色、图标、卡片和导航，并在构建时直接打包[共用设计参数](../docs/design/tokens.json)。

## 在自己的 iPhone 上运行

1. 在 Mac 上使用 Xcode 26 或更新版本，包含 iOS 26 SDK。终端若没有 `pod`，可用 Homebrew 安装 `brew install cocoapods`。
2. 按[模型来源与输入规范](../docs/模型来源与输入规范.md)准备三份权重，放入 `ios/Models/`。构建也可直接使用同一工作区 `app/src/main/assets/models/` 中的文件。系统页显示每份文件的哈希校验状态。
3. 在仓库根目录执行下面两步。首次安装依赖需要联网。

   ```sh
   cd ios
   pod install
   open Zhaomian.xcworkspace
   ```

4. 在 Xcode 的 **Zhaomian** 和 **ZhaomianInference** 两个目标中，在 **Signing & Capabilities** 选择自己的 **Personal Team**。如果更换 Bundle Identifier，需同步修改主应用、扩展和 `RemoteFaceModels.swift`、`InferenceExtension.swift`、扩展 `Info.plist` 中的主应用／扩展标识。
5. 连接自己的 iPhone，按系统提示信任电脑、开启开发者模式。选中手机，点运行。进入「识别」后授权前摄。

### 默认依赖下载站不可用时

如果 CocoaPods 镜像超时，或 `download.onnxruntime.ai` 出现证书错误，可在 `ios/` 目录运行：

```sh
python3 prepare-local-runtime.py
ZHAOMIAN_ORT_LOCAL_ROOT=.build pod install --no-repo-update
open Zhaomian.xcworkspace
```

此流程从微软发布的 `Microsoft.ML.OnnxRuntime 1.22.0` NuGet 包提取 iOS XCFramework，校验压缩包 SHA-256，再取包内记录的接口源码提交 `f217402897f40ebba457e2421bc0a4702771968e`。默认官方 Git 仓库不可用时，尝试同一提交的 GitHub 副本；提交不匹配会停止。保留的两份 `runtime-podspecs/` 规范来自 CocoaPods Specs 的 1.22.0 版本。源码和二进制缓存放在忽略的 `.build/`，不修改系统证书设置。

本地依赖模式下，之后重新执行 `pod install` 也需带上 `ZHAOMIAN_ORT_LOCAL_ROOT=.build`。`Podfile.lock` 已锁定两个运行库的 1.22.0 版本。

### 已验证的真机安装

2026-12-07：使用 Xcode 27.0（27A266a），在 iPhone 15 Pro Max、iOS 27.2.1 上完成 Debug 编译、Personal Team 签名、安装及启动。三份模型的文件大小和 SHA-256 均与项目规范一致。用户已确认原单进程版的相机、注册和识别可以使用。

首次安装后如系统阻止启动，在手机「设置 → 通用 → VPN 与设备管理 → 开发者 App」中信任自己的开发者账户，再启动「照面」。

## 实现范围

- 识别和注册取景支持前后摄像头切换。识别页可打开相册图片识别和一键性能对比，系统页也提供性能对比入口；具体步骤见[图片工具与摄像头切换](../docs/图片工具与摄像头切换.md)。新增工具已通过 Debug／Release 编译，完整真机验证待继续。
- 识别使用 SCRFD 检测框与五点。打开「联合推理实验」后，MiniFASNet 达到门控条件才执行 EdgeFace 特征提取和本地匹配。
- 注册先取得同意，再采集并确认保存。名称和特征用 AES-GCM 写入本机文件，密钥存于 Keychain。支持同名和相似模板提示、确认删除。
- 系统页支持单／双进程，支持 1／2 个 ONNX 算子内线程、最新帧策略、阶段耗时和最近 240 帧 CSV。iOS 双进程使用 ExtensionFoundation 和 XPC，Android 的 AIDL 实现在 Android 端。CSV 的回调到提交耗时使用单调时钟。

## 双进程使用与限制

1. 在「系统」选择「双进程」和 1／2 个推理线程。
2. 返回「识别」。相机与界面由主进程负责，模型在独立扩展进程执行。注册同样使用所选模式。
3. 需要活体和特征匹配时，打开「联合推理实验」。
4. 运行一段时间后回到「系统」，检查「上次采集模式」为双进程，并确认主进程 PID 与推理进程 PID 不同。进入系统页会停止相机和释放推理连接，因此展示的是最近一次采集记录。

测试设备上，通用扩展进程约 35 MiB 时会被 iOS 以 `per-process-limit` 关闭。为适配该限制，SCRFD 使用模型原有的动态输入能力，将检测输入设为 320×320；单、双进程都使用该尺寸，避免比较时输入不同。模型权重与哈希不变，画框和五点按真实缩放比例解码。相较原先 640×640，对远处小人脸的检测能力可能降低，仍需实景验证。MiniFASNet 80×80、EdgeFace 112×112 保持模型规定尺寸。

「IPC 往返（含推理）」包含帧复制、编码、模型计算及返回，不是纯通信耗时。CSV 追加进程模式、主／子 PID、请求编号、往返时间、子进程服务时间和检测输入边长，可用于同尺寸、同线程数下的比较。双进程提供隔离，不保证更快。

Debug 构建可用启动参数 `--verify-ipc` 运行真机验证，并在应用 Documents 写入 `ipc-verification.json`。验证使用合成图像和固定数值张量，检查真实检测、活体与特征模型执行、与单进程输出的一致性、不同 PID、请求编号及子进程退出后的重建；不写入人脸模板。该入口和主动结束测试子进程的命令不会编入 Release。

2026-12-07 最终真机验证通过：主 PID 1597、推理 PID 1599、重新建立的推理 PID 1601；连续检测 30 帧，同时执行 31 次活体和特征模型测试，固定输入的活体输出 3 维、特征输出 512 维，与单进程结果最大差值为 0。子进程主动退出后可用 2 线程重新建立并恢复检测。Debug、Release 均编译通过，手机安装的是签名的 Debug 版本。合成图像没有人脸，此验证不代表实际人脸的活体门控与注册匹配已全部验收。原始报告保存在本地 `.build/ipc-verification.json`。

## 验收清单

- [x] 建立独立 Xcode 工程，接入共用设计参数和三份模型的本地打包与哈希校验。
- [x] 完成识别、注册、系统及实验页的 SwiftUI 实现。
- [x] 完成 Swift 语法、工程引用、共享方案及模型资源配置的静态检查。
- [x] 在 Mac 上解析依赖和编译，再签名安装到 iPhone（2026-12-07，已启动）。
- [ ] 对照 Android 实机截图，复核三页字号、卡片间距、相机框与五点叠层。
- [ ] 在 iPhone 上验收相机权限、镜像与裁剪、暂停恢复、离线注册／匹配／删除及 CSV 导出。
- [ ] 使用同一组固定输入对比两端张量和模型输出，再记录真机三模型性能。
