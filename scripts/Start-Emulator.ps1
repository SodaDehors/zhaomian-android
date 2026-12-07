param(
    [string]$SdkRoot = 'D:\DevTools\AndroidSDK',
    [ValidateSet('emulated', 'webcam0', 'none')]
    [string]$FrontCamera = 'emulated',
    [switch]$NoWindow
)

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$emulator = Join-Path $SdkRoot 'emulator\emulator.exe'
$avdManager = Join-Path $SdkRoot 'cmdline-tools\latest\bin\avdmanager.bat'
$image = Join-Path $SdkRoot 'system-images\android-35\google_apis\x86_64\system.img'
foreach ($required in @($emulator, $avdManager, $image)) {
    if (-not (Test-Path -LiteralPath $required)) { throw "Required SDK file missing: $required" }
}
$savedEnvironment = @{}
foreach ($name in @('ANDROID_SDK_ROOT', 'ANDROID_USER_HOME', 'ANDROID_EMULATOR_HOME', 'ANDROID_AVD_HOME')) {
    $savedEnvironment[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
}
try {
    $env:ANDROID_SDK_ROOT = $SdkRoot
    $env:ANDROID_USER_HOME = Join-Path $projectRoot '.local-android'
    $env:ANDROID_EMULATOR_HOME = $env:ANDROID_USER_HOME
    $env:ANDROID_AVD_HOME = Join-Path $env:ANDROID_USER_HOME 'avd'
    New-Item -ItemType Directory -Force -Path $env:ANDROID_AVD_HOME | Out-Null
    $configPath = Join-Path $env:ANDROID_AVD_HOME 'Zhaomian_API35.avd\config.ini'
    if (-not (Test-Path -LiteralPath $configPath)) {
        'no' | & $avdManager create avd --name Zhaomian_API35 --package 'system-images;android-35;google_apis;x86_64' --device pixel_6
        if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $configPath)) {
            throw 'AVD creation failed.'
        }
    }
    $config = [IO.File]::ReadAllText($configPath)
    $config = $config.Replace('hw.camera.front=none', 'hw.camera.front=emulated').Replace('hw.keyboard=no', 'hw.keyboard=yes')
    [IO.File]::WriteAllText($configPath, $config, (New-Object Text.UTF8Encoding($false)))
    $emulatorArguments = @('-avd', 'Zhaomian_API35', '-no-snapshot', '-no-audio', '-no-metrics', '-gpu', 'software', '-accel', 'on', '-camera-front', $FrontCamera)
    if ($NoWindow) { $emulatorArguments += '-no-window' }
    & $emulator @emulatorArguments
    if ($LASTEXITCODE -ne 0) { throw 'Emulator startup failed. Share the final error lines for diagnosis.' }
} finally {
    foreach ($name in $savedEnvironment.Keys) {
        [Environment]::SetEnvironmentVariable($name, $savedEnvironment[$name], 'Process')
    }
}
