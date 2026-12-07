# 照面 iOS 真机测试版

`ios/` 与 Android 的 `app/` 并列。iOS 使用 SwiftUI、AVFoundation 和 ONNX Runtime 1.22.0，目标为 iOS 17 及以上的 iPhone 竖屏。三个主页面沿用 Compose 版的紫白配色、图标、卡片和导航，并在构建时直接打包[共用设计参数](../docs/design/tokens.json)。

## 在自己的 iPhone 上运行

1. 在 Mac 上使用 Xcode 16 或更新版本。终端若没有 `pod`，可用 Homebrew 安装 `brew install cocoapods`。
2. 按[模型来源与输入规范](../docs/模型来源与输入规范.md)准备三份权重，放入 `ios/Models/`。构建也可直接使用同一工作区 `app/src/main/assets/models/` 中的文件。系统页显示每份文件的哈希校验状态。
3. 在仓库根目录执行下面两步。首次安装依赖需要联网。

   ```sh
   cd ios
   pod install
   open Zhaomian.xcworkspace
   ```

4. 在 Xcode 选中 **Zhaomian** 目标，在 **Signing & Capabilities** 中选自己的 **Personal Team**。如果提示 Bundle Identifier 已被占用，改成自己唯一的标识。
5. 连接自己的 iPhone，按系统提示信任电脑、开启开发者模式。选中手机，点运行。进入「识别」后授权前摄。

## 实现范围

- 识别使用 SCRFD 检测框与五点。打开「联合推理实验」后，MiniFASNet 达到门控条件才执行 EdgeFace 特征提取和本地匹配。
- 注册先取得同意，再采集并确认保存。名称和特征用 AES-GCM 写入本机文件，密钥存于 Keychain。支持同名和相似模板提示、确认删除。
- 系统页用 iOS 单进程采集，支持 1／2 个 ONNX 算子内线程、最新帧策略、阶段耗时和最近 240 帧 CSV。安卓 AIDL 实验仍在 Android 端。CSV 的回调到提交耗时使用单调时钟。

## 验收清单

- [x] 建立独立 Xcode 工程，接入共用设计参数和三份模型的本地打包与哈希校验。
- [x] 完成识别、注册、系统及实验页的 SwiftUI 实现。
- [x] 完成 Swift 语法、工程引用、共享方案及模型资源配置的静态检查。
- [ ] 在 Mac 上解析依赖和编译，再签名安装到 iPhone。
- [ ] 对照 Android 实机截图，复核三页字号、卡片间距、相机框与五点叠层。
- [ ] 在 iPhone 上验收相机权限、镜像与裁剪、暂停恢复、离线注册／匹配／删除及 CSV 导出。
- [ ] 使用同一组固定输入对比两端张量和模型输出，再记录真机三模型性能。
