param(
    [Parameter(Mandatory = $true)] [string]$Serial,
    [ValidateRange(5, 60)] [int]$Seconds = 12,
    [switch]$FrameTimeline,
    [string]$Adb = 'D:\DevTools\AndroidSDK\platform-tools\adb.exe',
    [string]$OutputDirectory = (Join-Path (Split-Path -Parent $PSScriptRoot) 'test-results\perfetto')
)

$ErrorActionPreference = 'Stop'
if (-not (Test-Path -LiteralPath $Adb)) { throw "ADB not found: $Adb" }
function Invoke-TraceAdb {
    param([string[]]$Arguments, [string]$InputText)
    $savedPreference = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        if ($PSBoundParameters.ContainsKey('InputText')) {
            $InputText | & $Adb -s $Serial @Arguments
        } else {
            & $Adb -s $Serial @Arguments
        }
        $nativeExitCode = $LASTEXITCODE
    } finally { $ErrorActionPreference = $savedPreference }
    if ($nativeExitCode -ne 0) { throw "ADB failed (exit $nativeExitCode): $($Arguments -join ' ')" }
}

Invoke-TraceAdb -Arguments @('get-state') | Out-Null
$deviceSdk = ((Invoke-TraceAdb -Arguments @('shell', 'getprop', 'ro.build.version.sdk')) -join '').Trim()
if ([int]$deviceSdk -lt 29) { throw 'Text-config capture requires Android API 29 or newer.' }
if ($FrameTimeline -and [int]$deviceSdk -lt 31) { throw 'SurfaceFlinger FrameTimeline requires Android API 31 or newer.' }
$appPids = (Invoke-TraceAdb -Arguments @('shell', 'pidof', 'com.zhaomian.oslab')) -join ' '
if ([string]::IsNullOrWhiteSpace($appPids)) { throw 'Open the app and keep its camera analysis page visible before recording.' }
$directory = New-Item -ItemType Directory -Force -Path $OutputDirectory
$stamp = (Get-Date -Format 'yyyyMMdd-HHmmss') + '-' + ([guid]::NewGuid().ToString('N').Substring(0, 6))
$configPath = Join-Path $directory.FullName "$stamp.pbtxt"
$tracePath = Join-Path $directory.FullName "$stamp.perfetto-trace"
$remoteTrace = "/data/misc/perfetto-traces/zhaomian-$stamp.perfetto-trace"
$durationMs = $Seconds * 1000
$ftraceBufferKb = if ($FrameTimeline) { 32768 } else { 16384 }
$displayConfig = if ($FrameTimeline) {
    @'
buffers { size_kb: 8192 fill_policy: RING_BUFFER }
data_sources {
  config { name: "android.surfaceflinger.frametimeline" target_buffer: 1 }
}
'@
} else { '' }
$config = @"
buffers { size_kb: $ftraceBufferKb fill_policy: RING_BUFFER }
$displayConfig
duration_ms: $durationMs
flush_period_ms: 1000
data_sources {
  config {
    name: "linux.ftrace"
    ftrace_config {
      ftrace_events: "sched/sched_switch"
      ftrace_events: "sched/sched_waking"
      ftrace_events: "sched/sched_process_exit"
      ftrace_events: "sched/sched_process_free"
      ftrace_events: "task/task_newtask"
      ftrace_events: "task/task_rename"
      ftrace_events: "power/cpu_frequency"
      ftrace_events: "power/cpu_idle"
      ftrace_events: "binder/binder_transaction"
      ftrace_events: "binder/binder_transaction_received"
      atrace_categories: "gfx"
      atrace_categories: "view"
      atrace_categories: "camera"
      atrace_categories: "hal"
      atrace_categories: "binder_driver"
      atrace_apps: "com.zhaomian.oslab"
      atrace_apps: "com.zhaomian.oslab:inference"
      compact_sched { enabled: false }
    }
  }
}
data_sources {
  config {
    name: "linux.process_stats"
    process_stats_config { scan_all_processes_on_start: true proc_stats_poll_ms: 1000 }
  }
}
"@
[IO.File]::WriteAllText($configPath, $config, (New-Object Text.UTF8Encoding($false)))
Write-Output "Recording $Seconds seconds. Keep camera analysis in the foreground."
$startedUtc = [DateTime]::UtcNow.ToString('o')
# Stream ASCII pbtxt through a pipe; Perfetto's SELinux domain cannot read
# a shell-owned /data/local/tmp config, including an inherited file descriptor.
Invoke-TraceAdb -Arguments @('shell', 'perfetto', '--txt', '-c', '-', '-o', $remoteTrace) -InputText $config
Invoke-TraceAdb -Arguments @('pull', $remoteTrace, $tracePath)
if ((Get-Item -LiteralPath $tracePath).Length -lt 1024) { throw 'Trace is unexpectedly small. Inspect the device Perfetto output.' }
$receipt = [ordered]@{
    schema = 'zhaomian-perfetto-capture-v1'
    startedUtc = $startedUtc
    durationSeconds = $Seconds
    serial = $Serial
    sdk = $deviceSdk
    frameTimeline = [bool]$FrameTimeline
    model = ((Invoke-TraceAdb -Arguments @('shell', 'getprop', 'ro.product.model')) -join '').Trim()
    appPidsAtStart = $appPids.Trim()
    tracePath = $tracePath
    configPath = $configPath
    remoteTracePath = $remoteTrace
    bytes = (Get-Item -LiteralPath $tracePath).Length
    sha256 = (Get-FileHash -LiteralPath $tracePath -Algorithm SHA256).Hash.ToLowerInvariant()
    verification = 'Recorded only; inspect application markers and scheduling events before accepting.'
}
$receipt | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $directory.FullName "$stamp.json") -Encoding utf8
Write-Output "Saved trace: $tracePath"
Write-Output 'Open locally in Perfetto UI, or inspect with the project trace checker. No trace upload is performed by this script.'
