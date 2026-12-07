# CPU 与内存诊断采样

2026-12-06：新增标准库脚本 `scripts/Capture-Resources.py`，利用本机已有 ADB 读取照面主进程及 `:inference` 服务的资源诊断数据。已完成解析、模拟 ADB 流程和无设备失败路径验证；**尚无真实设备 CPU／内存采样结果**。应用界面的未测量内存项继续留空。

## 采集范围

| 数据 | 来源及处理 |
|---|---|
| 主进程／服务 PID | 每轮重新执行 `pidof`，不把上轮 PID 当作仍然有效；出现多个 PID 时拒绝猜选 |
| PSS | `dumpsys meminfo <pid>` 的 TOTAL PSS，记录原始 KiB 值；PID 和进程名必须匹配 |
| RSS／Swap PSS | 读取对应 TOTAL 字段；格式没有提供时留空，不当作 0 |
| CPU | 保留 `dumpsys cpuinfo` 中目标 PID／进程名的原生百分比；不截断到 100，也不换算为整机容量占比 |
| CPU 区间 | 保存原生 `CPU usage from …ms to …ms ago` 头及区间长度；零长度或缺少区间会标记错误 |
| 读取时间 | CPU 和每个进程内存查询分别记录宿主 UTC 起止时间，保留查询耗时与错位 |
| 原始证据 | 保存本应用的 CPU 行和经 PID／名称核对后的 meminfo 文本；不归档其他应用的 CPU 行 |

LOCAL 也采集仍存活的推理服务，避免将缓存服务的内存漏掉。LOCAL 缺少服务是允许状态，REMOTE 缺少服务或任一模式缺少主进程则结果标为不完整。CPU 行未出现时可能只是该原生报告没有列出该进程，记录为 `unreported`；新建／移除标记也单列，均不伪造 0%。

Android 官方将 meminfo 定位为时点内存诊断，PSS 对共享页作比例分摊；RSS 与 PSS 不可混用。[官方 dumpsys 说明](https://developer.android.com/tools/dumpsys) · [官方内存诊断说明](https://developer.android.com/topic/performance/memory/guide/tools-overview)。CPU 输出的区间头和进程行可在 [AOSP ProcessCpuTracker 源码](https://android.googlesource.com/platform/frameworks/base.git/+/master/core/java/com/android/internal/os/ProcessCpuTracker.java)中核对。

## 运行方式

先在 VS Code 普通终端启动已有模拟器：

```powershell
.\scripts\Start-Emulator.ps1
```

打开应用，选择模式，进入识别页并开启联合推理。稳定运行后，在另一个 VS Code 终端开始**独立诊断轮次**：

```powershell
python .\scripts\Capture-Resources.py `
  --serial emulator-5554 `
  --mode REMOTE `
  --workload no-face `
  --session 实际会话前缀 `
  --notes 'API35 模拟器合成摄像头；宿主后台负载未隔离' `
  --seconds 60 `
  --interval 2 `
  --output .\test-results\resources\本轮唯一编号
```

每次使用新目录，脚本拒绝覆盖已有目录。支持 5–300 秒采集和 1–30 秒的最小轮次间隔；查询较慢时顺延，不并发启动或追赶积压查询。结束时可能因最后一轮查询而超出名义时长，收据保留实际时长。脚本不启动、安装、结束应用，也不切换摄像头或运行模式。

`--mode`、`--workload`、`--session` 和备注均为操作者声明，不能凭这些标签证明应用实际采用了对应配置。建议每轮前记录系统页配置，并保留同会话帧 CSV 作为关联证据。更换 PID 时按新 PID 分开分析；本工具不自动合并跨进程重启的数据。

## 输出与状态

- `capture.json`：设备／系统信息、操作者声明、请求与实际时长、查询错误及缺进程计数、最终状态和局限。
- `resources.csv`：每轮主进程与推理服务各一行，保存 PID、内存原值、CPU 原生区间及每次查询时间。
- `cpu-*.txt`：原生区间头及本应用行；其他应用行不保存。
- `memory-*.txt`：单个目标进程的原始内存报告；查询或校验失败则保存错误说明。

`recorded` 只表示本轮按约定完成记录，不代表输出已经完成物理设备性能验收，也不保证每个 CPU 字段都有数值。`incomplete` 表示有查询异常或所需进程缺失；`failed` 表示设备或采集流程不可用；中断标记为 `interrupted`。仅 `recorded` 返回 0，其余为非零。缺失数据在 CSV 中为空白；失败不会生成一份零值“正常结果”。

## 使用边界

1. CPU 的原生统计窗口可能重复或重叠，不一定从本次脚本开始计时，也没有与应用的 15 秒预热＋30 秒帧窗口精确对齐。不能直接把这些读数平均成该帧窗口的 CPU 均值，或当作相互独立样本。
2. 主进程和服务内存查询依次执行，并非同一瞬间的快照。脚本不自动相加、不按模式排名，也不将 RSS 相加称为整机实际占用。
3. dumpsys 查询本身有开销，因此正式延迟基线与资源诊断分开运行，不能只给某一组追加采样再比较延迟。
4. 模拟器数据不外推为物理手机；无人脸场景也不代表完整 MiniFASNet／EdgeFace 负载。
5. 原生文本格式在不同 Android 版本上可能不同。未识别格式或进程身份变化时记录错误／缺失，不猜列号或默认填零。设备端兼容性仍待实际执行后验收。

## 已执行验证

```powershell
python -W error::ResourceWarning -m unittest discover -s scripts/tests -v
```

17 组桌面测试全部通过：此前 9 组实验汇总测试，以及新增 8 组 PID／内存／CPU 解析和模拟 ADB 采集测试。包括服务名中的冒号、超过 100 的原生 CPU 读数、新建／移除状态、缺失值、进程身份不符、重复字段、不完整采集、设备断开及拒绝覆盖旧目录。合成文本和模拟 ADB 仅验证工具逻辑，不是设备性能数据。日志：`test-results/resources/desktop-checks-20261206.txt`。

另实际执行无设备反例：当前 `emulator-5554` 不存在，命令退出 1，`capture.json` 标记 failed，没有生成资源 CSV。收据在 `test-results/resources/no-device-20261206/`。未安装额外工具、没有改动 Android 应用代码，也没有将昨天的 19 项设备回归当作本轮重新执行结果。


## 2026-12-07 实测补记

首轮单、双进程各 60 秒实测取得 90 份内存快照并核对通过，cpuinfo 当时没有有效 CPU 数值。随后以[进程 CPU 时间差分](进程CPU差分采样.md)补验，另行采集两种模式各 60 秒、共 116 个有效进程区间，原始计数和时间重算核对通过。旧 CPU 缺失记录不覆盖，受控性能基线仍待完成。详见 [实测记录](资源采样实测-20261207.md)。
