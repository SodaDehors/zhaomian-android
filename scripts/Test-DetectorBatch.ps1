param(
    [Parameter(Mandatory = $true)] [string]$Serial,
    [Parameter(Mandatory = $true)] [string]$OutputDirectory,
    [string]$Adb = 'D:\DevTools\AndroidSDK\platform-tools\adb.exe'
)

$ErrorActionPreference = 'Stop'
if (Test-Path -LiteralPath $OutputDirectory) { throw 'Use a new evidence directory.' }
$directory = (New-Item -ItemType Directory -Path $OutputDirectory).FullName
$output = & $Adb -s $Serial shell am instrument -w -e suite detector-batch com.zhaomian.oslab.test/com.zhaomian.oslab.ModelCheckInstrumentation
$exitCode = $LASTEXITCODE
$output | Set-Content -LiteralPath (Join-Path $directory 'instrumentation.txt') -Encoding utf8
$report = ($output -join "`n") | ConvertFrom-Json
if ($exitCode -ne 0 -or $report.suite -cne 'detector-batch-v1' -or $report.failed -ne 0) {
    throw "Detector batch failed: $($report.error)"
}
if ($report.missing_file -cne 'rejected' -or $report.same_length_corruption -cne 'rejected' -or @($report.runs).Count -ne 6) {
    throw 'Incomplete detector evidence.'
}
$rows = for ($i = 0; $i -lt 6; $i++) {
    $row = $report.runs[$i]
    $pair = 1 + [math]::Floor($i / 2)
    $expectedSide = @(640,320,320,640,640,320)[$i]
    $samples = @($row.durations_ns)
    if ($row.pair -ne $pair -or $row.input_side -ne $expectedSide -or
        $row.intra_threads -ne 2 -or $row.detections -ne 0 -or $samples.Count -ne 20 -or
        @($samples | Where-Object { $_ -isnot [long] -or $_ -le 0 }).Count -gt 0) {
        throw 'Detector benchmark settings or timing samples differ.'
    }
    $sorted = @($samples | Sort-Object)
    [pscustomobject]@{
        pair=$pair
        input_side=$expectedSide
        mean_ms=($samples | Measure-Object -Average).Average / 1e6
        p50_ms=$sorted[9] / 1e6
        p95_ms=$sorted[18] / 1e6
    }
}
$result = [ordered]@{ status='verified'; missing_file='rejected'; same_length_corruption='rejected'; runs=@($rows) }
$result | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath (Join-Path $directory 'summary.json') -Encoding utf8
$rows | Format-Table
