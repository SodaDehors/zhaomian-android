# 进程 CPU 差分采样

`scripts/Capture-ProcessCpu.py` 为原有资源工具补充独立的进程 CPU 采样，解决本机 `dumpsys cpuinfo` 原生窗口滞后、无法获得有效条目的问题。原有 `Capture-Resources.py` 和 CSV 格式保持兼容，旧记录不被覆盖。

## 计算与身份校验

通过已安装 debug 应用的 `run-as`，只读取照面主进程、推理服务的 `/proc/PID/stat` 和 `cmdline`。使用设备 `getconf CLK_TCK` 的实际返回值换算 `utime`、`stime`，不将内核编译频率当作固定单位，不包含子进程时间。

每次查询读取 stat → cmdline → stat，校验准确进程名、PID 与两次启动时间，避免将不相关进程误认作目标。连续记录之间还检查 PID、启动时间与计数器单调性。首个记录仅建立基线；进程变化时重新建立基线；缺席、失败或异常时不会沿用旧值计算区间。

应用 UID 在本设备上不能读取 `/proc/uptime`，因此由 ADB shell 在查询前后各读取一次设备 uptime。两个时刻包住 proc 读取过程；用相邻记录的时间中点差计算区间估计值：

`CPU% = 100 × Δ(utime + stime) / CLK_TCK / Δuptime_midpoint`

100% 表示一个 CPU 持续占用，允许超过 100%，没有除以模拟器核心数。CSV 同时保留原始计数器、启动时间、前后设备时刻、时间间隔上下界和相应 CPU 估计范围。对于本设备 uptime 文本的 0.01 秒精度，额外放宽时间边界；无法识别精度或时间区间相交时记录失败，不输出有效百分比。

这些范围仅反映查询时间与 uptime 文本精度，不是统计置信区间，也不包括 CPU tick 记账误差。两进程读取先后发生，不自动相加。采样本身有开销，应使用独立诊断轮次；结果不与之前的帧延迟窗口或归档 PSS 混填。

字段依据：[Linux kernel proc 文档](https://www.kernel.org/doc/html/latest/filesystems/proc.html)、[Linux man-pages proc_pid_stat(5)](https://man7.org/linux/man-pages/man5/proc_pid_stat.5.html)。

## 使用

先在系统页选择模式，回到识别页重新开启实验推理，确认正在运行，再开始采样。采样期间不要切换页面、模式或摄像头。

```powershell
python scripts/Capture-ProcessCpu.py --serial emulator-5554 --mode REMOTE --workload no-face --notes '本次实际操作条件' --seconds 60 --interval 2 --output test-results/resources/新的目录
```

模式、工作负载和备注为操作员声明，脚本不自动证明 UI 当前状态。每次使用新目录，拒绝覆盖既有证据。无需安装新工具、root 设备或更改 Android 应用代码。

每轮分别保存两进程的状态与 CSV 行、成功读取的原始 JSON、错误文本；计时单位保存到 `clock-ticks.txt`。结束回执 `capture.json` 包含设备指纹、轮数、有效区间数、缺席数、错误数及状态。要求主进程有效，REMOTE 还要求服务有效；必要进程缺席或任何读取错误会使结果为 incomplete。只建立基线而没有有效区间也不会成功。

## 测试

`scripts/tests/test_process_cpu.py` 覆盖 stat 名称包含空格／括号、截断与非法数值、进程身份不符、读取时重启、计数器回退、不同 CLK_TCK、超过 100% 与真实零增量、时间区间异常、缺失服务及拒绝覆盖等情况。与已有分析、资源测试合计 21 项。

```powershell
python -W error::ResourceWarning -m unittest discover -s scripts/tests -v
```

桌面测试只证明逻辑；设备实测和原始文件对账另行记录，见 [资源实测](资源采样实测-20261207.md)。
