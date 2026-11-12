[CmdletBinding()]
param(
    [string]$JavaBaseUrl = "http://127.0.0.1:8080",
    [int]$RunTimeoutSeconds = 180,
    [switch]$KeepData,
    [switch]$EnableDeterministicModel
)

$ErrorActionPreference = "Stop"
Add-Type -AssemblyName System.Net.Http -ErrorAction Stop
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "../..")).Path
$composeFile = Join-Path $repoRoot "docker/compose.yml"
$envFile = Join-Path $repoRoot ".env"
$composeArgs = @("--env-file", $envFile, "-f", $composeFile)
$context = $null
$runtimeEnvironmentChanged = $false
$previousRuntimeEnvironment = @{}
$runtimeEnvironmentNames = @(
    "FOODMATE_DOCKER_MODEL_GOVERNANCE_DEFAULT_PROVIDER",
    "FOODMATE_DOCKER_MODEL_GOVERNANCE_DEFAULT_MODEL",
    "FOODMATE_DOCKER_MODEL_GOVERNANCE_DEFAULT_EMBEDDING_MODEL",
    "FOODMATE_DOCKER_MODEL_GOVERNANCE_ROUTE_VERSION",
    "FOODMATE_DOCKER_MODEL_GOVERNANCE_PRICE_VERSION",
    "FOODMATE_DOCKER_MODEL_GOVERNANCE_BUDGET_POLICY_VERSION",
    "FOODMATE_DOCKER_MODEL_GOVERNANCE_INPUT_PRICE_PER_MILLION",
    "FOODMATE_DOCKER_MODEL_GOVERNANCE_OUTPUT_PRICE_PER_MILLION",
    "FOODMATE_DOCKER_MODEL_HTTP_ENABLED",
    "FOODMATE_DOCKER_RUNTIME_MODEL_ENABLED",
    "FOODMATE_DOCKER_RAG_NUTRITION_INDEX_BACKEND",
    "FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_AGENT_EVENT",
    "FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_AGENT_PROPOSAL",
    "FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_AGENT_COMMAND",
    "FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_AGENT_RESULT",
    "FOODMATE_DOCKER_MODEL_FALLBACK_ENABLED",
    "FOODMATE_DOCKER_PAID_EXECUTION_ENABLED",
    "FOODMATE_DOCKER_PAID_REQUIRE_CLOUD"
)

$report = [ordered]@{
    status = "running"
    execution = "deterministic_local"
    started_at = (Get-Date).ToUniversalTime().ToString("o")
    provider = "deterministic"
    model = "local"
    runtime_model_enabled = [bool]$EnableDeterministicModel
    model_usage_event_count = 0
    persisted_model_usage_event_count = 0
    persisted_model_usage_log_count = 0
    model_usage_nodes = @()
    model_usage_log_nodes = @()
    model_usage_cost_cny = 0
    run_id = $null
    session_id = $null
    sse = $null
    api = $null
    cleanup = [ordered]@{
        requested = (-not $KeepData)
        session_soft_deleted = $false
        errors = @()
    }
    error_code = $null
    error_summary = $null
}

function Get-Field([object]$Object, [string[]]$Names) {
    if ($null -eq $Object) { return $null }
    foreach ($name in $Names) {
        $property = $Object.PSObject.Properties[$name]
        if ($null -ne $property) { return $property.Value }
    }
    return $null
}

function Get-SafeSummary([object]$ErrorRecord) {
    $exception = if ($null -ne $ErrorRecord.Exception) { $ErrorRecord.Exception } else { $ErrorRecord }
    $message = if ($null -ne $exception) { [string]$exception.Message } else { "unknown error" }
    $message = [regex]::Replace($message, '(?i)(api[_ -]?key|authorization|bearer|password|token)s*[:=]\s*\S+', '$1=[redacted]')
    $message = [regex]::Replace($message, '(?i)https?://\S+', "[url]")
    $message = [regex]::Replace($message, '\s+', " ").Trim()
    if ([string]::IsNullOrWhiteSpace($message)) { $message = "unknown error" }
    if ($message.Length -gt 256) { $message = $message.Substring(0, 256) }
    return $message
}

function Get-ErrorCode([object]$ErrorRecord) {
    $exception = if ($null -ne $ErrorRecord.Exception) { $ErrorRecord.Exception } else { $ErrorRecord }
    if ($null -ne $exception -and $null -ne $exception.Data -and $exception.Data.Contains("foodmate_error_code")) {
        return [string]$exception.Data["foodmate_error_code"]
    }
    return "DETERMINISTIC_AGENT_E2E_FAILED"
}

function Add-CleanupError([string]$Message) {
    $report.cleanup.errors = @($report.cleanup.errors) + $Message
}

function New-HttpFailure([string]$Method, [int]$StatusCode, [string]$Body) {
    $code = "HTTP_$StatusCode"
    try {
        $json = $Body | ConvertFrom-Json
        $errorNode = Get-Field $json @("error", "data")
        $candidate = Get-Field $errorNode @("code", "error_code")
        if (-not [string]::IsNullOrWhiteSpace([string]$candidate)) { $code = [string]$candidate }
    } catch { }
    $exception = [System.Exception]::new("$Method returned HTTP $StatusCode")
    [void]$exception.Data.Add("foodmate_error_code", $code)
    return $exception
}

function New-ApiContext {
    $handler = [System.Net.Http.HttpClientHandler]::new()
    $handler.CookieContainer = [System.Net.CookieContainer]::new()
    $client = [System.Net.Http.HttpClient]::new($handler)
    $client.Timeout = [TimeSpan]::FromSeconds($RunTimeoutSeconds + 30)
    return [pscustomobject]@{ Handler = $handler; Client = $client }
}

function Invoke-Api(
    [object]$ApiContext,
    [string]$Method,
    [string]$Url,
    [object]$Payload = $null,
    [hashtable]$Headers = @{}
) {
    $request = [System.Net.Http.HttpRequestMessage]::new([System.Net.Http.HttpMethod]::new($Method), $Url)
    try {
        if ($null -ne $Payload) {
            $body = $Payload | ConvertTo-Json -Depth 32 -Compress
            $request.Content = [System.Net.Http.StringContent]::new($body, [Text.Encoding]::UTF8, "application/json")
        }
        foreach ($header in $Headers.GetEnumerator()) {
            [void]$request.Headers.TryAddWithoutValidation([string]$header.Key, [string]$header.Value)
        }
        $response = $ApiContext.Client.SendAsync($request).GetAwaiter().GetResult()
        try {
            $responseBody = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
            if (-not $response.IsSuccessStatusCode) {
                throw (New-HttpFailure $Method ([int]$response.StatusCode) $responseBody)
            }
            if ([string]::IsNullOrWhiteSpace($responseBody)) { return $null }
            return $responseBody | ConvertFrom-Json
        } finally {
            $response.Dispose()
        }
    } finally {
        $request.Dispose()
    }
}

function Get-Csrf([object]$ApiContext) {
    $cookies = $ApiContext.Handler.CookieContainer.GetCookies([Uri]$JavaBaseUrl)
    $cookie = $cookies | Where-Object Name -eq "foodmate_csrf" | Select-Object -First 1
    if ($null -eq $cookie) { throw "foodmate_csrf cookie is missing after registration" }
    return $cookie.Value
}

function Wait-HttpReady([string]$Name, [string]$Url, [int]$TimeoutSeconds = 90) {
    $deadline = (Get-Date).ToUniversalTime().AddSeconds($TimeoutSeconds)
    $last = "unknown readiness failure"
    do {
        try {
            $response = Invoke-WebRequest -UseBasicParsing -Uri $Url -TimeoutSec 10
            if ($response.StatusCode -eq 200) { return }
            $last = "HTTP $($response.StatusCode)"
        } catch { $last = Get-SafeSummary $_ }
        Start-Sleep -Seconds 2
    } while ((Get-Date).ToUniversalTime() -lt $deadline)
    throw "$Name readiness did not recover: $last"
}

function Get-ModelUsageLogs([string[]]$ModelCallIds) {
    $quotedIds = @(
        $ModelCallIds | ForEach-Object {
            "'" + ([string]$_).Replace("'", "''") + "'"
        }
    ) -join ","
    if ([string]::IsNullOrWhiteSpace($quotedIds)) { throw "model usage call IDs are missing" }
    $query = @"
SELECT request_id,
       COALESCE(usage_json->>'model_call_id',''),
       COALESCE(scene,''),
       COALESCE(provider_code,''),
       COALESCE(model_name,''),
       status,
       COALESCE(cost_amount,0)::text
  FROM model_usage_logs
 WHERE request_id IN ($quotedIds)
 ORDER BY request_id
"@
    $lines = @(& docker exec foodmate-postgres psql -U postgres -d FoodMate -At -F "|" -c $query 2>&1)
    if ($LASTEXITCODE -ne 0) { throw "model usage audit query failed" }
    $rows = [System.Collections.Generic.List[object]]::new()
    foreach ($line in $lines) {
        $text = ([string]$line).Trim()
        if ([string]::IsNullOrWhiteSpace($text)) { continue }
        $parts = $text.Split('|')
        if ($parts.Count -ne 7) { throw "model usage audit query returned an invalid row" }
        $rows.Add([pscustomobject]@{
                request_id = $parts[0]
                model_call_id = $parts[1]
                scene = $parts[2]
                provider_code = $parts[3]
                model_name = $parts[4]
                status = $parts[5]
                cost_cny = [decimal]$parts[6]
            })
    }
    return @($rows)
}

function Read-Sse(
    [object]$ApiContext,
    [string]$Url,
    [string]$LastEventId,
    [int]$TimeoutSeconds,
    [string[]]$StopOnEventTypes = @()
) {
    $request = [System.Net.Http.HttpRequestMessage]::new([System.Net.Http.HttpMethod]::Get, $Url)
    $response = $null
    $reader = $null
    $events = [System.Collections.Generic.List[object]]::new()
    $eventId = $null
    $eventType = $null
    $dataLines = [System.Collections.Generic.List[string]]::new()
    try {
        if (-not [string]::IsNullOrWhiteSpace($LastEventId)) {
            [void]$request.Headers.TryAddWithoutValidation("Last-Event-ID", $LastEventId)
        }
        $response = $ApiContext.Client.SendAsync(
            $request,
            [System.Net.Http.HttpCompletionOption]::ResponseHeadersRead
        ).GetAwaiter().GetResult()
        if (-not $response.IsSuccessStatusCode) {
            $body = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
            throw (New-HttpFailure "GET" ([int]$response.StatusCode) $body)
        }
        $reader = [IO.StreamReader]::new($response.Content.ReadAsStreamAsync().GetAwaiter().GetResult())
        $deadline = (Get-Date).ToUniversalTime().AddSeconds($TimeoutSeconds)
        $lineTask = $null
        while ((Get-Date).ToUniversalTime() -lt $deadline) {
            if ($null -eq $lineTask) { $lineTask = $reader.ReadLineAsync() }
            if (-not $lineTask.Wait(250)) { continue }
            $line = $lineTask.Result
            $lineTask = $null
            if ($null -eq $line) { break }
            if ($line.StartsWith("id:")) { $eventId = $line.Substring(3).Trim(); continue }
            if ($line.StartsWith("event:")) { $eventType = $line.Substring(6).Trim(); continue }
            if ($line.StartsWith("data:")) { [void]$dataLines.Add($line.Substring(5).TrimStart()); continue }
            if ($line -ne "") { continue }
            if (-not [string]::IsNullOrWhiteSpace($eventId) -and -not [string]::IsNullOrWhiteSpace($eventType)) {
                $payload = $null
                $rawData = ($dataLines -join "`n")
                if (-not [string]::IsNullOrWhiteSpace($rawData)) {
                    try { $payload = $rawData | ConvertFrom-Json } catch { $payload = $null }
                }
                [void]$events.Add([pscustomobject]@{
                        sse_event_id = $eventId
                        event_type = $eventType
                        payload = $payload
                    })
                if ($StopOnEventTypes -contains $eventType) { break }
            }
            $eventId = $null
            $eventType = $null
            $dataLines.Clear()
        }
    } finally {
        if ($null -ne $reader) { $reader.Dispose() }
        if ($null -ne $response) { $response.Dispose() }
        $request.Dispose()
    }
    return $events.ToArray()
}

function Assert-UniqueSseIds([object[]]$Events) {
    if ($Events.Count -eq 0) { throw "AgentRun SSE returned no persisted events" }
    $ids = @($Events | ForEach-Object { [string]$_.sse_event_id })
    if (@($ids | Select-Object -Unique).Count -ne $ids.Count) {
        throw "AgentRun SSE returned duplicate event ids"
    }
    return $ids
}

function Get-ContainerState([string]$ContainerName) {
    $state = & docker inspect --format '{{.State.Status}}' $ContainerName 2>$null
    if ($LASTEXITCODE -ne 0) { return $null }
    return (($state | Out-String).Trim())
}

function Get-ContainerExitCode([string]$ContainerName) {
    $exitCode = & docker inspect --format '{{.State.ExitCode}}' $ContainerName 2>$null
    if ($LASTEXITCODE -ne 0) { return $null }
    return [int](($exitCode | Out-String).Trim())
}

function Wait-RocketMqInit([int]$TimeoutSeconds = 240) {
    $deadline = (Get-Date).ToUniversalTime().AddSeconds($TimeoutSeconds)
    do {
        $state = Get-ContainerState "foodmate-rocketmq-init"
        if ($state -eq "exited") {
            $exitCode = Get-ContainerExitCode "foodmate-rocketmq-init"
            if ($exitCode -ne 0) { throw "RocketMQ topic initialization failed with exit code $exitCode" }
            return
        }
        if ($null -eq $state) { throw "RocketMQ topic initialization container is missing" }
        Start-Sleep -Seconds 1
    } while ((Get-Date).ToUniversalTime() -lt $deadline)
    throw "RocketMQ topic initialization did not finish within $TimeoutSeconds seconds"
}

function Ensure-JavaRuntimeStarted([int]$TimeoutSeconds = 30) {
    $state = Get-ContainerState "foodmate"
    if ($null -eq $state) { throw "Java Runtime container is missing" }
    if ($state -eq "created" -or $state -eq "exited") {
        & docker start foodmate | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "Java Runtime container failed to start" }
    }

    $deadline = (Get-Date).ToUniversalTime().AddSeconds($TimeoutSeconds)
    do {
        $state = Get-ContainerState "foodmate"
        if ($state -eq "running" -or $state -eq "restarting") { return }
        Start-Sleep -Milliseconds 500
    } while ((Get-Date).ToUniversalTime() -lt $deadline)
    throw "Agent Runtime container did not enter running state within $TimeoutSeconds seconds"
}

function Wait-JavaRuntimeConsumers([int]$TimeoutSeconds = 90) {
    $configOutput = & docker compose @composeArgs config --format json
    if ($LASTEXITCODE -ne 0) { throw "Docker Compose configuration could not be read" }
    try {
        $configJson = [string]::Join([Environment]::NewLine, @($configOutput)) | ConvertFrom-Json
    } catch {
        throw "Docker Compose configuration JSON could not be parsed"
    }

    $services = Get-Field $configJson @("services")
    $initService = Get-Field $services @("rocketmq-init")
    $initEnvironment = Get-Field $initService @("environment")
    $rocketMqVersion = [string](Get-Field $initEnvironment @("ROCKETMQ_VERSION"))
    if ([string]::IsNullOrWhiteSpace($rocketMqVersion)) {
        throw "RocketMQ version is missing from Compose"
    }

    $groups = @(
        "FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_AGENT_EVENT",
        "FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_AGENT_PROPOSAL",
        "FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_AGENT_COMMAND",
        "FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_AGENT_RESULT"
    ) | ForEach-Object { [Environment]::GetEnvironmentVariable($_, "Process") }
    if (@($groups | Where-Object { [string]::IsNullOrWhiteSpace($_) }).Count -gt 0) {
        throw "Java Runtime consumer group is missing from the E2E environment"
    }

    $mqAdmin = "/home/rocketmq/rocketmq-$rocketMqVersion/bin/mqadmin"
    $deadline = (Get-Date).ToUniversalTime().AddSeconds($TimeoutSeconds)
    do {
        $pending = @()
        foreach ($group in $groups) {
            $output = & docker exec foodmate-rocketmq-broker $mqAdmin consumerConnection -n "foodmate-rocketmq-namesrv:9876" -g $group 2>$null
            $connectionText = [string]::Join([Environment]::NewLine, @($output))
            if ($LASTEXITCODE -ne 0 -or $connectionText -notmatch '(?m)^#ClientId\s') {
                $pending += $group
            }
        }
        if ($pending.Count -eq 0) { return }
        Start-Sleep -Seconds 2
    } while ((Get-Date).ToUniversalTime() -lt $deadline)

    throw "Java Runtime RocketMQ consumers did not become online: $($pending -join ',')"
}

function Reset-E2eRocketMqConsumerOffsets {
    $configOutput = & docker compose @composeArgs config --format json
    if ($LASTEXITCODE -ne 0) { throw "Docker Compose configuration could not be read" }
    try {
        $configJson = [string]::Join([Environment]::NewLine, @($configOutput)) | ConvertFrom-Json
    } catch {
        throw "Docker Compose configuration JSON could not be parsed"
    }

    $services = Get-Field $configJson @("services")
    $foodmateService = Get-Field $services @("foodmate")
    $foodmateEnvironment = Get-Field $foodmateService @("environment")
    $initService = Get-Field $services @("rocketmq-init")
    $initEnvironment = Get-Field $initService @("environment")
    $rocketMqVersion = [string](Get-Field $initEnvironment @("ROCKETMQ_VERSION"))
    if ([string]::IsNullOrWhiteSpace($rocketMqVersion)) { throw "RocketMQ version is missing from Compose" }

    $offsets = @(
        [pscustomobject]@{
            Group = [string](Get-Field $foodmateEnvironment @("FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_AGENT_EVENT"))
            Topic = [string](Get-Field $foodmateEnvironment @("FOODMATE_ROCKETMQ_TOPIC_AGENT_EVENT"))
        },
        [pscustomobject]@{
            Group = [string](Get-Field $foodmateEnvironment @("FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_AGENT_PROPOSAL"))
            Topic = [string](Get-Field $foodmateEnvironment @("FOODMATE_ROCKETMQ_TOPIC_AGENT_PROPOSAL"))
        },
        [pscustomobject]@{
            Group = [string](Get-Field $foodmateEnvironment @("FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_AGENT_COMMAND"))
            Topic = [string](Get-Field $foodmateEnvironment @("FOODMATE_ROCKETMQ_TOPIC_AGENT_COMMAND"))
        },
        [pscustomobject]@{
            Group = [string](Get-Field $foodmateEnvironment @("FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_AGENT_RESULT"))
            Topic = [string](Get-Field $foodmateEnvironment @("FOODMATE_ROCKETMQ_TOPIC_AGENT_RESULT"))
        }
    )
    $mqAdmin = "/home/rocketmq/rocketmq-$rocketMqVersion/bin/mqadmin"
    foreach ($offset in $offsets) {
        if ([string]::IsNullOrWhiteSpace($offset.Group) -or [string]::IsNullOrWhiteSpace($offset.Topic)) {
            throw "Java Agent test consumer group or topic is missing from Compose"
        }
        $output = & docker exec foodmate-rocketmq-broker $mqAdmin resetOffsetByTime `
            -n "foodmate-rocketmq-namesrv:9876" -g $offset.Group -t $offset.Topic -s now 2>&1
        if ($LASTEXITCODE -ne 0) { throw "RocketMQ test offset reset failed for group $($offset.Group)" }
    }
}

function Start-JavaRuntime([switch]$ResetTestConsumerOffsets) {
    if ($ResetTestConsumerOffsets) {
        if ((Get-ContainerState "foodmate") -eq "running") {
            & docker stop foodmate | Out-Null
            if ($LASTEXITCODE -ne 0) { throw "Java Runtime could not stop before E2E setup" }
        }
        & docker compose @composeArgs up -d postgres redis minio rocketmq-init | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "E2E infrastructure failed to start" }
        Wait-RocketMqInit
        Reset-E2eRocketMqConsumerOffsets
        & docker compose @composeArgs up -d --force-recreate --no-deps foodmate | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "Java Runtime recreation failed" }
    } else {
        & docker compose @composeArgs up -d --force-recreate foodmate | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "Java Runtime recreation failed" }
        Wait-RocketMqInit
    }
    Ensure-JavaRuntimeStarted
}

function Set-DeterministicRuntime {
    foreach ($name in $runtimeEnvironmentNames) {
        $previousRuntimeEnvironment[$name] = [Environment]::GetEnvironmentVariable($name, "Process")
    }
    $values = @{
        "FOODMATE_DOCKER_MODEL_GOVERNANCE_DEFAULT_PROVIDER" = "deterministic"
        "FOODMATE_DOCKER_MODEL_GOVERNANCE_DEFAULT_MODEL" = "deterministic-local-v1"
        "FOODMATE_DOCKER_MODEL_GOVERNANCE_DEFAULT_EMBEDDING_MODEL" = "deterministic-local-v1"
        "FOODMATE_DOCKER_MODEL_GOVERNANCE_ROUTE_VERSION" = "deterministic-e2e-v1"
        "FOODMATE_DOCKER_MODEL_GOVERNANCE_PRICE_VERSION" = "deterministic-e2e-v1"
        "FOODMATE_DOCKER_MODEL_GOVERNANCE_BUDGET_POLICY_VERSION" = "deterministic-e2e-v1"
        "FOODMATE_DOCKER_MODEL_GOVERNANCE_INPUT_PRICE_PER_MILLION" = "0"
        "FOODMATE_DOCKER_MODEL_GOVERNANCE_OUTPUT_PRICE_PER_MILLION" = "0"
        "FOODMATE_DOCKER_MODEL_HTTP_ENABLED" = "false"
        "FOODMATE_DOCKER_RUNTIME_MODEL_ENABLED" = "false"
        "FOODMATE_DOCKER_RAG_NUTRITION_INDEX_BACKEND" = "disabled"
        "FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_AGENT_EVENT" = "foodmate-java-agent-event-e2e-v1"
        "FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_AGENT_PROPOSAL" = "foodmate-java-agent-proposal-e2e-v1"
        "FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_AGENT_COMMAND" = "foodmate-java-agent-command-e2e-v1"
        "FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_AGENT_RESULT" = "foodmate-java-agent-result-e2e-v1"
        "FOODMATE_DOCKER_MODEL_FALLBACK_ENABLED" = "false"
        "FOODMATE_DOCKER_PAID_EXECUTION_ENABLED" = "false"
        "FOODMATE_DOCKER_PAID_REQUIRE_CLOUD" = "false"
    }
    if ($EnableDeterministicModel) {
        $values["FOODMATE_DOCKER_RUNTIME_MODEL_ENABLED"] = "true"
    }
    foreach ($entry in $values.GetEnumerator()) {
        [Environment]::SetEnvironmentVariable($entry.Key, $entry.Value, "Process")
    }
    $script:runtimeEnvironmentChanged = $true
    Start-JavaRuntime -ResetTestConsumerOffsets
}

function Restore-RuntimeEnvironment {
    if (-not $script:runtimeEnvironmentChanged) { return }
    foreach ($name in $runtimeEnvironmentNames) {
        [Environment]::SetEnvironmentVariable($name, $previousRuntimeEnvironment[$name], "Process")
    }
    try {
        Start-JavaRuntime
    } catch { Add-CleanupError "runtime configuration restore failed" }
}

try {
    if (-not (Get-Command docker -ErrorAction SilentlyContinue)) { throw "Docker CLI is required" }
    if (-not (Test-Path -LiteralPath $composeFile -PathType Leaf)) { throw "Docker Compose file is missing" }
    if (-not (Test-Path -LiteralPath $envFile -PathType Leaf)) { throw "project .env is missing" }
    if ($RunTimeoutSeconds -lt 60 -or $RunTimeoutSeconds -gt 600) {
        throw "RunTimeoutSeconds must be between 60 and 600"
    }

    & docker compose @composeArgs config --quiet
    if ($LASTEXITCODE -ne 0) { throw "Docker Compose configuration is invalid" }
    Set-DeterministicRuntime
    Wait-HttpReady "Java" "$JavaBaseUrl/actuator/health/readiness"
    Wait-JavaRuntimeConsumers

    $context = New-ApiContext
    $suffix = [Guid]::NewGuid().ToString("N").Substring(0, 12)
    $username = "det_e2e_$suffix"
    $registerPayload = @{
        username = $username
        email = "$username@example.com"
        password = "FoodMateE2e!123"
        nickname = "Deterministic E2E"
    }
    $register = Invoke-Api $context "POST" "$JavaBaseUrl/api/auth/register" $registerPayload
    $csrf = Get-Csrf $context
    $registerData = Get-Field $register @("data")
    $userId = [string](Get-Field $registerData @("user_id", "userId"))
    if ([string]::IsNullOrWhiteSpace($userId)) { throw "registration did not return a user id" }

    $prompt = "1 + 1"
    $runPayload = @{ prompt = $prompt }
    $runHeaders = @{ "X-CSRF-Token" = $csrf }
    $runResponse = Invoke-Api $context "POST" "$JavaBaseUrl/api/chat/runs" $runPayload $runHeaders
    $runData = Get-Field $runResponse @("data")
    $report.run_id = [string](Get-Field $runData @("run_id", "runId"))
    $report.session_id = [string](Get-Field $runData @("session_id", "sessionId"))
    if ([string]::IsNullOrWhiteSpace($report.run_id) -or [string]::IsNullOrWhiteSpace($report.session_id)) {
        throw "ChatRun identifiers are missing"
    }

    $events = @(Read-Sse -ApiContext $context -Url "$JavaBaseUrl/api/agent-runs/$($report.run_id)/stream" -LastEventId "0" -TimeoutSeconds $RunTimeoutSeconds -StopOnEventTypes @("run.completed", "run.failed", "run.cancelled"))
    $eventIds = @(Assert-UniqueSseIds $events)
    $modelUsageEvents = @($events | Where-Object event_type -eq "run.model_usage")
    if ($EnableDeterministicModel) {
        $expectedModelNodes = @("planner", "composer", "eval")
        $modelNodes = @($modelUsageEvents | ForEach-Object { [string](Get-Field $_.payload @("node")) })
        if (($modelNodes -join ",") -ne ($expectedModelNodes -join ",")) {
            throw "Deterministic Runtime model did not emit planner, composer, and eval usage events"
        }
        $modelUsageCost = [decimal]0
        foreach ($modelEvent in $modelUsageEvents) {
            $payload = $modelEvent.payload
            if ((Get-Field $payload @("provider_code")) -ne "deterministic" -or
                (Get-Field $payload @("status")) -ne "success") {
                throw "Deterministic Runtime model usage reported an unexpected provider or status"
            }
            if ($null -ne $payload.PSObject.Properties["prompt"] -or
                $null -ne $payload.PSObject.Properties["authorization_context"]) {
                throw "Runtime model usage event exposed private model input"
            }
            $cost = [decimal](Get-Field (Get-Field $payload @("cost")) @("amount"))
            if ($cost -ne [decimal]0) { throw "Deterministic Runtime model reported non-zero cost" }
            $modelUsageCost += $cost
        }
        $report.model_usage_event_count = $modelUsageEvents.Count
        $report.model_usage_nodes = $modelNodes
        $report.model_usage_cost_cny = $modelUsageCost
    } elseif ($modelUsageEvents.Count -ne 0) {
        throw "Runtime model usage events appeared while deterministic model nodes were disabled"
    }
    $terminalEvents = @($events | Where-Object { @("run.completed", "run.failed", "run.cancelled", "run.superseded") -contains $_.event_type })
    $completedEvents = @($events | Where-Object event_type -eq "run.completed")
    if ($completedEvents.Count -ne 1 -or $terminalEvents.Count -ne 1) {
        throw "AgentRun did not produce exactly one completed terminal event"
    }
    if ([string]::IsNullOrWhiteSpace([string](Get-Field $completedEvents[0].payload @("answer")))) {
        throw "run.completed answer is empty"
    }
    if ($eventIds.Count -lt 2) { throw "AgentRun SSE stream is too short for replay assertion" }
    $beforeTerminalId = $eventIds[$eventIds.Count - 2]
    $replayEvents = @(Read-Sse -ApiContext $context -Url "$JavaBaseUrl/api/agent-runs/$($report.run_id)/stream" -LastEventId $beforeTerminalId -TimeoutSeconds $RunTimeoutSeconds -StopOnEventTypes @("run.completed", "run.failed", "run.cancelled"))
    $replayIds = @(Assert-UniqueSseIds $replayEvents)
    if (@($replayEvents | Where-Object event_type -eq "run.completed").Count -ne 1) {
        throw "Last-Event-ID replay did not return the terminal event"
    }
    if ($replayIds[-1] -ne $eventIds[-1]) { throw "Last-Event-ID replay ended at a different event" }

    $statusResponse = Invoke-Api -ApiContext $context -Method "GET" -Url "$JavaBaseUrl/api/chat/runs/$($report.run_id)"
    $statusData = Get-Field $statusResponse @("data")
    $status = ([string](Get-Field $statusData @("status"))).ToLowerInvariant()
    if ($status -notin @("completed", "succeeded", "success")) { throw "server run status is not terminal success: $status" }
    $eventResponse = Invoke-Api -ApiContext $context -Method "GET" -Url "$JavaBaseUrl/api/chat/runs/$($report.run_id)/events"
    $persistedEvents = @(Get-Field $eventResponse @("data"))
    if ($persistedEvents.Count -lt $events.Count) { throw "persisted event query returned fewer events than SSE" }
    if ($EnableDeterministicModel) {
        $modelUsageIds = @($modelUsageEvents | ForEach-Object { [string]$_.sse_event_id })
        $persistedModelUsageEvents = @(
            $persistedEvents | Where-Object {
                $modelUsageIds -contains [string](Get-Field $_ @("sse_event_id", "sseEventId"))
            }
        )
        if ($persistedModelUsageEvents.Count -ne 3) {
            throw "Persisted ChatRun history did not include all Runtime model usage events"
        }
        $report.persisted_model_usage_event_count = $persistedModelUsageEvents.Count

        $modelCallIds = @($modelUsageEvents | ForEach-Object { [string](Get-Field $_.payload @("model_call_id")) })
        $usageLogs = @(Get-ModelUsageLogs $modelCallIds)
        if ($usageLogs.Count -ne 3) {
            throw "model_usage_logs did not contain exactly one row per model call"
        }
        $usageLogIds = @($usageLogs | ForEach-Object { [string]$_.request_id })
        if (@($usageLogIds | Sort-Object -Unique).Count -ne 3 -or
            (@($usageLogIds | Where-Object { $modelCallIds -notcontains $_ }).Count -ne 0)) {
            throw "model_usage_logs request_id is not the stable model_call_id set"
        }
        foreach ($usageLog in $usageLogs) {
            if ($usageLog.model_call_id -ne $usageLog.request_id -or
                $usageLog.provider_code -ne "deterministic" -or
                $usageLog.status -ne "success" -or
                $usageLog.cost_cny -ne [decimal]0) {
                throw "model_usage_logs contains an unexpected deterministic audit row"
            }
        }
        $report.persisted_model_usage_log_count = $usageLogs.Count
        $report.model_usage_log_nodes = @($usageLogs | ForEach-Object { [string]$_.scene })
    }
    $report.api = [ordered]@{
        user_id = $userId
        run_status = $status
        persisted_event_count = $persistedEvents.Count
    }
    $report.sse = [ordered]@{
        event_count = $events.Count
        first_event_id = $eventIds[0]
        last_event_id = $eventIds[-1]
        terminal = "run.completed"
        replay_event_count = $replayEvents.Count
        replay_terminal_count = @($replayEvents | Where-Object event_type -eq "run.completed").Count
    }
    $report.status = "passed"
} catch {
    $report.status = "failed"
    $report.error_code = Get-ErrorCode $_
    $report.error_summary = Get-SafeSummary $_
} finally {
    if (-not $KeepData -and $null -ne $context) {
        try { $csrfForCleanup = Get-Csrf $context } catch { $csrfForCleanup = $null }
        if (-not [string]::IsNullOrWhiteSpace([string]$report.session_id) -and $null -ne $csrfForCleanup) {
            try {
                [void](Invoke-Api -ApiContext $context -Method "DELETE" -Url "$JavaBaseUrl/api/sessions/$($report.session_id)" -Headers @{ "X-CSRF-Token" = $csrfForCleanup })
                $report.cleanup.session_soft_deleted = $true
            } catch { Add-CleanupError "session cleanup failed" }
        }
        $context.Client.Dispose()
    }
    Restore-RuntimeEnvironment
    $report.finished_at = (Get-Date).ToUniversalTime().ToString("o")
}

$report.cleanup.errors = @($report.cleanup.errors)
Write-Output ($report | ConvertTo-Json -Depth 24)
if ($report.status -eq "failed") { exit 1 }
