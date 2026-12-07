param(
    [Parameter(Mandatory = $true)]
    [string]$Serial,
    [string]$Adb = 'D:\DevTools\AndroidSDK\platform-tools\adb.exe',
    [switch]$Offline
)

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
if (-not (Test-Path -LiteralPath $Adb)) { throw "ADB not found: $Adb" }
Push-Location -LiteralPath $projectRoot
try {
    $buildArguments = @('assembleDebug', 'assembleDebugAndroidTest')
    if ($Offline) { $buildArguments += '--offline' }
    # Windows PowerShell 5 can turn redirected native stderr (including SDK
    # warnings) into terminating errors under Stop. Judge Gradle by its exit code.
    $savedNativeErrorPreference = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        & .\gradlew.bat @buildArguments
        $buildExitCode = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $savedNativeErrorPreference
    }
    if ($buildExitCode -ne 0) {
        if ($Offline) { throw 'Test APK compilation failed in offline mode. Retry without -Offline if dependencies are missing.' }
        throw 'Test APK compilation failed. Check Gradle output above; dependencies may require network access.'
    }
    & $Adb -s $Serial get-state
    if ($LASTEXITCODE -ne 0) { throw 'Selected device is unavailable or not authorized.' }
    & $Adb -s $Serial install -r .\app\build\outputs\apk\debug\app-debug.apk
    if ($LASTEXITCODE -ne 0) { throw 'Application install failed.' }
    & $Adb -s $Serial install -r -t .\app\build\outputs\apk\androidTest\debug\app-debug-androidTest.apk
    if ($LASTEXITCODE -ne 0) { throw 'Test APK install failed.' }
    $result = & $Adb -s $Serial shell am instrument -w com.zhaomian.oslab.test/com.zhaomian.oslab.ModelCheckInstrumentation 2>&1
    $adbExitCode = $LASTEXITCODE
    $resultText = $result -join [Environment]::NewLine
    $resultDirectory = Join-Path $projectRoot 'test-results'
    New-Item -ItemType Directory -Force -Path $resultDirectory | Out-Null
    $resultFile = Join-Path $resultDirectory ('model-checks-' + (Get-Date -Format 'yyyyMMdd-HHmmss') + '.txt')
    $resultText | Set-Content -LiteralPath $resultFile -Encoding utf8
    Write-Output $resultText
    Write-Output "Saved report: $resultFile"
    if ($adbExitCode -ne 0) { throw "ADB instrumentation command failed (exit $adbExitCode). Inspect the saved report." }
    $validatedReport = & (Join-Path $PSScriptRoot 'Read-ModelCheckReport.ps1') -ReportPath $resultFile
    Write-Output ("Model checks passed: {0}/{0} on {1} (API {2})." -f @($validatedReport.checks).Count, $validatedReport.device, $validatedReport.sdk)
} finally {
    Pop-Location
}
