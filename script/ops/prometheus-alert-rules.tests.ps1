$ErrorActionPreference = "Stop"

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "../..")).Path
$rulesPath = Join-Path $repoRoot "docker/prometheus/foodmate-agent-runtime-alerts.yml"

if (-not (Test-Path -LiteralPath $rulesPath -PathType Leaf)) {
    throw "Prometheus alert rules file does not exist"
}

$rules = Get-Content -Raw -Encoding UTF8 -LiteralPath $rulesPath

foreach ($alert in @(
        "FoodMateAgentEvalFailureRateHigh",
        "FoodMateAgentEvalDegradeRateHigh",
        "FoodMateAgentEvalLatencyP95High",
        "FoodMateAgentPendingQueueDepthHigh",
        "FoodMateAgentOperationFailureRateHigh"
    )) {
    if ($rules -notmatch ("(?m)^\s+- alert:\s+" + [regex]::Escape($alert) + "\s*$")) {
        throw "Prometheus alert rule is missing: $alert"
    }
}

foreach ($metric in @(
        "foodmate_agent_eval_outcomes_total",
        "foodmate_agent_eval_latency_seconds",
        "foodmate_agent_queue_depth",
        "foodmate_agent_operations_total"
    )) {
    if ($rules -notmatch [regex]::Escape($metric)) {
        throw "Prometheus alert rule is missing metric contract: $metric"
    }
}

foreach ($requiredText in @(
        "interval: 30s",
        "for: 10m",
        "for: 15m",
        "severity: warning",
        "service: foodmate",
        "signal: quality",
        "signal: latency",
        "signal: capacity",
        "signal: reliability",
        "clamp_min",
        "> 0.05",
        "> 0.20",
        "> 2",
        "> 100",
        'quantile="0.95"',
        'result="pending"'
    )) {
    if ($rules -notmatch [regex]::Escape($requiredText)) {
        throw "Prometheus alert rule is missing bounded contract: $requiredText"
    }
}

if ($rules -match "run_id|user_id|session_id|model_call_id|exception_message|prompt") {
    throw "Prometheus alert rules must not contain dynamic business or sensitive labels"
}

$promtool = Get-Command promtool -ErrorAction SilentlyContinue
if ($null -ne $promtool) {
    & $promtool.Source check rules $rulesPath
    if ($LASTEXITCODE -ne 0) {
        throw "promtool rejected the Prometheus alert rules"
    }
    Write-Output "promtool=passed"
} else {
    Write-Output "promtool=unavailable_static_contract_only"
}

Write-Output "prometheus_alert_rules_contract=passed"
