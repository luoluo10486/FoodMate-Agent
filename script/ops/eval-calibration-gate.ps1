[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$CalibrationFile,

    [ValidateRange(1, 1000000)]
    [int]$MinimumSamples = 1,

    [ValidateRange(0, 1)]
    [decimal]$MaxDisagreementRate = [decimal]0.10,

    [ValidateRange(0, 604800000)]
    [long]$MaxP95LatencyMs = 0
)

$ErrorActionPreference = "Stop"

$requiredColumns = @(
    "sample_id",
    "eval_id",
    "provider_code",
    "model_name",
    "prompt_version",
    "rubric_version",
    "route_version",
    "price_version",
    "expected_result",
    "reviewed_result",
    "reviewer",
    "reviewed_at",
    "latency_ms"
)
$allowedResults = @("pass", "degrade", "failed")
$sensitiveColumnPattern = "(?i)(prompt|response|answer|content|comment|secret|token|api[_-]?key|password|authorization)"

function Normalize-Token([string]$Value, [string]$Label) {
    $normalized = if ($null -eq $Value) { "" } else { $Value.Trim() }
    if ([string]::IsNullOrWhiteSpace($normalized) -or
        $normalized -match '[\r\n|]' -or
        $normalized.Length -gt 256) {
        throw "$Label must be non-blank, single-line, and no longer than 256 characters"
    }
    return $normalized
}

function Parse-DateTimeOffset([string]$Value, [string]$Label) {
    try {
        return [datetimeoffset]::Parse(
            $Value,
            [Globalization.CultureInfo]::InvariantCulture,
            [Globalization.DateTimeStyles]::RoundtripKind)
    } catch {
        throw "$Label must be an ISO-8601 timestamp"
    }
}

function Parse-NonNegativeLong([string]$Value, [string]$Label) {
    $parsed = [long]0
    if (-not [long]::TryParse(
            $Value,
            [Globalization.NumberStyles]::Integer,
            [Globalization.CultureInfo]::InvariantCulture,
            [ref]$parsed) -or $parsed -lt 0) {
        throw "$Label must be a non-negative integer"
    }
    return $parsed
}

function Get-Percentile([object[]]$Values, [double]$Percent) {
    $sorted = @($Values | ForEach-Object { [double]$_ } | Sort-Object)
    if ($sorted.Count -eq 0) { return [double]0 }
    $rank = ($Percent / 100) * ($sorted.Count - 1)
    $lower = [math]::Floor($rank)
    $upper = [math]::Ceiling($rank)
    if ($lower -eq $upper) { return $sorted[$lower] }
    return $sorted[$lower] + ($rank - $lower) * ($sorted[$upper] - $sorted[$lower])
}

function Read-CalibrationRows {
    if (-not (Test-Path -LiteralPath $CalibrationFile -PathType Leaf)) {
        throw "CalibrationFile does not exist"
    }

    $rows = @(Import-Csv -LiteralPath $CalibrationFile -Encoding UTF8)
    if ($rows.Count -eq 0) {
        throw "CalibrationFile must contain at least one CSV row"
    }

    $columns = @($rows[0].PSObject.Properties.Name)
    foreach ($column in $requiredColumns) {
        if ($column -notin $columns) {
            throw "CalibrationFile is missing required column: $column"
        }
    }
    foreach ($column in $columns) {
        if ($column -notin $requiredColumns -and $column -match $sensitiveColumnPattern) {
            throw "CalibrationFile contains a sensitive content column: $column"
        }
    }

    $seenSampleIds = @{}
    $normalizedRows = [System.Collections.Generic.List[object]]::new()
    $fixedVersionKey = $null
    foreach ($row in $rows) {
        $sampleId = Normalize-Token $row.sample_id "sample_id"
        if ($seenSampleIds.ContainsKey($sampleId)) {
            throw "CalibrationFile contains duplicate sample_id"
        }
        $seenSampleIds[$sampleId] = $true

        $evalId = Normalize-Token $row.eval_id "eval_id"
        $provider = Normalize-Token $row.provider_code "provider_code"
        $model = Normalize-Token $row.model_name "model_name"
        $promptVersion = Normalize-Token $row.prompt_version "prompt_version"
        $rubricVersion = Normalize-Token $row.rubric_version "rubric_version"
        $routeVersion = Normalize-Token $row.route_version "route_version"
        $priceVersion = Normalize-Token $row.price_version "price_version"
        $reviewer = Normalize-Token $row.reviewer "reviewer"
        $reviewedAt = Parse-DateTimeOffset $row.reviewed_at "reviewed_at"
        $latencyMs = Parse-NonNegativeLong $row.latency_ms "latency_ms"

        $expectedResult = (Normalize-Token $row.expected_result "expected_result").ToLowerInvariant()
        $reviewedResult = (Normalize-Token $row.reviewed_result "reviewed_result").ToLowerInvariant()
        if ($expectedResult -notin $allowedResults -or $reviewedResult -notin $allowedResults) {
            throw "expected_result and reviewed_result must be pass, degrade, or failed"
        }

        $currentVersionKey = @(
            $provider,
            $model,
            $promptVersion,
            $rubricVersion,
            $routeVersion,
            $priceVersion
        ) -join "|"
        if ($null -eq $fixedVersionKey) {
            $fixedVersionKey = $currentVersionKey
        } elseif ($fixedVersionKey -ne $currentVersionKey) {
            throw "CalibrationFile must contain one fixed provider/model/prompt/rubric/route/price version"
        }

        $normalizedRows.Add([pscustomobject]@{
                SampleId = $sampleId
                EvalId = $evalId
                ExpectedResult = $expectedResult
                ReviewedResult = $reviewedResult
                ReviewedAt = $reviewedAt
                LatencyMs = $latencyMs
            })
    }

    return [pscustomobject]@{
        Rows = @($normalizedRows)
        FixedVersionKey = $fixedVersionKey
    }
}

$calibration = Read-CalibrationRows
$rows = @($calibration.Rows)
$disagreementCount = @($rows | Where-Object { $_.ExpectedResult -ne $_.ReviewedResult }).Count
$disagreementRate = [decimal]$disagreementCount / [decimal]$rows.Count
$p95LatencyMs = Get-Percentile @($rows | ForEach-Object LatencyMs) 95
$reviewedCounts = @{}
$automatedCounts = @{}
foreach ($result in $allowedResults) {
    $reviewedCounts[$result] = @($rows | Where-Object ReviewedResult -eq $result).Count
    $automatedCounts[$result] = @($rows | Where-Object ExpectedResult -eq $result).Count
}

Write-Output "calibration_samples=$($rows.Count)"
Write-Output "calibration_version_key=$($calibration.FixedVersionKey)"
Write-Output "disagreement_count=$disagreementCount"
Write-Output ("disagreement_rate={0}" -f $disagreementRate.ToString("0.######", [Globalization.CultureInfo]::InvariantCulture))
Write-Output ("latency_p95_ms={0}" -f $p95LatencyMs.ToString("0.###", [Globalization.CultureInfo]::InvariantCulture))
foreach ($result in $allowedResults) {
    Write-Output "automated_${result}_count=$($automatedCounts[$result])"
    Write-Output "reviewed_${result}_count=$($reviewedCounts[$result])"
}

$failures = [System.Collections.Generic.List[string]]::new()
if ($rows.Count -lt $MinimumSamples) {
    $failures.Add("calibration sample count is below MinimumSamples")
}
if ($disagreementRate -gt $MaxDisagreementRate) {
    $failures.Add("calibration disagreement rate exceeds MaxDisagreementRate")
}
if ($MaxP95LatencyMs -gt 0 -and $p95LatencyMs -gt $MaxP95LatencyMs) {
    $failures.Add("calibration p95 latency exceeds MaxP95LatencyMs")
}

if ($failures.Count -gt 0) {
    foreach ($failure in $failures) { Write-Output "calibration_failure=$failure" }
    Write-Output "calibration_status=attention"
    exit 2
}

Write-Output "calibration_status=passed"
exit 0
