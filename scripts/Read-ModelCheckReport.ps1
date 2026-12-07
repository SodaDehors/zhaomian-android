param(
    [Parameter(Mandatory = $true)]
    [string]$ReportPath
)

$ErrorActionPreference = 'Stop'
# am instrument's normal mode may print only our stream JSON, without a result-code line.
# Require the complete report and every expected check, rather than matching output text.
$report = Get-Content -LiteralPath $ReportPath -Raw -Encoding utf8 | ConvertFrom-Json
$expectedChecks = @(
    'Three packaged model hashes',
    'SCRFD session loads',
    'MiniFASNet finite probabilities and deterministic output',
    'EdgeFace 512D normalized and deterministic embedding',
    'Pipeline rejects missing, multiple and out-of-frame faces',
    'Policy rejects unbounded live threshold'
)
if ($report.suite -cin @('synthetic-model-checks-v2', 'synthetic-model-checks-v3', 'synthetic-model-checks-v4', 'synthetic-model-checks-v5', 'synthetic-model-checks-v6', 'synthetic-model-checks-v7', 'synthetic-model-checks-v8')) {
    $expectedChecks += 'Equivalent preview transforms stay stable'
} elseif ($report.suite -cne 'synthetic-model-checks-v1') {
    throw 'Unknown model check suite version.'
}
if ($report.suite -cin @('synthetic-model-checks-v3', 'synthetic-model-checks-v4', 'synthetic-model-checks-v5', 'synthetic-model-checks-v6', 'synthetic-model-checks-v7', 'synthetic-model-checks-v8')) {
    $expectedChecks += 'Identity matching rejects unknown ambiguous and incompatible templates'
    $expectedChecks += 'Isolated encrypted template registration duplicate checks deletion and tamper rejection'
}
if ($report.suite -cin @('synthetic-model-checks-v4', 'synthetic-model-checks-v5', 'synthetic-model-checks-v6', 'synthetic-model-checks-v7', 'synthetic-model-checks-v8')) {
    $expectedChecks += 'IPC protocol bounds payloads and preserves prepared pixels'
    $expectedChecks += 'Remote Binder uses distinct PID and matches local synthetic inference'
    $expectedChecks += 'Remote timeout ignores late callback and releases single permit'
    $expectedChecks += 'Remote process death and explicit reconnect recover inference'
}
if ($report.suite -cin @('synthetic-model-checks-v5', 'synthetic-model-checks-v6', 'synthetic-model-checks-v7', 'synthetic-model-checks-v8')) {
    $expectedChecks += 'Frame statistics exclude errors and compute nearest-rank percentiles'
    $expectedChecks += 'Frame window isolates sessions bounds memory and exports raw CSV'
}
if ($report.suite -cin @('synthetic-model-checks-v6', 'synthetic-model-checks-v7', 'synthetic-model-checks-v8')) {
    $expectedChecks += 'Orientation skips unused pixels and preserves caller ownership'
    $expectedChecks += 'Orientation maps rectangular frames and releases rotated copies on failure'
}
if ($report.suite -cin @('synthetic-model-checks-v7', 'synthetic-model-checks-v8')) {
    $expectedChecks += 'Experiment windows validate coverage and keep configuration boundaries'
    $expectedChecks += 'Experiment archive persists raw frames bounds history and preserves unreadable data'
}
if ($report.suite -ceq 'synthetic-model-checks-v8') {
    $expectedChecks += 'Experiment configuration rejects invalid values and stamps frame CSV'
    $expectedChecks += 'Archive reads legacy schema and preserves unknown configuration through migration'
    $expectedChecks += 'Remote service acknowledges thread configuration changes and matches local outputs'
}
if (
    $null -eq $report.failed -or $report.failed -is [string] -or
    $report.failed -is [bool] -or $report.failed -ne 0) {
    throw 'Missing or unsuccessful model check summary.'
}
$checks = @($report.checks)
if ($checks.Count -ne $expectedChecks.Count) { throw 'Incomplete model check report.' }
foreach ($name in $expectedChecks) {
    $matching = @($checks | Where-Object { $_.name -ceq $name })
    if ($matching.Count -ne 1 -or $matching[0].passed -isnot [bool] -or $matching[0].passed -ne $true) {
        throw "Missing, duplicate or failed check: $name"
    }
}
$report
