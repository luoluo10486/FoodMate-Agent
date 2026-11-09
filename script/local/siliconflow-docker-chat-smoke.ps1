[CmdletBinding()]
param(
    [ValidateSet("standard", "high", "eval")]
    [string]$Tier = "standard",
    [switch]$ExecuteRequest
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

& docker compose @composeArgs config --quiet
if ($LASTEXITCODE -ne 0) {
    throw "Docker Compose configuration is invalid"
}

function Get-JavaContainerEnvironment {
    $output = & docker inspect foodmate --format '{{range .Config.Env}}{{println .}}{{end}}' 2>&1
    if ($LASTEXITCODE -ne 0) {
        throw "无法读取 Java foodmate 容器环境"
    }
    $values = @{}
    foreach ($line in ($output -split "`r?`n")) {
        if ($line -match '^([^=]+)=(.*)$') {
            $values[$Matches[1]] = $Matches[2]
        }
    }
    return $values
}

function Get-JavaEnvironmentValue([hashtable]$Environment, [string]$Name) {
    if ($Environment.ContainsKey($Name)) {
        return [string]$Environment[$Name]
    }
    return ""
}

function Get-DotEnvValue([string]$Name) {
    $line = Get-Content -LiteralPath $envFile -Encoding UTF8 |
        Where-Object { $_ -match "^\s*$([regex]::Escape($Name))=(.*)$" } |
        Select-Object -First 1
    if ($null -eq $line) {
        return ""
    }
    return ([regex]::Match($line, "^\s*$([regex]::Escape($Name))=(.*)$")).Groups[1].Value.Trim().Trim('"', "'")
}

function Wait-JavaReady([int]$TimeoutSeconds = 90) {
    $appPort = Get-DotEnvValue "FOODMATE_APP_PORT"
    if ([string]::IsNullOrWhiteSpace($appPort)) {
        $appPort = "8080"
    }
    $uri = "http://localhost:$appPort/actuator/health/readiness"
    $deadline = (Get-Date).ToUniversalTime().AddSeconds($TimeoutSeconds)
    $lastError = "unknown readiness failure"
    do {
        try {
            $response = Invoke-WebRequest -UseBasicParsing -Uri $uri -TimeoutSec 10
            if ($response.StatusCode -eq 200) {
                return $uri
            }
            $lastError = "HTTP $($response.StatusCode)"
        }
        catch {
            $lastError = $_.Exception.Message
        }
        Start-Sleep -Seconds 2
    } while ((Get-Date).ToUniversalTime() -lt $deadline)
    throw "Java foodmate readiness 在 $TimeoutSeconds 秒内未恢复：$uri；$lastError"
}

$environment = Get-JavaContainerEnvironment
$readyUri = Wait-JavaReady
$provider = Get-JavaEnvironmentValue $environment "FOODMATE_MODEL_HTTP_PROVIDER_CODE"
if ([string]::IsNullOrWhiteSpace($provider)) {
    $provider = Get-JavaEnvironmentValue $environment "FOODMATE_MODEL_GOVERNANCE_DEFAULT_PROVIDER"
}
$baseUrl = Get-JavaEnvironmentValue $environment "FOODMATE_MODEL_PROVIDER_CLOUD_PRIMARY_BASE_URL"
$apiKey = Get-JavaEnvironmentValue $environment "FOODMATE_MODEL_PROVIDER_CLOUD_PRIMARY_API_KEY"
$tierName = "FOODMATE_DOCKER_MODEL_TIER_$($Tier.ToUpperInvariant())"
$tierAlias = Get-DotEnvValue $tierName
$model = Get-JavaEnvironmentValue $environment "FOODMATE_MODEL_GOVERNANCE_DEFAULT_MODEL"
if ($tierAlias -match '^cloud_primary:(.+)$') {
    $provider = "cloud_primary"
    $model = $Matches[1]
}

if ($provider -ne "cloud_primary" -or [string]::IsNullOrWhiteSpace($model)) {
    throw "Java Chat smoke 要求 $Tier 档路由到 cloud_primary 且配置模型"
}
if ([string]::IsNullOrWhiteSpace($baseUrl) -or [string]::IsNullOrWhiteSpace($apiKey)) {
    throw "Java Chat provider endpoint 或 API Key 未配置"
}

Write-Output "java_chat_smoke_preflight=passed"
Write-Output "java_readiness_uri=$readyUri"
Write-Output "chat_tier=$Tier"
Write-Output "chat_provider=$provider"
Write-Output "chat_model=$model"
Write-Output "java_container=foodmate"

if (-not $ExecuteRequest) {
    Write-Output "chat_request=skipped"
    exit 0
}

$payload = @{
    model = $model
    messages = @(@{ role = "user"; content = "请用中文返回一句简短的连通性测试结果。" })
    temperature = 0
    max_tokens = 32
    enable_thinking = $false
} | ConvertTo-Json -Depth 6 -Compress

$started = Get-Date
try {
    $response = Invoke-RestMethod -Method Post -Uri "$($baseUrl.TrimEnd('/'))/chat/completions" `
        -Headers @{ Authorization = "Bearer $apiKey" } `
        -ContentType "application/json" -Body $payload -TimeoutSec 60
}
catch {
    throw "Java Chat provider 请求失败：$($_.Exception.Message)"
}

$content = [string]$response.choices[0].message.content
if ([string]::IsNullOrWhiteSpace($content)) {
    throw "Java Chat provider 返回内容为空"
}
$latencyMs = [math]::Round(((Get-Date) - $started).TotalMilliseconds, 2)
Write-Output "total_tokens=$($response.usage.total_tokens)"
Write-Output "latency_ms=$latencyMs"
Write-Output "chat_smoke_status=passed"
