# Perfetto 追踪验证

2026-12-05：已接入 Android Trace 标记和本地采集／检查脚本，在 API 35 模拟器保存一次真实系统 Trace，并将其中 15 条完整双进程帧链与同会话 CSV 对齐。记录在开发机本地，没有安装额外分析工具。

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
    end
    S --> C
    R --> I[独立推理服务]
    I --> R
```

完整采集到屏幕显示的时间、HAL／驱动精确归因、受控预热与多轮性能对照、物理安卓设备结果仍待完成。

参考：[Android Trace API](https://developer.android.com/reference/android/os/Trace) · [Perfetto Android 采集](https://perfetto.dev/docs/quickstart/android-tracing) · [Perfetto 命令行](https://perfetto.dev/docs/reference/perfetto-cli) · [Ftrace 事件字段定义](https://android.googlesource.com/platform/external/perfetto/+/refs/heads/main/protos/perfetto/trace/ftrace/ftrace_event.proto)。
