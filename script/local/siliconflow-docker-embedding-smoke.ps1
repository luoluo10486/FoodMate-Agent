[CmdletBinding()]
param(
    [ValidateSet("bge-m3", "qwen3-embedding-0.6b")]
    [string]$EmbeddingProfile = "bge-m3",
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

$profiles = @{
    "bge-m3" = "BAAI/bge-m3"
    "qwen3-embedding-0.6b" = "Qwen/Qwen3-Embedding-0.6B"
}
$expectedModel = $profiles[$EmbeddingProfile]
$environment = Get-JavaContainerEnvironment
$readyUri = Wait-JavaReady
$mode = Get-JavaEnvironmentValue $environment "FOODMATE_RAG_MODE"
$provider = Get-JavaEnvironmentValue $environment "FOODMATE_RAG_EMBEDDING_PROVIDER"
$configuredProfile = Get-JavaEnvironmentValue $environment "FOODMATE_RAG_EMBEDDING_PROFILE"
$model = Get-JavaEnvironmentValue $environment "FOODMATE_RAG_EMBEDDING_MODEL"
$baseUrl = Get-JavaEnvironmentValue $environment "FOODMATE_RAG_EMBEDDING_BASE_URL"
$apiKey = Get-JavaEnvironmentValue $environment "FOODMATE_RAG_EMBEDDING_API_KEY"

if ($mode -ne "local" -or $provider -ne "openai-compatible") {
    throw "Java RAG 必须处于 local + openai-compatible，当前为 $mode + $provider"
}
if ($model -ne $expectedModel) {
    throw "Java RAG profile/model 不匹配：请求=$EmbeddingProfile，期望=$expectedModel，实际=$model"
}
if (-not [string]::IsNullOrWhiteSpace($configuredProfile) -and $configuredProfile -ne $EmbeddingProfile) {
    throw "Java RAG profile 不匹配：请求=$EmbeddingProfile，实际=$configuredProfile"
}
if ([string]::IsNullOrWhiteSpace($baseUrl) -or [string]::IsNullOrWhiteSpace($apiKey)) {
    throw "Java RAG Embedding endpoint 或 API Key 未配置"
}

Write-Output "java_embedding_smoke_preflight=passed"
Write-Output "java_readiness_uri=$readyUri"
Write-Output "embedding_profile=$EmbeddingProfile"
Write-Output "embedding_model=$model"
Write-Output "java_container=foodmate"

if (-not $ExecuteRequest) {
    Write-Output "embedding_request=skipped"
    exit 0
}

$payload = @{
    model = $model
    input = @("FoodMate Java embedding smoke")
    encoding_format = "float"
} | ConvertTo-Json -Depth 6 -Compress

$started = Get-Date
try {
    $response = Invoke-RestMethod -Method Post -Uri "$($baseUrl.TrimEnd('/'))/embeddings" `
        -Headers @{ Authorization = "Bearer $apiKey" } `
        -ContentType "application/json" -Body $payload -TimeoutSec 60
}
catch {
    throw "Java Embedding provider 请求失败：$($_.Exception.Message)"
}

$vector = @($response.data[0].embedding)
if ($vector.Count -eq 0 -or ($vector | Where-Object { $_ -isnot [ValueType] }).Count -gt 0) {
    throw "Java Embedding provider 返回向量无效"
}
$latencyMs = [math]::Round(((Get-Date) - $started).TotalMilliseconds, 2)
Write-Output "embedding_dimension=$($vector.Count)"
Write-Output "prompt_tokens=$($response.usage.prompt_tokens)"
Write-Output "latency_ms=$latencyMs"
Write-Output "embedding_smoke_status=passed"
