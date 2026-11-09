[CmdletBinding()]
param(
    [ValidateSet("rag", "food-log", "meal-plan", "sql-agent")]
    [string]$Scenario = "rag",
    [switch]$ExecutePaid
)

$ErrorActionPreference = "Stop"
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "../..")).Path
$composeFile = Join-Path $repoRoot "docker/compose.yml"
$envFile = Join-Path $repoRoot ".env"
$composeArgs = @("--env-file", $envFile, "-f", $composeFile)

if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
    throw "Docker CLI is required"
}
if (-not (Test-Path -LiteralPath $composeFile -PathType Leaf)) {
    throw "Docker Compose file is missing: $composeFile"
}
if (-not (Test-Path -LiteralPath $envFile -PathType Leaf)) {
    throw "Project .env is missing; prepare local Docker configuration first"
}

if (-not $ExecutePaid) {
    Write-Output "paid_execution=skipped"
    Write-Output "提示：只有显式传入 -ExecutePaid 才会启用真实付费轮次门禁；此预检不会调用云服务"
    exit 0
}

# 以下变量只存在于当前进程，由 Compose 插值后传入容器；PowerShell 进程退出后即消失。
# 凭据由 Compose 从 .env 读取，绝不变成脚本参数或标准输出内容。
$env:FOODMATE_DOCKER_PAID_EXECUTION_ENABLED = "true"
$env:FOODMATE_DOCKER_PAID_MAX_SCENARIOS = "4"
$env:FOODMATE_DOCKER_PAID_MAX_TOTAL_COST_CNY = "5"
$env:FOODMATE_DOCKER_PAID_NO_RETRY = "true"
$env:FOODMATE_DOCKER_PAID_REQUIRE_CLOUD = "true"

try {
    & docker compose @composeArgs config --quiet
    if ($LASTEXITCODE -ne 0) {
        throw "Docker Compose configuration is invalid"
    }

    & docker compose @composeArgs up -d --force-recreate foodmate
    if ($LASTEXITCODE -ne 0) {
        throw "Java Runtime recreation failed"
    }

    $containerEnvironment = & docker inspect foodmate --format '{{range .Config.Env}}{{println .}}{{end}}' 2>&1
    if ($LASTEXITCODE -ne 0) { throw "无法读取 Java Runtime 付费门禁配置" }
    $values = @{}
    foreach ($line in ($containerEnvironment -split "`r?`n")) {
        if ($line -match '^([^=]+)=(.*)$') { $values[$Matches[1]] = $Matches[2] }
    }
    if ($values["FOODMATE_DOCKER_PAID_EXECUTION_ENABLED"] -ne "true" -or
        $values["FOODMATE_DOCKER_PAID_REQUIRE_CLOUD"] -ne "true" -or
        $values["FOODMATE_DOCKER_PAID_NO_RETRY"] -ne "true") {
        throw "Java Runtime paid execution gate verification failed"
    }
    Write-Output "paid_execution_preflight=passed"
    Write-Output ("paid_execution=true")
    Write-Output ("scenario={0}" -f $Scenario)
    Write-Output ("max_scenarios={0}" -f $values["FOODMATE_DOCKER_PAID_MAX_SCENARIOS"])
    Write-Output ("max_total_cost_cny={0}" -f $values["FOODMATE_DOCKER_PAID_MAX_TOTAL_COST_CNY"])
    Write-Output "no_retry=true"
    Write-Output "require_cloud=true"
}
finally {
    Remove-Item Env:FOODMATE_DOCKER_PAID_EXECUTION_ENABLED -ErrorAction SilentlyContinue
    Remove-Item Env:FOODMATE_DOCKER_PAID_MAX_SCENARIOS -ErrorAction SilentlyContinue
    Remove-Item Env:FOODMATE_DOCKER_PAID_MAX_TOTAL_COST_CNY -ErrorAction SilentlyContinue
    Remove-Item Env:FOODMATE_DOCKER_PAID_NO_RETRY -ErrorAction SilentlyContinue
    Remove-Item Env:FOODMATE_DOCKER_PAID_REQUIRE_CLOUD -ErrorAction SilentlyContinue
}
