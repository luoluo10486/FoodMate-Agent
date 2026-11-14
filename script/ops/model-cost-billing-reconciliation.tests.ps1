$ErrorActionPreference = "Stop"

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "../..")).Path
$scriptPath = Join-Path $repoRoot "script/ops/model-cost-billing-reconciliation.ps1"
if (-not (Test-Path -LiteralPath $scriptPath -PathType Leaf)) {
    throw "model cost billing reconciliation script does not exist"
}

$scriptText = Get-Content -Raw -Encoding UTF8 -LiteralPath $scriptPath
foreach ($requiredText in @(
        "Import-Csv",
        "ValidateOnly",
        "model_usage_logs",
        "model_price_versions",
        "operation_audits",
        "status IN ('success', 'degraded')",
        "is_deleted = FALSE",
        "--tuples-only",
        "--set ON_ERROR_STOP=1"
    )) {
    if ($scriptText -notmatch [regex]::Escape($requiredText)) {
        throw "billing reconciliation script is missing contract: $requiredText"
    }
}

if ($scriptText -match '(?im)^\s*(INSERT|UPDATE|DELETE|TRUNCATE|DROP|ALTER|FLUSHDB)\b') {
    throw "billing reconciliation must remain read-only"
}

$temp = New-TemporaryFile
try {
    @"
provider_code,model_name,price_version,currency,billed_cost,period_start,period_end
cloud_primary,model-a,price-v1,cny,1.23,2026-11-01T00:00:00Z,2026-11-02T00:00:00Z
"@ | Set-Content -LiteralPath $temp.FullName -Encoding UTF8
    $validOutput = & pwsh -NoProfile -File $scriptPath `
        -BillingFile $temp.FullName `
        -From "2026-11-01T00:00:00Z" `
        -To "2026-11-02T00:00:00Z" `
        -ValidateOnly 2>&1 | Out-String
    if ($LASTEXITCODE -ne 0 -or $validOutput -notmatch "billing_csv_validation=passed") {
        throw "valid billing CSV did not pass validation: $validOutput"
    }

    @"
provider_code,model_name,price_version,currency,billed_cost,period_start,period_end
cloud_primary,model-a,price-v1,CNY,-1.00,2026-11-01T00:00:00Z,2026-11-02T00:00:00Z
"@ | Set-Content -LiteralPath $temp.FullName -Encoding UTF8
    $invalidOutput = & pwsh -NoProfile -File $scriptPath `
        -BillingFile $temp.FullName `
        -From "2026-11-01T00:00:00Z" `
        -To "2026-11-02T00:00:00Z" `
        -ValidateOnly 2>&1 | Out-String
    if ($LASTEXITCODE -eq 0 -or $invalidOutput -notmatch "billed_cost must not be negative") {
        throw "negative billing cost must be rejected"
    }
} finally {
    Remove-Item -LiteralPath $temp.FullName -Force -ErrorAction SilentlyContinue
}

Write-Output "model_cost_billing_reconciliation_contract=passed"
