> Historical stage log preserved on 2026-12-07. Superseded by the current root README, checklist and model specification. Earlier claims may be superseded by later corrections.

# 模型来源与输入规范

模型文件只放在 `app/src/main/assets/models/`，并由 `.gitignore` 排除。识别与活体推理均在设备本地运行；不得把人脸原始帧上传到服务端。更换模型文件前必须核对来源、输入输出和 SHA-256。

## SCRFD-500M-KPS

- 文件：`det_500m.onnx`，由 InsightFace `buffalo_sc.zip` 中提取。
- 来源：[InsightFace v0.7 模型发布](https://github.com/deepinsight/insightface/releases/tag/v0.7)。
- SHA-256：`5e4447f50245bbd7966bd6c0fa52938c61474a04ec7def48753668a9d8b4ea3a`。
- 输入：NCHW、RGB、640×640；归一化 `(pixel - 127.5) / 128`；输出 stride 8/16/32 的分类、边框和五点关键点。
- 许可提示：InsightFace 代码与预训练权重许可不同。README 提醒预训练权重仅限非商业研究用途；课程演示使用，不能据此推断可商用。

## EdgeFace-XXS

- 目标文件：`edgeface_xxs.onnx`；当前暂未放入仓库工作区。
- 参考 ONNX 导出：[yakhyo/edgeface-onnx](https://github.com/yakhyo/edgeface-onnx)，其 README 说明权重由官方 PyTorch 权重导出，XXS 文件约 4.9 MB，输入为对齐后的 112×112 人脸。
- 上游模型：[Idiap/EdgeFace-XXS](https://huggingface.co/Idiap/EdgeFace-XXS)，上游许可为 **CC BY-NC-SA 4.0**。转换成 ONNX 不会改变上游权重许可；课程项目仅作非商业展示，发布模型文件或 APK 时应保留归属和许可说明。
- 输入处理：SCRFD 五点关键点对齐到 ArcFace 112×112 模板；RGB、NCHW、float32，先 `/255` 再按每通道 mean=0.5/std=0.5 标准化到 `[-1, 1]`；输出 embedding 做 L2 归一化。
- 注册模板：只保存归一化 embedding 和用户自定义标签，不保存注册原始帧。相似度阈值需使用课程数据和设备实测校准，不能仅凭示例值判断身份。

## MiniFASNetV2 (2.7_80x80)

- 目标文件：`minifasnet_v2.onnx`；当前暂未放入仓库工作区。
- ONNX 来源：[garciafido/minifasnet-v2-anti-spoofing-onnx](https://huggingface.co/garciafido/minifasnet-v2-anti-spoofing-onnx)，模型卡注明源自 [minivision-ai/Silent-Face-Anti-Spoofing](https://github.com/minivision-ai/Silent-Face-Anti-Spoofing)。
- 许可：模型卡声明 Apache-2.0，与其所述上游项目相同；发布时保留 attribution 和 Apache-2.0 文本。
- 预期 SHA-256：`d7b3cd9ba8a7ceb13baa8c4720902e27ca3112eff52f926c08804af6b6eecc7b`；预期大小 1,744,116 bytes。文件接入时必须重新计算并比对。
- 输入：先以人脸框中心和较长边构造 2.7 倍边长正方形裁剪，越界补黑，缩放至 80×80；OpenCV 风格 BGR、NCHW、float32，像素除以 255。输出顺序 `[live, print-attack, replay-attack]`，应为三类概率。
- 活体判定使用多帧稳定策略；单帧分数不能直接作为真实身份或安全通行保证。

## 集成状态

`FaceModelRuntime.kt` 已提供两种模型的 ONNX Session 封装、输入尺寸/类型校验、EdgeFace 五点仿射对齐与 embedding 归一化、MiniFAS 裁剪与 BGR 预处理。模型资产尚未加入，因此对应的运行时启动和端到端输出仍待完成；目前没有把模型接入 UI 流程，也没有将未验证分数展示成检测结果。

下载受限时，可在 VS Code 终端通过 Clash 代理可用的网络路径下载到 `app/src/main/assets/models/`，然后核对：

```powershell
Get-FileHash .\app\src\main\assets\models\minifasnet_v2.onnx -Algorithm SHA256
Get-FileHash .\app\src\main\assets\models\edgeface_xxs.onnx -Algorithm SHA256
```

MiniFASNet 的哈希必须与上面列出的模型卡哈希一致。EdgeFace 导出版本要记录具体 Release/提交和文件哈希；当前上游 XXS PyTorch 权重校验信息不能代替 ONNX 文件自身哈希。

## MiniFASNet artifact verification update

The downloaded ONNX is 1,744,116 bytes and matches the SHA-256 above. See `minifasnet-model-inspection.json` for static input/output inspection. Input is float32 `[batch,3,80,80]`; output is float32 `[batch,3]`. The graph ends with MatMul and does not include Softmax: apply stable Softmax in the adapter. Upstream [test.py](https://github.com/minivision-ai/Silent-Face-Anti-Spoofing/blob/master/test.py) explicitly uses index 1 for real faces, contradicting the conversion model card summary previously recorded above. Use class 1 for live; retain attack indices 0 and 2 without assigning unverified print/replay labels. This update supersedes the class order/probability claims above. Inference and preprocessing parity still require verification.

## EdgeFace artifact verification update

The local `edgeface_xxs.onnx` is 5,133,128 bytes. SHA-256 `dc674de4cbc77fa0bf9a82d5149558ab8581d82a2cd3bb60f28fd1a5d3ff8a2f` matches the asset digest from https://api.github.com/repos/yakhyo/edgeface-onnx/releases/tags/weights . Static input: float32 `[batch_size,3,112,112]`; output: float32 `[batch_size,512]`. The adapter now accepts dynamic batch and validates the embedding dimension. All three assets are now present. Runtime validation is pending.

## MiniFASNet preprocessing correction

Upstream [generate_patches.py](https://github.com/minivision-ai/Silent-Face-Anti-Spoofing/blob/master/src/generate_patches.py) preserves bbox aspect ratio, limits scale to the source bounds, shifts the crop at image edges, and slices inclusive bottom/right coordinates. The previous square black-padded crop was incorrect for this reference pipeline.

Upstream [functional.py](https://github.com/minivision-ai/Silent-Face-Anti-Spoofing/blob/master/src/data_io/functional.py) implements ToTensor as BGR float32 in 0–255, without division by 255. [anti_spoof_predict.py](https://github.com/minivision-ai/Silent-Face-Anti-Spoofing/blob/master/src/anti_spoof_predict.py) uses this transform and applies Softmax after inference. Static inspection of the downloaded graph found input directly consumed by Conv, with no explicit Div/Sub/Mul normalization nodes. The adapter now follows upstream preprocessing. This supersedes earlier 0–1 and square-padding instructions above. Numerical parity against a reference runtime is still unverified; folded weight scaling in a converted artifact cannot be excluded by graph structure alone.
