# Perfetto 追踪验证

2026-12-05：已接入 Android Trace 标记和本地采集／检查脚本，在 API 35 模拟器保存一次真实系统 Trace，并将其中 15 条完整双进程帧链与同会话 CSV 对齐。记录在开发机本地，没有安装额外分析工具。

2026-12-07 补测了[识别叠层到 SurfaceFlinger 呈现](#识别叠层呈现复核)，并加入相机时间戳校验。

## 标记与线程

| 标记 | 含义 |
|---|---|
| `zm.frame.<会话前缀>.f<帧号>` | 分析回调到释放 ImageProxy 的工作线程区间 |
| `zm.detect` | 图像转换、SCRFD 推理及检测解码的整体调用 |
| `zm.preprocess` | 准备下游模型输入；无脸帧只准备控制信息 |
| `zm.rotate` | 单人脸场景实际创建正向图像的区间；无人脸／多人或原方向为 0 时不会出现 |
| `zm.local.infer` | 单进程下游管线调用 |
| `zm.ipc.<会话>.f<帧>.req<编号>` | 客户端请求调用，包含服务连接等待、服务执行及返回处理 |
| `zm.remote.req<编号>` | 服务线程任务，包含解析、模型准备、执行、回调和清理 |
| `zm.remote.<会话>.f<帧>.req<编号>` | 服务内实际管线执行，与客户端请求对应 |
| `zm.minifas` / `zm.edgeface` | 仅在对应模型实际被调用时出现 |
| `zm.match` | 授权采集或身份匹配的特征回调 |
| `zm.uiwait.<会话>.f<帧>` | UI 任务入队附近到主线程开始执行的异步等待区间 |
| `zm.ui.<会话>.f<帧>` | UI 状态提交／失效结果处理，不表示屏幕绘制完成 |

同步区间使用 finally 配对结束；异步等待区间在 API 29+ 记录，关闭操作幂等。API 26–28 仍可执行同步标记，当前文字配置采集脚本要求 API 29+。

本次主进程 PID 5513、分析线程 TID 5606；服务 PID 5576、服务分析线程 TID 5622；UI 线程 TID 5513。分析和服务 Executor 的 Java 线程名分别为 `zhaomian-frame-analysis` 与 `zhaomian-remote-inference`。ORT 的 intra-op 配置由模型加载代码设置，不能将该数值等同于整个进程的线程总数。

## 重复采集

1. 安装最新 debug APK，打开识别页并保持分析。要验证远程链路，先在系统页切换“双进程”，返回识别页开启实验推理。
2. 在项目的普通 VS Code PowerShell 终端运行：

```powershell
.\scripts\Capture-Trace.ps1 -Serial emulator-5554 -Seconds 12
```

脚本使用设备内置 Perfetto，采集调度、Binder、相关 atrace 类别及进程信息。配置采用 16 MiB 环形缓冲；同时保存 pbtxt 配置、Trace 和含设备信息、时间、文件大小、SHA-256 的采集凭据。配置通过管道传递，适配 Perfetto 无法直接读取 shell 临时文件的情况。stdout／stderr 不决定成功，ADB 退出码与文件检查决定采集结果。

3. 采集后回到系统页导出同会话 CSV，再用 ADB 取回保存文件。运行本地检查：

```powershell
python .\scripts\Inspect-Perfetto.py <Trace路径> --require-remote --measurements-csv <CSV路径>
```

检查脚本仅使用 Python 标准库，解析本采集配置对应的未压缩 ftrace protobuf 字段，输出 `.inspection.json` 和 `.slices.csv`。要求真实调度事件、检测与 UI 段、不同 PID 的远程执行，以及对应帧号、请求号和时间包含关系全部满足。它不是完整的 Perfetto Trace Processor，不能代替 Trace 健康／丢失数据检查或完整性能分析。

## 本次证据

目录：`test-results/perfetto/`。

- Trace：`20261205-211742-7fcfa0.perfetto-trace`，16,356,262 字节，配置时长 12 秒。
- SHA-256：`d8f3b3165c1a9e836243e1930a4b9bf2a1759aab613a4cd0e4a70f6779cb9201`。
- 配置与采集凭据：同名 `.pbtxt` 和 `.json`；采集日志：`test-results/trace-capture.txt`。
- 同会话 CSV：`zhaomian-e3e75bb3.csv`，405 条记录，包含 404 条有效提交和 1 条丢弃。
- Trace 中 45,039 条 `sched_switch`，其中 7,635 条切换涉及已标记的应用线程；系统级 Binder transaction 事件 8,330 条。这些系统总数不能全部归因于本应用。
- 完整关联出 15 条帧链，15/15 与 CSV 中的会话、帧号、IPC 编号和单调时钟时间包含关系匹配；检查报告 10 项均通过。

以帧 #316 为例：分析线程区间约 640.322 ms；IPC 区间 34.572 ms；服务实际管线段 0.025 ms；UI 等待段 10.948 ms；CSV 的回调到 UI 状态提交为 651.082 ms。服务管线段与 CSV 的服务处理区间边界不同，不能混用这两个数值来推算纯传输时间。

本次使用模拟器合成摄像头画面，返回 NoFace。活体／特征模型调用段未触发，不能把本次采集视作三模型识别耗时基准。环形缓冲和采集边界可能使首尾区间不完整；检查只选取完整区间，没有宣称整份 Trace 无丢失。

工具检查还覆盖了空 Trace、截断 protobuf、无关字段中的伪标记，以及错误 CSV 请求编号，均被拒绝；真实 Trace 与 CSV 重新检查通过。记录在 `test-results/trace-inspector-checks.json`。应用侧改动后，v5 设备回归仍为 15/15，报告 `test-results/model-checks-20261205-211107.txt`。

## 摄像头 I/O 分层示意

下图是架构关系，不代表本次已逐层测量驱动或 HAL 的时间。

```mermaid
flowchart TD
    subgraph OS[Android 系统层]
        D[摄像头传感器与驱动] --> H[Camera HAL]
        H --> S[CameraService]
    end
    subgraph APP[主进程]
        C[Camera2 与 CameraX] --> P[PreviewView 预览]
        C --> W[分析 Executor 与 SCRFD]
        W --> R[Binder 与 AIDL 客户端]
        R --> M[本地特征匹配]
        M --> U[主线程 Compose 状态提交]
        U --> O[Canvas 叠层绘制]
    end
    S --> C
    R --> I[独立推理服务]
    I --> R
    O --> F[SurfaceFlinger 合成及呈现]
```

Camera HAL 接收和管理采集请求，驱动及传感器负责底层采集。应用通过 Camera2 使用系统相机服务，CameraX 再将图像交给分析回调。Camera2 的时间戳来源声明决定是否能将 `ImageInfo.timestamp` 同 `elapsedRealtimeNanos()` 比较。相机源时间戳只定位一帧采集的源时间，驱动中断、HAL 处理、CameraX 排队各段仍需要各自的时间证据。

## 识别叠层呈现复核

在识别页开启联合推理，保持界面前台。显示帧时间线采集需要 Android API 31 或更高，以及支持 FrameTimeline 的设备。使用[官方 Trace Processor](https://perfetto.dev/docs/analysis/trace-processor)在本机处理。

```powershell
.\scripts\Capture-Trace.ps1 -Serial emulator-5554 -Seconds 12 -FrameTimeline
python .\scripts\Inspect-DisplayTimeline.py <Trace路径> --trace-processor <TraceProcessor路径> --output .\test-results\display-timeline\复核输出
```

工具按会话和帧号对齐 `zm.capture`、`zm.ui`、`zm.draw`。Canvas 绘制必须嵌套在该应用主线程的 `Choreographer#doFrame` 内。随后用 Android 提供的 surface 帧编号匹配应用窗口 FrameTimeline，再用 display 帧编号找到 SurfaceFlinger 的实际呈现时间。没有呈现、掉帧或不完整的帧不计入；同一个分析结果可能重复绘制，以其首次确认呈现计入。此处测量的是分析结果叠层，独立的实时预览帧未逐帧配对。

API 35 模拟器上，单进程、默认 2 个算子内线程、最新帧背压，使用合成前摄无人脸。12 秒 Trace 中确认 112 个分析结果从 CameraX 回调到叠层实际呈现，均值 135.53 ms，P50 129.58 ms，P95 174.15 ms。Trace Processor 未报告 error 或 data-loss 计数，有 37 条 ftrace 配置通知。原始文件 `test-results/display-timeline/20261207-151815-a99699.perfetto-trace`，核对表与摘要位于同目录的 `verified-overlay/`。

Camera2 报告 REALTIME，但在这 112 个已关联帧中，96 个相机时间戳晚于对应的分析回调。报告保留异常计数，采集到呈现统计留空。真机复测时加 `--require-sensor`，要求每个已关联帧都具备顺序一致的 REALTIME 源时间戳。本次还验证了严格模式拒绝这份追踪，旧 Trace 缺少叠层呈现证据时也会被拒绝。

参考：[Android Trace API](https://developer.android.com/reference/android/os/Trace) · [Perfetto Android 采集](https://perfetto.dev/docs/quickstart/android-tracing) · [Perfetto 命令行](https://perfetto.dev/docs/reference/perfetto-cli) · [Ftrace 事件字段定义](https://android.googlesource.com/platform/external/perfetto/+/refs/heads/main/protos/perfetto/trace/ftrace/ftrace_event.proto)。
