$ErrorActionPreference = "Stop"

$target = Join-Path $PSScriptRoot "secret-rotation-check.ps1"
$names = @(
    "RUNTIME_SERVICE_JWT_ENABLED",
    "RUNTIME_JAVA_PRIVATE_KEY",
    "RUNTIME_JAVA_PUBLIC_KEY",
    "RUNTIME_JAVA_PUBLIC_KEYS",
    "RUNTIME_LEGACY_PUBLIC_KEY",
    "RUNTIME_LEGACY_PUBLIC_KEYS",
    "RUNTIME_JAVA_KID",
    "RUNTIME_LEGACY_KID",
    "FOODMATE_RAG_MODE",
    "FOODMATE_RAG_EMBEDDING_PROVIDER",
    "FOODMATE_RAG_EMBEDDING_BASE_URL",
    "FOODMATE_RAG_EMBEDDING_API_KEY",
    "FOODMATE_RAG_EMBEDDING_MODEL",
    "FOODMATE_DOCKER_RAG_MODE",
    "FOODMATE_DOCKER_RAG_EMBEDDING_PROVIDER",
    "FOODMATE_DOCKER_RAG_EMBEDDING_BASE_URL",
    "FOODMATE_DOCKER_RAG_EMBEDDING_API_KEY",
    "FOODMATE_DOCKER_RAG_EMBEDDING_MODEL",
    "FOODMATE_DOCKER_RAG_MILVUS_URI",
    "FOODMATE_DOCKER_RAG_MILVUS_COLLECTION",
    "FOODMATE_DOCKER_RAG_BATCH_TOKEN_LIMIT",
    "FOODMATE_DOCKER_RAG_DAILY_TOKEN_LIMIT",
    "FOODMATE_DOCKER_RAG_BATCH_COST_LIMIT",
    "FOODMATE_DOCKER_RAG_DAILY_COST_LIMIT",
    "FOODMATE_DOCKER_RAG_PRICE_PER_MILLION_TOKENS",
    "FOODMATE_DOCKER_RAG_PRICE_VERSION",
    "FOODMATE_MODEL_PROVIDER_SILICONFLOW_API_KEY",
    "FOODMATE_DOCKER_MODEL_PROVIDER_SILICONFLOW_API_KEY"
)

function Invoke-Preflight([hashtable]$Values, [switch]$RequireJwtOverlap) {
    $old = @{}
    try {
        foreach ($name in $names) {
            $old[$name] = [Environment]::GetEnvironmentVariable($name)
            [Environment]::SetEnvironmentVariable($name, $null)
        }
        foreach ($entry in $Values.GetEnumerator()) {
            [Environment]::SetEnvironmentVariable($entry.Key, [string]$entry.Value)
        }
        try {
            if ($RequireJwtOverlap) {
                $output = (& $target -RequireJwtOverlap 2>&1 | Out-String)
            } else {
                $output = (& $target 2>&1 | Out-String)
            }
            $exitCode = $LASTEXITCODE
        }
        catch {
            $output = $_ | Out-String
            $exitCode = 1
        }
        [pscustomobject]@{ ExitCode = $exitCode; Output = $output }
    }
    finally {
        foreach ($name in $names) {
            [Environment]::SetEnvironmentVariable($name, $old[$name])
        }
    }
}

function Assert-Failure(
    [hashtable]$Values,
    [string]$ExpectedText,
    [switch]$RequireJwtOverlap
) {
    $result = Invoke-Preflight $Values -RequireJwtOverlap:$RequireJwtOverlap
    if ($result.ExitCode -eq 0 -or $result.Output -notmatch [regex]::Escape($ExpectedText)) {
        throw "Expected preflight failure '$ExpectedText', got exit=$($result.ExitCode)"
    }
}

function Assert-Success([hashtable]$Values, [switch]$RequireJwtOverlap) {
    $result = Invoke-Preflight $Values -RequireJwtOverlap:$RequireJwtOverlap
    if ($result.ExitCode -ne 0 -or $result.Output -notmatch "secret_rotation_preflight=passed") {
        throw "Expected preflight success, got exit=$($result.ExitCode): $($result.Output)"
    }
}

function Invoke-PreflightFromEnvFile([string]$Path, [hashtable]$Overrides = @{}) {
    $old = @{}
    try {
        foreach ($name in $names) {
            $old[$name] = [Environment]::GetEnvironmentVariable($name)
            [Environment]::SetEnvironmentVariable($name, $null)
        }
        foreach ($entry in $Overrides.GetEnumerator()) {
            [Environment]::SetEnvironmentVariable($entry.Key, [string]$entry.Value)
        }
        try {
            $output = (& $target -EnvFile $Path 2>&1 | Out-String)
            $exitCode = $LASTEXITCODE
        }
        catch {
            $output = $_ | Out-String
            $exitCode = 1
        }
        [pscustomobject]@{ ExitCode = $exitCode; Output = $output }
    }
    finally {
        foreach ($name in $names) {
            [Environment]::SetEnvironmentVariable($name, $old[$name])
        }
    }
}

$common = @{
    RUNTIME_SERVICE_JWT_ENABLED = "false"
    FOODMATE_RAG_MODE = "local"
    FOODMATE_RAG_EMBEDDING_PROVIDER = "openai-compatible"
    FOODMATE_RAG_EMBEDDING_BASE_URL = "https://embedding.example/v1"
    FOODMATE_RAG_EMBEDDING_MODEL = "BAAI/bge-m3"
    FOODMATE_RAG_MILVUS_URI = "http://milvus.example:19530"
    FOODMATE_RAG_MILVUS_COLLECTION = "test_collection"
    FOODMATE_RAG_BATCH_TOKEN_LIMIT = "1000"
    FOODMATE_RAG_DAILY_TOKEN_LIMIT = "10000"
    FOODMATE_RAG_BATCH_COST_LIMIT = "1"
    FOODMATE_RAG_DAILY_COST_LIMIT = "10"
    FOODMATE_RAG_PRICE_PER_MILLION_TOKENS = "1"
    FOODMATE_RAG_PRICE_VERSION = "test-v1"
}

$missing = @{}
$common.GetEnumerator() | ForEach-Object { $missing[$_.Key] = $_.Value }
$missing["FOODMATE_RAG_EMBEDDING_API_KEY"] = ""
Assert-Failure $missing "RAG embedding API key is missing"

$reused = @{}
$common.GetEnumerator() | ForEach-Object { $reused[$_.Key] = $_.Value }
$reused["FOODMATE_RAG_EMBEDDING_API_KEY"] = ""
$reused["FOODMATE_MODEL_PROVIDER_SILICONFLOW_API_KEY"] = "chat-only-test-key"
Assert-Failure $reused "RAG embedding API key is missing"

$dockerCommon = @{
    RUNTIME_SERVICE_JWT_ENABLED = "false"
    FOODMATE_DOCKER_RAG_MODE = "local"
    FOODMATE_DOCKER_RAG_EMBEDDING_PROVIDER = "openai-compatible"
    FOODMATE_DOCKER_RAG_EMBEDDING_BASE_URL = "https://embedding.example/v1"
    FOODMATE_DOCKER_RAG_EMBEDDING_MODEL = "BAAI/bge-m3"
    FOODMATE_DOCKER_RAG_MILVUS_URI = "http://milvus.example:19530"
    FOODMATE_DOCKER_RAG_MILVUS_COLLECTION = "test_collection"
    FOODMATE_DOCKER_RAG_BATCH_TOKEN_LIMIT = "1000"
    FOODMATE_DOCKER_RAG_DAILY_TOKEN_LIMIT = "10000"
    FOODMATE_DOCKER_RAG_BATCH_COST_LIMIT = "1"
    FOODMATE_DOCKER_RAG_DAILY_COST_LIMIT = "10"
    FOODMATE_DOCKER_RAG_PRICE_PER_MILLION_TOKENS = "1"
    FOODMATE_DOCKER_RAG_PRICE_VERSION = "test-v1"
    FOODMATE_DOCKER_RAG_EMBEDDING_API_KEY = "embedding-test-key"
}
$dockerMissing = @{}
$dockerCommon.GetEnumerator() | ForEach-Object { $dockerMissing[$_.Key] = $_.Value }
$dockerMissing["FOODMATE_DOCKER_RAG_EMBEDDING_API_KEY"] = ""
Assert-Failure $dockerMissing "Docker RAG embedding API key is missing"

$dockerReused = @{}
$dockerCommon.GetEnumerator() | ForEach-Object { $dockerReused[$_.Key] = $_.Value }
$dockerReused["FOODMATE_DOCKER_RAG_EMBEDDING_API_KEY"] = ""
$dockerReused["FOODMATE_DOCKER_MODEL_PROVIDER_SILICONFLOW_API_KEY"] = "chat-only-test-key"
Assert-Failure $dockerReused "Docker RAG embedding API key is missing"
Assert-Success $dockerCommon

$jwtOverlap = @{
    RUNTIME_SERVICE_JWT_ENABLED = "true"
    RUNTIME_JAVA_PRIVATE_KEY = "private-key-fixture"
    RUNTIME_JAVA_PUBLIC_KEYS = "java-old=old-public-fixture,java-current=current-public-fixture"
    RUNTIME_JAVA_KID = "java-current"
}
Assert-Success $jwtOverlap -RequireJwtOverlap

$jwtLegacy = @{
    RUNTIME_SERVICE_JWT_ENABLED = "true"
    RUNTIME_JAVA_PRIVATE_KEY = "private-key-fixture"
    RUNTIME_JAVA_PUBLIC_KEY = "legacy-public-fixture"
    RUNTIME_JAVA_KID = "java-current"
}
Assert-Success $jwtLegacy
Assert-Failure $jwtLegacy "JWT overlap requires at least two Java public keys" -RequireJwtOverlap

$jwtMissingPrivate = @{}
$jwtOverlap.GetEnumerator() | ForEach-Object { $jwtMissingPrivate[$_.Key] = $_.Value }
$jwtMissingPrivate["RUNTIME_JAVA_PRIVATE_KEY"] = ""
Assert-Failure $jwtMissingPrivate "Java service JWT private key is missing"

$jwtSingleKey = @{}
$jwtOverlap.GetEnumerator() | ForEach-Object { $jwtSingleKey[$_.Key] = $_.Value }
$jwtSingleKey["RUNTIME_JAVA_PUBLIC_KEYS"] = "java-current=current-public-fixture"
Assert-Failure $jwtSingleKey "JWT overlap requires at least two Java public keys" -RequireJwtOverlap

$jwtMissingCurrent = @{}
$jwtOverlap.GetEnumerator() | ForEach-Object { $jwtMissingCurrent[$_.Key] = $_.Value }
$jwtMissingCurrent["RUNTIME_JAVA_KID"] = "java-unknown"
Assert-Failure $jwtMissingCurrent "RUNTIME_JAVA_KID is not present in its configured public key ring"

$envFile = [IO.Path]::GetTempFileName()
try {
    @"
RUNTIME_SERVICE_JWT_ENABLED=false
FOODMATE_DOCKER_RAG_MODE=local
FOODMATE_DOCKER_RAG_EMBEDDING_PROVIDER=openai-compatible
FOODMATE_DOCKER_RAG_EMBEDDING_BASE_URL=https://embedding.example/v1
FOODMATE_DOCKER_RAG_EMBEDDING_API_KEY=embedding-test-key
FOODMATE_DOCKER_RAG_EMBEDDING_MODEL=BAAI/bge-m3
FOODMATE_DOCKER_RAG_MILVUS_URI=http://milvus.example:19530
FOODMATE_DOCKER_RAG_MILVUS_COLLECTION=test_collection
FOODMATE_DOCKER_RAG_BATCH_TOKEN_LIMIT=1000
FOODMATE_DOCKER_RAG_DAILY_TOKEN_LIMIT=10000
FOODMATE_DOCKER_RAG_BATCH_COST_LIMIT=1
FOODMATE_DOCKER_RAG_DAILY_COST_LIMIT=10
FOODMATE_DOCKER_RAG_PRICE_PER_MILLION_TOKENS=1
FOODMATE_DOCKER_RAG_PRICE_VERSION=test-v1
"@ | Set-Content -LiteralPath $envFile -Encoding utf8
    $fromFile = Invoke-PreflightFromEnvFile $envFile
    if ($fromFile.ExitCode -ne 0 -or
        $fromFile.Output -notmatch "docker_rag_mode=local" -or
        $fromFile.Output -notmatch "docker_rag_embedding_key_configured=true" -or
        $fromFile.Output -match "embedding-test-key") {
        throw "Expected explicit env file to be loaded without exposing values: $($fromFile.Output)"
    }

    $precedence = Invoke-PreflightFromEnvFile $envFile @{ FOODMATE_DOCKER_RAG_MODE = "stub" }
    if ($precedence.ExitCode -ne 0 -or $precedence.Output -notmatch "docker_rag_mode=stub") {
        throw "Expected process environment to take precedence over env file: $($precedence.Output)"
    }
}
finally {
    Remove-Item -LiteralPath $envFile -Force -ErrorAction SilentlyContinue
}

Write-Output "secret_rotation_check_tests=passed"
