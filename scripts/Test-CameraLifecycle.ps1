param(
    [Parameter(Mandatory = $true)] [string]$Serial,
    [Parameter(Mandatory = $true)] [string]$OutputDirectory,
    [switch]$PermissionDialogs,
    [string]$Adb = 'D:\DevTools\AndroidSDK\platform-tools\adb.exe'
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
$package = 'com.zhaomian.oslab'
$permission = 'android.permission.CAMERA'
$viewPath = '/sdcard/zhaomian-lifecycle.xml'
if (Test-Path -LiteralPath $OutputDirectory) { throw 'Use a new evidence directory.' }
$directory = (New-Item -ItemType Directory -Path $OutputDirectory).FullName

function Invoke-Device {
    & $Adb -s $Serial @args
    if ($LASTEXITCODE -ne 0) { throw "ADB failed: $($args[0])" }
}

function Read-View {
    Invoke-Device shell uiautomator dump $viewPath | Out-Null
    [xml]((Invoke-Device shell cat $viewPath) -join '')
}

function Tap-Node($node, [string]$Label) {
    if (-not $node) { throw "Missing control: $Label" }
    $bounds = [regex]::Match($node.bounds, '\[(\d+),(\d+)\]\[(\d+),(\d+)\]')
    if (-not $bounds.Success) { throw "Missing control coordinates: $Label" }
    $x = ([int]$bounds.Groups[1].Value + [int]$bounds.Groups[3].Value) -shr 1
    $y = ([int]$bounds.Groups[2].Value + [int]$bounds.Groups[4].Value) -shr 1
    Invoke-Device shell input tap $x $y | Out-Null
}

function Tap-Label([string]$Label) {
    Tap-Node ((Read-View).SelectSingleNode("//node[@text='$Label']")) $Label
}

function Read-FrameCount([string]$AppPid) {
    $logs = Invoke-Device logcat -d "--pid=$AppPid" -s 'FaceAnalysis:I'
    @($logs | Select-String 'Inference completed #').Count
}

function Wait-ForFrame([string]$AppPid, [int]$Previous) {
    $deadline = (Get-Date).AddSeconds(20)
    do {
        $count = Read-FrameCount $AppPid
        if ($count -gt $Previous) { return $count }
        Start-Sleep -Milliseconds 500
    } while ((Get-Date) -lt $deadline)
    throw 'Camera did not complete a new frame.'
}

$result = [ordered]@{ status = 'failed'; serial = $Serial }
$revoked = $false
$originalFlags = @()
try {
    if ((Invoke-Device shell getprop ro.kernel.qemu).Trim() -ne '1') { throw 'Use a test emulator.' }
    $permissions = Invoke-Device shell dumpsys package $package
    $cameraLine = $permissions | Where-Object { $_ -match 'android.permission.CAMERA: granted=true' } | Select-Object -First 1
    if (-not $cameraLine) {
        throw 'Camera access must already be granted. This test restores that state.'
    }
    if ($cameraLine -match '\bUSER_SET\b') { $originalFlags += 'user-set' }
    if ($cameraLine -match '\bUSER_FIXED\b') { $originalFlags += 'user-fixed' }

    Invoke-Device shell pm revoke $package $permission | Out-Null
    $revoked = $true
    if ($PermissionDialogs) {
        Invoke-Device shell pm clear-permission-flags $package $permission user-set user-fixed | Out-Null
    }
    Invoke-Device shell am start -W -n "$package/.MainActivity" | Out-Null
    $view = Read-View
    $view.Save((Join-Path $directory 'permission-denied.xml'))
    if (-not $view.SelectSingleNode('//node[@text="等待摄像头授权"]')) { throw 'Missing denied-state message.' }
    $result.revoked_state = 'waiting_for_camera_permission'

    if ($PermissionDialogs) {
        for ($attempt = 1; $attempt -le 2; $attempt++) {
            Tap-Label '开启摄像头'
            $dialog = Read-View
            $dialog.Save((Join-Path $directory "permission-dialog-$attempt.xml"))
            $deny = $dialog.SelectSingleNode('//node[contains(@resource-id, ":id/permission_deny")]')
            Tap-Node $deny 'system permission deny'
            $denied = Read-View
            if (-not $denied.SelectSingleNode('//node[@text="等待摄像头授权"]')) { throw 'App did not return to its denied state.' }
        }
        Tap-Label '开启摄像头'
        $fixed = Read-View
        $fixed.Save((Join-Path $directory 'permission-permanently-denied.xml'))
        if ($fixed.SelectSingleNode('//node[contains(@resource-id, ":id/permission_deny")]') -or
            -not $fixed.SelectSingleNode('//node[@text="打开应用设置"]')) { throw 'App did not offer Settings after the permanent denial.' }
        $state = Invoke-Device shell dumpsys package $package
        if (-not ($state -match 'android.permission.CAMERA: granted=false.*\bUSER_FIXED\b')) {
            throw 'System did not record permanent denial.'
        }
        Tap-Label '打开应用设置'
        $settings = Read-View
        $settings.Save((Join-Path $directory 'permission-app-settings.xml'))
        if (-not $settings.SelectSingleNode('//node[@package="com.android.settings"]') -or
            -not $settings.SelectSingleNode('//node[@text="照面"]')) { throw 'App settings for 照面 did not open.' }
        $result.permission_dialogs_denied = 2
        $result.permanent_denial_settings_opened = $true
    }

    Invoke-Device shell pm grant $package $permission | Out-Null
    $revoked = $false
    if ($PermissionDialogs) {
        Invoke-Device shell input keyevent KEYCODE_BACK | Out-Null
    } else {
        Invoke-Device shell am force-stop $package | Out-Null
        Invoke-Device shell am start -W -n "$package/.MainActivity" | Out-Null
    }
    $appPid = (Invoke-Device shell pidof $package).Trim()
    $started = Wait-ForFrame $appPid 0
    $result.authorized_frame_observed = $started

    Invoke-Device shell input keyevent KEYCODE_HOME | Out-Null
    Start-Sleep -Seconds 2
    $foreground = Invoke-Device shell dumpsys activity activities
    if ($foreground -match "topResumedActivity.*$([regex]::Escape($package))") { throw 'App stayed foreground.' }
    $background = Read-FrameCount $appPid
    Start-Sleep -Seconds 4
    $backgroundEnd = Read-FrameCount $appPid
    if ($backgroundEnd -ne $background) { throw 'Analysis continued in the background.' }
    Invoke-Device shell am start -W -n "$package/.MainActivity" | Out-Null
    if ((Invoke-Device shell pidof $package).Trim() -ne $appPid) { throw 'Activity process changed.' }
    $resumed = Wait-ForFrame $appPid $backgroundEnd
    $result.background_frames = $backgroundEnd - $background
    $result.resumed_frame_observed = $resumed

    Tap-Label '暂停识别'
    $paused = Read-View
    $paused.Save((Join-Path $directory 'paused.xml'))
    if (-not $paused.SelectSingleNode('//node[@text="预览与检测已暂停"]')) { throw 'Missing paused-state message.' }
    $pauseCount = Read-FrameCount $appPid
    Tap-Label '恢复识别'
    $result.unpaused_frame_observed = Wait-ForFrame $appPid $pauseCount
    $result.status = 'verified'
} catch {
    $result.error = $_.Exception.Message
} finally {
    if ($revoked) { Invoke-Device shell pm grant $package $permission | Out-Null }
    if ($PermissionDialogs -and $cameraLine) {
        Invoke-Device shell pm clear-permission-flags $package $permission user-set user-fixed | Out-Null
        if ($originalFlags.Count -gt 0) {
            Invoke-Device shell pm set-permission-flags $package $permission @originalFlags | Out-Null
        }
    }
    $result | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $directory 'summary.json') -Encoding utf8
}
$result | ConvertTo-Json
if ($result.status -ne 'verified') { exit 1 }
