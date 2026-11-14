[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$BillingFile,

    [Parameter(Mandatory = $true)]
    [datetimeoffset]$From,

    [Parameter(Mandatory = $true)]
    [datetimeoffset]$To,

    [ValidateRange(0, 1000000)]
    [decimal]$Tolerance = [decimal]0.01,

    [ValidatePattern('^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$')]
    [string]$DockerContainer = "foodmate-postgres",

    [ValidatePattern('^[A-Za-z0-9_]+$')]
    [string]$DatabaseName = "FoodMate",

    [switch]$ValidateOnly
)

$ErrorActionPreference = "Stop"

$requiredColumns = @(
    "provider_code",
    "model_name",
    "price_version",
    "currency",
    "billed_cost",
    "period_start",
    "period_end"
)

function Normalize-Token([string]$value, [string]$label) {
    $normalized = if ($null -eq $value) { "" } else { $value.Trim() }
    if ([string]::IsNullOrWhiteSpace($normalized) -or $normalized -match '[|\r\n]') {
        throw "$label must not be blank or contain pipe/newline"
    }
    return $normalized
}

function Parse-DecimalInvariant([string]$value, [string]$label) {
    $parsed = [decimal]0
    if (-not [decimal]::TryParse(
            $value,
            [Globalization.NumberStyles]::Number,
            [Globalization.CultureInfo]::InvariantCulture,
            [ref]$parsed)) {
        throw "$label must be an invariant decimal"
    }
    return $parsed
}

function Parse-DateTimeOffset([string]$value, [string]$label) {
    try {
        return [datetimeoffset]::Parse(
            $value,
            [Globalization.CultureInfo]::InvariantCulture,
            [Globalization.DateTimeStyles]::RoundtripKind)
    } catch {
        throw "$label must be an ISO-8601 timestamp"
    }
}

function Get-ReconciliationKey(
    [string]$providerCode,
    [string]$modelName,
    [string]$priceVersion,
    [string]$currency) {
    return "$providerCode|$modelName|$priceVersion|$currency"
}

function Assert-LocalDatabase([string]$name) {
    if ($name -match '(?i)(^|_)(prod|production|stage|staging)($|_)') {
        throw "Refusing to query a production-like database name: $name"
    }
}

function Read-BillingRows {
    if (-not (Test-Path -LiteralPath $BillingFile -PathType Leaf)) {
        throw "BillingFile does not exist"
    }

    $rows = @(Import-Csv -LiteralPath $BillingFile)
    if ($rows.Count -eq 0) {
        throw "BillingFile must contain at least one CSV row"
    }

    $columns = @($rows[0].PSObject.Properties.Name)
    foreach ($column in $requiredColumns) {
        if ($column -notin $columns) {
            throw "BillingFile is missing required column: $column"
        }
    }

    $fromUtc = $From.ToUniversalTime()
    $toUtc = $To.ToUniversalTime()
    if ($fromUtc -ge $toUtc) {
        throw "From must be earlier than To"
    }

    $seen = @{}
    $normalizedRows = [System.Collections.Generic.List[object]]::new()
    foreach ($row in $rows) {
        $provider = Normalize-Token $row.provider_code "provider_code"
        $model = Normalize-Token $row.model_name "model_name"
        $price = Normalize-Token $row.price_version "price_version"
        $currency = (Normalize-Token $row.currency "currency").ToUpperInvariant()
        if ($currency -notmatch '^[A-Z]{3,8}$') {
            throw "currency must contain 3-8 ASCII letters"
        }
        $cost = Parse-DecimalInvariant $row.billed_cost "billed_cost"
        if ($cost -lt 0) {
            throw "billed_cost must not be negative"
        }
        $periodStart = Parse-DateTimeOffset $row.period_start "period_start"
        $periodEnd = Parse-DateTimeOffset $row.period_end "period_end"
        if ($periodStart -ge $periodEnd -or $periodStart -lt $fromUtc -or $periodEnd -gt $toUtc) {
            throw "billing period must be inside the requested reconciliation window"
        }

        $key = Get-ReconciliationKey $provider $model $price $currency
        if ($seen.ContainsKey($key)) {
            throw "BillingFile contains duplicate reconciliation key"
        }
        $seen[$key] = $true
        $normalizedRows.Add([pscustomobject]@{
                ProviderCode = $provider
                ModelName = $model
                PriceVersion = $price
                Currency = $currency
                BilledCost = $cost
                PeriodStart = $periodStart
                PeriodEnd = $periodEnd
                Key = $key
            })
    }
    return $normalizedRows
}

$billingRows = @(Read-BillingRows)
Write-Output "billing_csv_rows=$($billingRows.Count)"

if ($ValidateOnly) {
    Write-Output "billing_csv_validation=passed"
    exit 0
}

Assert-LocalDatabase $DatabaseName
if ($null -eq (Get-Command docker -ErrorAction SilentlyContinue)) {
    throw "docker was not found on PATH"
}

$fromSql = $From.ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ss.fffffffZ", [Globalization.CultureInfo]::InvariantCulture)
$toSql = $To.ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ss.fffffffZ", [Globalization.CultureInfo]::InvariantCulture)
$sql = @"
SELECT u.provider_code,
       u.model_name,
       COALESCE(u.price_version, ''),
       COALESCE(u.usage_json->>'currency', ''),
       COALESCE(SUM(u.cost_amount), 0),
       COUNT(*),
       COUNT(*) FILTER (WHERE u.cost_amount IS NULL),
       COALESCE(p.status, 'missing'),
       CASE
           WHEN p.price_version_id IS NOT NULL
            AND EXISTS (
                SELECT 1
                FROM operation_audits approval
                WHERE approval.target_type = 'model_price_version'
                  AND approval.target_id = p.provider_code || ':' || p.model_name || ':' || p.price_version
                  AND approval.action = 'model.price.create'
                  AND approval.result = 'success'
                  AND approval.is_deleted = FALSE
            ) THEN 'present'
           ELSE 'missing'
       END
FROM model_usage_logs u
LEFT JOIN model_price_versions p
  ON p.provider_code = u.provider_code
 AND p.model_name = u.model_name
 AND p.price_version = u.price_version
 AND p.is_deleted = FALSE
WHERE u.is_deleted = FALSE
  AND u.status IN ('success', 'degraded')
  AND u.created_at >= '$fromSql'::timestamptz
  AND u.created_at < '$toSql'::timestamptz
GROUP BY u.provider_code,
         u.model_name,
         u.price_version,
         u.usage_json->>'currency',
         p.price_version_id,
         p.status,
         p.provider_code,
         p.model_name,
         p.price_version
ORDER BY u.provider_code, u.model_name, u.price_version;
"@

$queryOutput = & docker exec $DockerContainer psql `
    --no-psqlrc `
    --tuples-only `
    --no-align `
    --field-separator "|" `
    --set ON_ERROR_STOP=1 `
    --username postgres `
    --dbname $DatabaseName `
    --command $sql 2>&1 | Out-String
if ($LASTEXITCODE -ne 0) {
    throw "read-only billing reconciliation query failed"
}

$usageRows = @{}
foreach ($line in ($queryOutput -split "`r?`n" | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })) {
    $parts = $line -split '\|', 9
    if ($parts.Count -ne 9) {
        throw "billing reconciliation query returned an invalid row shape"
    }
    $provider = Normalize-Token $parts[0] "usage provider_code"
    $model = Normalize-Token $parts[1] "usage model_name"
    $price = Normalize-Token $parts[2] "usage price_version"
    $currency = if ([string]::IsNullOrWhiteSpace($parts[3])) { "" } else { $parts[3].Trim().ToUpperInvariant() }
    $key = Get-ReconciliationKey $provider $model $price $currency
    $usageRows[$key] = [pscustomobject]@{
        ProviderCode = $provider
        ModelName = $model
        PriceVersion = $price
        Currency = $currency
        UsageCost = Parse-DecimalInvariant $parts[4] "usage cost"
        Calls = [long]$parts[5]
        MissingCost = [long]$parts[6]
        PriceStatus = $parts[7]
        ApprovalEvidence = $parts[8]
        Key = $key
    }
}

$matched = 0
$mismatches = 0
$reportedUsageKeys = @{}
foreach ($billing in $billingRows) {
    $reportedUsageKeys[$billing.Key] = $true
    $usage = $usageRows[$billing.Key]
    $status = "matched"
    $difference = [decimal]0
    if ($null -eq $usage) {
        $sameIdentity = @($usageRows.Values | Where-Object {
                $_.ProviderCode -eq $billing.ProviderCode -and
                $_.ModelName -eq $billing.ModelName -and
                $_.PriceVersion -eq $billing.PriceVersion
            })
        $status = if ($sameIdentity.Count -gt 0) { "currency_mismatch" } else { "missing_usage" }
    } elseif ($usage.MissingCost -gt 0) {
        $status = "missing_usage_cost"
    } elseif ($usage.ApprovalEvidence -ne "present") {
        $status = "price_approval_evidence_missing"
    } else {
        $difference = $billing.BilledCost - $usage.UsageCost
        if ([math]::Abs([double]$difference) -gt [double]$Tolerance) {
            $status = "cost_difference"
        }
    }

    if ($status -eq "matched") {
        $matched++
    } else {
        $mismatches++
    }
    Write-Output ("row provider={0} model={1} price_version={2} status={3} difference={4}" -f `
        $billing.ProviderCode,
        $billing.ModelName,
        $billing.PriceVersion,
        $status,
        $difference.ToString("0.######", [Globalization.CultureInfo]::InvariantCulture))
}

$unbilledUsage = @($usageRows.Values | Where-Object { -not $reportedUsageKeys.ContainsKey($_.Key) })
foreach ($usage in $unbilledUsage) {
    $mismatches++
    Write-Output ("usage_without_billing provider={0} model={1} price_version={2} calls={3}" -f `
        $usage.ProviderCode, $usage.ModelName, $usage.PriceVersion, $usage.Calls)
}

Write-Output "usage_groups=$($usageRows.Count)"
Write-Output "matched_rows=$matched"
Write-Output "mismatch_rows=$mismatches"
Write-Output "unbilled_usage_groups=$($unbilledUsage.Count)"
if ($mismatches -gt 0) {
    Write-Output "billing_reconciliation_status=attention"
    exit 2
}
Write-Output "billing_reconciliation_status=passed"
