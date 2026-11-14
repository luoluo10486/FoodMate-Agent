$ErrorActionPreference = "Stop"

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "../..")).Path
$scriptPath = Join-Path $repoRoot "script/ops/eval-calibration-gate.ps1"
if (-not (Test-Path -LiteralPath $scriptPath -PathType Leaf)) {
    throw "Eval calibration gate script does not exist"
}

$scriptText = Get-Content -Raw -Encoding UTF8 -LiteralPath $scriptPath
foreach ($requiredText in @(
        "Import-Csv",
        "expected_result",
        "reviewed_result",
        "prompt_version",
        "rubric_version",
        "price_version",
        "calibration_status=attention",
        "Get-Percentile"
    )) {
    if ($scriptText -notmatch [regex]::Escape($requiredText)) {
        throw "Eval calibration gate is missing contract: $requiredText"
    }
}
if ($scriptText -match '(?i)(Invoke-WebRequest|Invoke-RestMethod|docker\s+exec|INSERT\s+INTO|UPDATE\s+|DELETE\s+FROM)') {
    throw "Eval calibration gate must remain offline and read-only"
}

$temp = New-TemporaryFile
try {
    @"
sample_id,eval_id,provider_code,model_name,prompt_version,rubric_version,route_version,price_version,expected_result,reviewed_result,reviewer,reviewed_at,latency_ms
s-001,e-001,cloud_primary,model-a,prompt-v1,rubric-v1,route-v1,price-v1,pass,pass,reviewer-a,2026-11-14T10:00:00Z,40
s-002,e-002,cloud_primary,model-a,prompt-v1,rubric-v1,route-v1,price-v1,pass,pass,reviewer-a,2026-11-14T10:01:00Z,50
s-003,e-003,cloud_primary,model-a,prompt-v1,rubric-v1,route-v1,price-v1,degrade,degrade,reviewer-a,2026-11-14T10:02:00Z,60
s-004,e-004,cloud_primary,model-a,prompt-v1,rubric-v1,route-v1,price-v1,failed,failed,reviewer-a,2026-11-14T10:03:00Z,70
s-005,e-005,cloud_primary,model-a,prompt-v1,rubric-v1,route-v1,price-v1,pass,degrade,reviewer-a,2026-11-14T10:04:00Z,80
"@ | Set-Content -LiteralPath $temp.FullName -Encoding UTF8

    $passed = & pwsh -NoProfile -File $scriptPath `
        -CalibrationFile $temp.FullName `
        -MinimumSamples 5 `
        -MaxDisagreementRate 0.2 `
        -MaxP95LatencyMs 100 2>&1 | Out-String
    if ($LASTEXITCODE -ne 0 -or $passed -notmatch "calibration_status=passed" -or
        $passed -notmatch "disagreement_count=1" -or $passed -notmatch "latency_p95_ms=78") {
        throw "valid calibration file did not pass: $passed"
    }

    $attention = & pwsh -NoProfile -File $scriptPath `
        -CalibrationFile $temp.FullName `
        -MinimumSamples 5 `
        -MaxDisagreementRate 0 2>&1 | Out-String
    if ($LASTEXITCODE -ne 2 -or $attention -notmatch "calibration_status=attention") {
        throw "disagreement threshold must return attention with exit code 2"
    }

    @"
sample_id,eval_id,provider_code,model_name,prompt_version,rubric_version,route_version,price_version,expected_result,reviewed_result,reviewer,reviewed_at,latency_ms
s-001,e-001,cloud_primary,model-a,prompt-v1,rubric-v1,route-v1,price-v1,pass,pass,reviewer-a,2026-11-14T10:00:00Z,40
s-001,e-002,cloud_primary,model-a,prompt-v1,rubric-v1,route-v1,price-v1,pass,pass,reviewer-a,2026-11-14T10:01:00Z,50
"@ | Set-Content -LiteralPath $temp.FullName -Encoding UTF8
    $duplicate = & pwsh -NoProfile -File $scriptPath -CalibrationFile $temp.FullName 2>&1 | Out-String
    if ($LASTEXITCODE -eq 0 -or $duplicate -notmatch "duplicate sample_id") {
        throw "duplicate sample_id must be rejected"
    }

    @"
sample_id,eval_id,provider_code,model_name,prompt_version,rubric_version,route_version,price_version,expected_result,reviewed_result,reviewer,reviewed_at,latency_ms,prompt_text
s-001,e-001,cloud_primary,model-a,prompt-v1,rubric-v1,route-v1,price-v1,pass,pass,reviewer-a,2026-11-14T10:00:00Z,40,redacted
"@ | Set-Content -LiteralPath $temp.FullName -Encoding UTF8
    $sensitive = & pwsh -NoProfile -File $scriptPath -CalibrationFile $temp.FullName 2>&1 | Out-String
    if ($LASTEXITCODE -eq 0 -or $sensitive -notmatch "sensitive content column") {
        throw "sensitive calibration columns must be rejected"
    }
}
finally {
    Remove-Item -LiteralPath $temp.FullName -Force -ErrorAction SilentlyContinue
}

Write-Output "eval_calibration_gate_contract=passed"
