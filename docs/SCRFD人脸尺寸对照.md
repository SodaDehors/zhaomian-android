# SCRFD 人脸尺寸对照

2026-12-07 在 API 35 x86_64 模拟器上比较同一 SCRFD 权重的 640×640 和 320×320 模型输入。两档共用 Android 识别页的检测实现，固定 CPU、2 个算子内线程、置信度阈值 0.5 和 NMS 阈值 0.4。

素材为 scikit-image 提供的 NASA 公共测试图 `astronaut.png`。对原图手工标注一个脸框与五个关键点，再裁剪、缩放并放到 640×480 画布上。每档名义脸宽有两张派生图，一张居中，一张移到左上并镜像。人脸框和五点按同一变换推算。检出依据是同一张图上有一个预测框与标注框的 IoU 至少为 0.5。 [素材说明](https://scikit-image.org/docs/0.25.x/api/skimage.data.html#skimage.data.astronaut) · [固定版本源文件](https://raw.githubusercontent.com/scikit-image/scikit-image/v0.25.2/skimage/data/astronaut.png)

| 名义脸宽 | 640 检出 | 320 检出 |
|---:|---:|---:|
| 12 px | 0/2 | 0/2 |
| 16 px | 0/2 | 0/2 |
| 20 px | 1/2 | 0/2 |
| 24 px | 2/2 | 0/2 |
| 32 px | 2/2 | 0/2 |
| 48 px | 2/2 | 2/2 |
| 72 px | 2/2 | 2/2 |
| 96 px | 2/2 | 2/2 |
| 合计 | **11/16** | **6/16** |

共同检出的六个用例中，640 的 IoU 约为 0.87–0.90，320 为 0.83–0.93。每张图五点的平均像素误差在两档分别为 1.56–3.64 px 和 1.79–4.19 px。对这六张静态图，两档裁剪的 MiniFASNet 活体概率绝对差最大约 0.00196，EdgeFace 两档输出的余弦相似度为 0.8614–0.9637。测试独立执行两个下游模型以测量输入变化，运行时活体门控保持原样。特征向量仅在内存中用于计算相似度。

320 的额外漏检集中在这组派生图的 20–32 像素脸宽区间。结合此前的[尺寸耗时结果](相机异常与检测尺寸验证.md#scrfd-输入尺寸对照)，当前应用继续使用 640。16 张图来自同一张静态人像，位置和镜像同时变化，手工标注有误差。多人物、多姿态、真实光照的召回率，以及身份识别和活体准确率都需要独立真机样本。

## 复现

使用 Pillow 生成固定图，先安装应用与测试 APK，再执行以下命令。脚本校验源图和传输到 Android 后的 ZIP 哈希，公开测试图与派生图保存在本地测试目录。

```powershell
python .\scripts\Test-FaceScale.py --serial emulator-5554 --source .\test-results\face-scale-input\astronaut.png --output .\test-results\face-scale-new
```

本次 `test-results/face-scale-20261207-verified/` 保留标注、设备原始输出、派生图和逐项汇总。常规设备检查 `test-results/model-checks-20261207-165702.txt` 23 项通过，桌面回归 37 项通过。
