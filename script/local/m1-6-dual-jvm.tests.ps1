$ErrorActionPreference = "Stop"
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "../..")).Path
$scriptPath = Join-Path $repoRoot "script/local/m1-6-dual-jvm.ps1"
if (-not (Test-Path -LiteralPath $scriptPath -PathType Leaf)) {
    throw "M1-6 dual JVM entrypoint is missing"
}

$scriptText = Get-Content -Raw -LiteralPath $scriptPath
$tokens = $null
$errors = $null
[System.Management.Automation.Language.Parser]::ParseFile($scriptPath, [ref]$tokens, [ref]$errors) | Out-Null
if ($errors.Count -gt 0) {
    throw "M1-6 dual JVM script has PowerShell parse errors: $($errors | ForEach-Object Message -join '; ')"
}

foreach ($required in @(
        '[CmdletBinding()]',
        '[switch]$EnableAdmission',
        '[switch]$IncludeAgentRun',
        'function Wait-Readiness',
        'function Wait-PortFree',
        'function New-AgentRun',
        'function Wait-AgentRun',
        '--foodmate.runtime.admission.enabled=',
        '--foodmate.runtime.rocketmq.name-server=localhost:9876',
        'runtimeTransport = if ($IncludeAgentRun) { "rocketmq" } else { "disabled" }',
        'prompt = "1 + 1"',
        'AgentRun multi-instance probe did not complete on both JVMs',
        'session created on port',
        'dual JVM session read probe returned',
        'session is not readable after port',
        'agent_run_initial_statuses',
        'agent_run_terminal_statuses',
        'agent_run_status_after_restart'
    )) {
    if ($scriptText -notmatch [regex]::Escape($required)) {
        throw "M1-6 dual JVM script is missing contract: $required"
    }
}

if ($scriptText -notmatch 'IncludeAgentRun requires explicit EnableAdmission') {
    throw "AgentRun probe must require explicit admission opt-in"
}
if ($scriptText -match 'docker\s+(rm|system\s+prune|volume\s+rm|compose\s+down\s+-v)') {
    throw "Dual JVM probe must not destroy local Docker data"
}
if ($scriptText -match '(?i)FOODMATE_.*API_KEY\s*=\s*[^\r\n#]+') {
    throw "Dual JVM probe must not contain a credential value"
}
if ($scriptText -notmatch 'Stop-Process -Id \$instanceA\.Id -Force') {
    throw "Dual JVM probe must restart only the JVM process it started"
}

Write-Output "m1_6_dual_jvm_contract=passed"
