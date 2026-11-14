[CmdletBinding()]
param(
    [switch]$Execute,
    [switch]$SkipBuild,
    [ValidateSet("memory", "milvus")]
    [string]$VectorBackend = "memory",
    [ValidateRange(60, 900)]
    [int]$TimeoutSeconds = 300
)

$ErrorActionPreference = "Stop"
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "../..")).Path
$composeFile = Join-Path $repoRoot "docker/compose.yml"
$envFile = Join-Path $repoRoot ".env"
$composeArgs = @("--env-file", $envFile, "-f", $composeFile)
$suffix = [Guid]::NewGuid().ToString("N").Substring(0, 12)
$containerPrefix = "foodmate-knowledge-it-$suffix"
$milvusCollection = "foodmate_knowledge_it_$suffix"
$milvusContainerName = "foodmate-milvus"
$milvusRestUri = $null
$milvusDatabase = "default"
$milvusToken = ""
$containerNames = [ordered]@{
    postgres = "$containerPrefix-postgres"
    redis = "$containerPrefix-redis"
    minio = "$containerPrefix-minio"
    app = "$containerPrefix-app"
}
$topics = [ordered]@{
    agentCommand = "foodmate-it-agent-command-v1"
    agentEvent = "foodmate-it-agent-event-v1"
    agentProposal = "foodmate-it-agent-proposal-v1"
    agentResult = "foodmate-it-agent-result-v1"
    knowledgeIndex = "foodmate-it-knowledge-index-v1"
    knowledgeIndexResult = "foodmate-it-knowledge-index-result-v1"
    knowledgeVisibility = "foodmate-it-knowledge-visibility-v1"
    knowledgePurge = "foodmate-it-knowledge-purge-v1"
    knowledgePurgeResult = "foodmate-it-knowledge-purge-result-v1"
}
$groups = [ordered]@{
    agentCommand = "foodmate-java-agent-command-it-v1"
    agentEvent = "foodmate-java-agent-event-it-v1"
    agentProposal = "foodmate-java-agent-proposal-it-v1"
    agentResult = "foodmate-java-agent-result-it-v1"
    knowledgeIndex = "foodmate-java-knowledge-index-it-v1"
    knowledgeIndexResult = "foodmate-java-knowledge-index-result-it-v1"
    knowledgeVisibility = "foodmate-java-knowledge-visibility-it-v1"
    knowledgePurge = "foodmate-java-knowledge-purge-it-v1"
    knowledgePurgeResult = "foodmate-java-knowledge-purge-result-it-v1"
}
$report = [ordered]@{
    status = if ($Execute) { "running" } else { "preflight_only" }
    execution = if ($Execute) { "deterministic_local" } else { "preflight_only" }
    vector_backend = $VectorBackend
    milvus_collection = if ($VectorBackend -eq "milvus") { $milvusCollection } else { $null }
    milvus_collection_cleanup_verified = ($VectorBackend -ne "milvus" -or -not $Execute)
    image = $null
    cost_cny = 0
    stage = $null
    database_migrations_applied = 0
    batch_id = $null
    document_id = $null
    batch_status = $null
    outbox_published = $false
    search_published = $false
    visibility_disabled = $false
    isolated_topics = @($topics.Values)
    failure_type = $null
    failure_component = $null
    failure_detail = $null
    database_sql_state = $null
    cleanup_errors = @()
    error_summary = $null
}
$context = $null
$csrf = $null
$documentId = 0L
$batchId = 0L
$documentDeleted = $false
$mutex = $null
$mutexAcquired = $false
$milvusCleanupAllowed = $false
$secrets = [System.Collections.Generic.List[string]]::new()
$stage = "preflight"

function Get-Field([object]$Object, [string[]]$Names) {
    if ($null -eq $Object) { return $null }
    foreach ($name in $Names) {
        $property = $Object.PSObject.Properties[$name]
        if ($null -ne $property) { return $property.Value }
    }
    return $null
}

function Get-Config([string]$Service, [string]$Field) {
    $serviceConfig = Get-Field $script:composeConfig.services @($Service)
    $value = Get-Field $serviceConfig @($Field)
    if ([string]::IsNullOrWhiteSpace([string]$value)) {
        throw "Compose $Service.$Field is missing"
    }
    return [string]$value
}

function Invoke-Docker([string[]]$Arguments, [string]$FailureMessage) {
    $output = & docker @Arguments 2>&1
    if ($LASTEXITCODE -ne 0) { throw $FailureMessage }
    return @($output)
}

function Get-ContainerHealth([string]$Name) {
    $health = & docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' $Name 2>$null
    if ($LASTEXITCODE -ne 0) { return $null }
    return ([string]::Join("`n", @($health))).Trim()
}

function Get-ContainerFailureDiagnostic([string]$Name) {
    $logs = & docker logs $Name 2>&1
    if ($LASTEXITCODE -ne 0) { return $null }
    $text = [string]::Join("`n", @($logs))
    $types = [regex]::Matches($text, '\b([A-Za-z_$][\w.$]*(?:Exception|Error))(?=[:"\s])')
    $sqlState = [regex]::Match($text, '(?i)SQLState[:= ]+([0-9A-Z]{5})')
    $marker = $text.LastIndexOf("Unhandled exception", [StringComparison]::Ordinal)
    $failureSection = if ($marker -ge 0) { $text.Substring($marker) } else { $text }
    $causeMatches = [regex]::Matches($failureSection, '(?i)Caused by:\s*([^\r\n]*?)(?:\\n|\r?\n|$)')
    $failureDetail = $null
    if ($causeMatches.Count -gt 0) {
        $failureDetail = [string]::Join(
            " | ",
            @($causeMatches | Select-Object -Last 3 | ForEach-Object { "Caused by: $($_.Groups[1].Value.Trim().TrimEnd('\'))" })
        )
    }
    $component = if ($failureSection -match 'org\.springframework\.data\.redis|io\.lettuce') {
        "redis"
    } elseif ($failureSection -match 'org\.postgresql|com\.zaxxer\.hikari|java\.sql') {
        "postgres"
    } elseif ($failureSection -match 'io\.minio') {
        "minio"
    } elseif ($failureSection -match 'rocketmq') {
        "rocketmq"
    } else {
        "unknown"
    }
    return [pscustomobject]@{
        failure_type = if ($types.Count -gt 0) { $types[$types.Count - 1].Groups[1].Value } else { $null }
        failure_component = $component
        failure_detail = $failureDetail
        database_sql_state = if ($sqlState.Success) { $sqlState.Groups[1].Value } else { $null }
    }
}

function Assert-ContainerHealthy([string]$Name) {
    if ((Get-ContainerHealth $Name) -ne "healthy") {
        throw "Required Docker service is not healthy: $Name"
    }
}

function Wait-Container([string]$Name, [scriptblock]$Probe, [int]$Seconds) {
    $deadline = (Get-Date).ToUniversalTime().AddSeconds($Seconds)
    do {
        if (& $Probe) { return }
        Start-Sleep -Seconds 1
    } while ((Get-Date).ToUniversalTime() -lt $deadline)
    throw "Temporary service did not become ready: $Name"
}

function ConvertTo-HexString([byte[]]$Bytes) {
    return [Convert]::ToHexString($Bytes).ToLowerInvariant()
}

function Get-Sha256Hex([string]$Value) {
    $sha256 = [System.Security.Cryptography.SHA256]::Create()
    try {
        return ConvertTo-HexString ($sha256.ComputeHash([Text.Encoding]::UTF8.GetBytes($Value)))
    } finally {
        $sha256.Dispose()
    }
}

function Get-HmacSha256Bytes([byte[]]$Key, [string]$Value) {
    $hmac = [System.Security.Cryptography.HMACSHA256]::new($Key)
    try {
        return $hmac.ComputeHash([Text.Encoding]::UTF8.GetBytes($Value))
    } finally {
        $hmac.Dispose()
    }
}

function New-MinioPutBucketRequest(
    [string]$Bucket,
    [string]$AccessKey,
    [string]$SecretKey
) {
    if ($Bucket -notmatch '^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$') {
        throw "Temporary MinIO bucket name is invalid"
    }
    $region = "us-east-1"
    $service = "s3"
    $hostHeader = "127.0.0.1:9000"
    $now = (Get-Date).ToUniversalTime()
    $dateStamp = $now.ToString("yyyyMMdd", [Globalization.CultureInfo]::InvariantCulture)
    $amzDate = $now.ToString("yyyyMMddTHHmmssZ", [Globalization.CultureInfo]::InvariantCulture)
    $payloadHash = Get-Sha256Hex ""
    $canonicalUri = "/$([Uri]::EscapeDataString($Bucket))"
    $canonicalHeaders =
        "host:$hostHeader`nx-amz-content-sha256:$payloadHash`nx-amz-date:$amzDate`n"
    $signedHeaders = "host;x-amz-content-sha256;x-amz-date"
    $canonicalRequest =
        "PUT`n$canonicalUri`n`n$canonicalHeaders`n$signedHeaders`n$payloadHash"
    $scope = "$dateStamp/$region/$service/aws4_request"
    $stringToSign =
        "AWS4-HMAC-SHA256`n$amzDate`n$scope`n$(Get-Sha256Hex $canonicalRequest)"
    $dateKey = Get-HmacSha256Bytes ([Text.Encoding]::UTF8.GetBytes("AWS4$SecretKey")) $dateStamp
    $regionKey = Get-HmacSha256Bytes $dateKey $region
    $serviceKey = Get-HmacSha256Bytes $regionKey $service
    $signingKey = Get-HmacSha256Bytes $serviceKey "aws4_request"
    $signature = ConvertTo-HexString (Get-HmacSha256Bytes $signingKey $stringToSign)
    return [ordered]@{
        host = $hostHeader
        date = $amzDate
        payload_hash = $payloadHash
        authorization =
            "AWS4-HMAC-SHA256 Credential=$AccessKey/$scope,SignedHeaders=$signedHeaders,Signature=$signature"
        url = "http://127.0.0.1:9000$canonicalUri"
    }
}

function Ensure-MinioBucket(
    [string]$MinioContainer,
    [string]$Bucket,
    [string]$AccessKey,
    [string]$SecretKey
) {
    $request = New-MinioPutBucketRequest $Bucket $AccessKey $SecretKey
    $curlArguments = @(
        "exec", $MinioContainer, "curl", "-sS", "-o", "/dev/null", "-w", "%{http_code}",
        "-X", "PUT", "-H", "Host: $($request.host)",
        "-H", "x-amz-date: $($request.date)",
        "-H", "x-amz-content-sha256: $($request.payload_hash)",
        "-H", "Authorization: $($request.authorization)", $request.url
    )
    $status = [string]::Join("", @(& docker @curlArguments 2>$null)).Trim()
    if ($LASTEXITCODE -ne 0 -or $status -notmatch '^(20[0-9]|409)$') {
        throw "Temporary MinIO bucket creation failed"
    }
}

function Initialize-TemporaryDatabase([string]$PostgresName) {
    $sqlRoot = Join-Path $repoRoot "script/sql/FoodMate"
    $baselinePath = Join-Path $sqlRoot "baseline/V1__init_core_schema.sql"
    $migrationDirectory = Join-Path $sqlRoot "migration"
    if (-not (Test-Path -LiteralPath $baselinePath -PathType Leaf)) {
        throw "FoodMate database baseline SQL is missing"
    }
    if (-not (Test-Path -LiteralPath $migrationDirectory -PathType Container)) {
        throw "FoodMate database migration directory is missing"
    }

    $migrationPaths = @(
        Get-ChildItem -LiteralPath $migrationDirectory -Filter "V*.sql" |
            Sort-Object { [int]([regex]::Match($_.Name, '^V(\d+)').Groups[1].Value) } |
            ForEach-Object { $_.FullName }
    )
    $orderedPaths = @($baselinePath) + $migrationPaths
    $sql = [System.Text.StringBuilder]::new()
    foreach ($path in $orderedPaths) {
        [void]$sql.AppendLine((Get-Content -Raw -LiteralPath $path))
    }
    $testTopicConstraints = @'
ALTER TABLE knowledge_index_outbox
    DROP CONSTRAINT chk_knowledge_index_outbox_topic,
    ADD CONSTRAINT chk_knowledge_index_outbox_topic
        CHECK (topic = 'foodmate-it-knowledge-index-v1');
ALTER TABLE knowledge_visibility_outbox
    DROP CONSTRAINT chk_knowledge_visibility_outbox_topic,
    ADD CONSTRAINT chk_knowledge_visibility_outbox_topic
        CHECK (topic = 'foodmate-it-knowledge-visibility-v1');
ALTER TABLE data_purge_tasks
    DROP CONSTRAINT chk_data_purge_task_topic,
    ADD CONSTRAINT chk_data_purge_task_topic
        CHECK ((task_type = 'vector_index') = (topic = 'foodmate-it-knowledge-purge-v1'));
'@
    [void]$sql.AppendLine($testTopicConstraints)

    $output = $sql.ToString() | & docker exec -i $PostgresName psql `
        -v ON_ERROR_STOP=1 -U postgres -d FoodMate 2>&1
    if ($LASTEXITCODE -ne 0) { throw "Temporary PostgreSQL schema migration failed" }
    return $orderedPaths.Count
}

function Ensure-RocketMqTopic([string]$MqAdmin, [string]$Namesrv, [string]$Topic) {
    $current = & docker exec foodmate-rocketmq-broker $MqAdmin topicList -n $Namesrv 2>$null
    if ($LASTEXITCODE -eq 0 -and @($current) -contains $Topic) { return }
    $null = & docker exec foodmate-rocketmq-broker $MqAdmin updateTopic `
        -n $Namesrv -b "127.0.0.1:10911" -t $Topic -r 1 -w 1 -p 6 -a "+message.type=NORMAL" 2>&1
    if ($LASTEXITCODE -ne 0) { throw "RocketMQ test topic creation failed" }
    $current = & docker exec foodmate-rocketmq-broker $MqAdmin topicList -n $Namesrv 2>$null
    if ($LASTEXITCODE -ne 0 -or @($current) -notcontains $Topic) {
        throw "RocketMQ test topic verification failed"
    }
}

function Ensure-RocketMqGroup([string]$MqAdmin, [string]$Namesrv, [string]$Group) {
    $current = & docker exec foodmate-rocketmq-broker $MqAdmin getConsumerConfig -n $Namesrv -g $Group 2>$null
    $currentText = [string]::Join("`n", @($current))
    if ($LASTEXITCODE -eq 0 -and $currentText.Contains($Group)) { return }
    $output = & docker exec foodmate-rocketmq-broker $MqAdmin updateSubGroup `
        -n $Namesrv -b "127.0.0.1:10911" -g $Group -s true -m false -d false -q 1 -w 1 2>&1
    $outputText = [string]::Join("`n", @($output))
    if ($LASTEXITCODE -ne 0 -or $outputText -notmatch "success") {
        throw "RocketMQ test consumer group creation failed"
    }
    $retryTopic = "%RETRY%$Group"
    Ensure-RocketMqTopic $MqAdmin $Namesrv $retryTopic
}

function Reset-RocketMqOffset([string]$MqAdmin, [string]$Namesrv, [string]$Group, [string]$Topic) {
    $output = & docker exec foodmate-rocketmq-broker $MqAdmin resetOffsetByTime `
        -n $Namesrv -g $Group -t $Topic -s now 2>&1
    if ($LASTEXITCODE -ne 0) { throw "RocketMQ test offset reset failed for $Group" }
}

function Wait-Consumer([string]$MqAdmin, [string]$Namesrv, [string]$Group, [int]$Seconds) {
    $deadline = (Get-Date).ToUniversalTime().AddSeconds($Seconds)
    do {
        $output = & docker exec foodmate-rocketmq-broker $MqAdmin consumerConnection `
            -n $Namesrv -g $Group 2>$null
        $text = [string]::Join("`n", @($output))
        if ($LASTEXITCODE -eq 0 -and $text -match "(?m)^#ClientId\s") { return }
        Start-Sleep -Seconds 2
    } while ((Get-Date).ToUniversalTime() -lt $deadline)
    throw "Java test consumer did not become online: $Group"
}

function New-ApiContext {
    $handler = [System.Net.Http.HttpClientHandler]::new()
    $handler.CookieContainer = [System.Net.CookieContainer]::new()
    $client = [System.Net.Http.HttpClient]::new($handler)
    $client.Timeout = [TimeSpan]::FromSeconds(45)
    return [pscustomobject]@{ Handler = $handler; Client = $client }
}

function Invoke-Api(
    [object]$ApiContext,
    [string]$Method,
    [string]$Url,
    [object]$Payload = $null,
    [System.Net.Http.HttpContent]$Content = $null,
    [hashtable]$Headers = @{}
) {
    $request = [System.Net.Http.HttpRequestMessage]::new([System.Net.Http.HttpMethod]::new($Method), $Url)
    try {
        if ($null -ne $Payload) {
            $body = $Payload | ConvertTo-Json -Depth 12 -Compress
            $request.Content = [System.Net.Http.StringContent]::new($body, [Text.Encoding]::UTF8, "application/json")
        } elseif ($null -ne $Content) {
            $request.Content = $Content
        }
        foreach ($header in $Headers.GetEnumerator()) {
            [void]$request.Headers.TryAddWithoutValidation([string]$header.Key, [string]$header.Value)
        }
        $response = $ApiContext.Client.SendAsync($request).GetAwaiter().GetResult()
        try {
            $body = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
            if (-not $response.IsSuccessStatusCode) {
                $code = "HTTP_$([int]$response.StatusCode)"
                try {
                    $json = $body | ConvertFrom-Json
                    $candidate = Get-Field $json.error @("code", "error_code")
                    if (-not [string]::IsNullOrWhiteSpace([string]$candidate)) { $code = [string]$candidate }
                } catch { }
                $path = ([Uri]$Url).AbsolutePath
                throw "$Method $path API request failed: $code"
            }
            if ([string]::IsNullOrWhiteSpace($body)) { return $null }
            return $body | ConvertFrom-Json
        } finally {
            $response.Dispose()
        }
    } finally {
        $request.Dispose()
    }
}

function Get-Csrf([object]$ApiContext, [string]$BaseUrl) {
    $cookies = $ApiContext.Handler.CookieContainer.GetCookies([Uri]$BaseUrl)
    $cookie = $cookies | Where-Object Name -eq "foodmate_csrf" | Select-Object -First 1
    if ($null -eq $cookie) { throw "FoodMate CSRF cookie was not issued" }
    return $cookie.Value
}

function Wait-HttpReady([string]$Url, [int]$Seconds) {
    $client = [System.Net.Http.HttpClient]::new()
    $deadline = (Get-Date).ToUniversalTime().AddSeconds($Seconds)
    try {
        do {
            try {
                $response = $client.GetAsync($Url).GetAwaiter().GetResult()
                try {
                    if ($response.IsSuccessStatusCode) { return }
                } finally {
                    $response.Dispose()
                }
            } catch { }
            Start-Sleep -Seconds 2
        } while ((Get-Date).ToUniversalTime() -lt $deadline)
    } finally {
        $client.Dispose()
    }
    throw "Temporary Java Runtime did not become ready"
}

function Wait-Batch([object]$ApiContext, [string]$BaseUrl, [long]$Id, [int]$Seconds) {
    $deadline = (Get-Date).ToUniversalTime().AddSeconds($Seconds)
    $last = $null
    do {
        $response = Invoke-Api $ApiContext "GET" "$BaseUrl/api/admin/knowledge-upload-batches/$Id"
        $batch = Get-Field $response.data @("batch")
        $job = Get-Field $batch @("job")
        $items = @(Get-Field $batch @("items"))
        $status = [string](Get-Field $job @("status"))
        if ($status -in @("failed", "partial_failed")) { throw "Knowledge import batch ended with status $status" }
        if ($status -eq "completed" -and $items.Count -gt 0) {
            $unindexed = @($items | Where-Object { [string](Get-Field $_ @("index_status", "indexStatus")) -ne "indexed" })
            if ($unindexed.Count -eq 0) { return [pscustomobject]@{ job = $job; items = $items } }
        }
        $last = $status
        Start-Sleep -Seconds 2
    } while ((Get-Date).ToUniversalTime() -lt $deadline)
    throw "Knowledge import batch did not complete: $last"
}

function Get-PublishedOutboxCount([string]$PostgresName, [long]$JobId, [string]$Topic) {
    $sql = "SELECT COUNT(*) FROM knowledge_index_outbox o JOIN knowledge_import_items i ON i.item_id=o.item_id WHERE i.job_id=$JobId AND o.topic='$Topic' AND o.status='published'"
    $output = & docker exec $PostgresName psql -U postgres -d FoodMate -tA -v ON_ERROR_STOP=1 -c $sql 2>&1
    if ($LASTEXITCODE -ne 0) { throw "Could not verify the isolated Knowledge Outbox record" }
    return [int]([string]::Join("", @($output)).Trim())
}

function Wait-Search(
    [object]$ApiContext,
    [string]$BaseUrl,
    [string]$Query,
    [string]$Csrf,
    [long]$ExpectedDocumentId,
    [bool]$ExpectHit,
    [int]$Seconds
) {
    $deadline = (Get-Date).ToUniversalTime().AddSeconds($Seconds)
    $lastCount = -1
    do {
        $response = Invoke-Api $ApiContext "POST" "$BaseUrl/api/knowledge-base/search" `
            @{ query = $Query } $null @{ "X-CSRF-Token" = $Csrf }
        $citations = @(Get-Field $response.data @("citations"))
        $lastCount = $citations.Count
        $matching = @($citations | Where-Object { [long](Get-Field $_ @("document_id", "documentId")) -eq $ExpectedDocumentId })
        if ($ExpectHit -and $matching.Count -gt 0) { return $matching }
        if (-not $ExpectHit -and $citations.Count -eq 0) { return @() }
        Start-Sleep -Seconds 2
    } while ((Get-Date).ToUniversalTime() -lt $deadline)
    throw "Knowledge search visibility did not converge; citations=$lastCount expectedHit=$ExpectHit"
}

function Stop-TemporaryContainer([string]$Name) {
    if (-not $Name.StartsWith($containerPrefix, [StringComparison]::Ordinal)) {
        throw "Refusing to stop a container outside the test prefix"
    }
    $id = & docker inspect --format '{{.Id}}' $Name 2>$null
    if ($LASTEXITCODE -ne 0) { return }
    $null = & docker stop --time 15 $Name 2>&1
    if ($LASTEXITCODE -ne 0) {
        $null = & docker inspect --format '{{.Id}}' $Name 2>$null
        if ($LASTEXITCODE -ne 0) { return }
        throw "Temporary test container did not stop: $Name"
    }
    $null = & docker inspect --format '{{.Id}}' $Name 2>$null
    if ($LASTEXITCODE -ne 0) { return }
    $null = & docker rm $Name 2>&1
    if ($LASTEXITCODE -ne 0) { throw "Temporary test container was not removed: $Name" }
}

function Invoke-MilvusCollectionRequest(
    [ValidateSet("has", "drop")][string]$Operation,
    [string]$CollectionName
) {
    if ($CollectionName -notmatch '^foodmate_knowledge_it_[0-9a-f]{12}$') {
        throw "Refusing to access a collection outside the isolated Knowledge E2E namespace"
    }
    $request = @{
        Uri = "$script:milvusRestUri/v2/vectordb/collections/$Operation"
        Method = "Post"
        ContentType = "application/json"
        Body = (@{ dbName = $script:milvusDatabase; collectionName = $CollectionName } | ConvertTo-Json -Compress)
        TimeoutSec = 30
    }
    if (-not [string]::IsNullOrWhiteSpace($script:milvusToken)) {
        $request.Headers = @{ Authorization = "Bearer $script:milvusToken" }
    }
    try {
        $response = Invoke-RestMethod @request
    } catch {
        throw "Milvus collection $Operation request failed"
    }
    if ($null -eq $response -or [int]$response.code -ne 0) {
        throw "Milvus collection $Operation request returned an error"
    }
    return $response
}

function Assert-MilvusTestCollectionAbsent([string]$CollectionName) {
    $response = Invoke-MilvusCollectionRequest "has" $CollectionName
    if ([bool]$response.data.has) {
        throw "The isolated Knowledge E2E collection already exists"
    }
}

function Remove-MilvusTestCollection([string]$CollectionName) {
    $exists = Invoke-MilvusCollectionRequest "has" $CollectionName
    if ([bool]$exists.data.has) {
        $null = Invoke-MilvusCollectionRequest "drop" $CollectionName
    }
    $remaining = Invoke-MilvusCollectionRequest "has" $CollectionName
    if ([bool]$remaining.data.has) {
        throw "Milvus test collection remains after cleanup"
    }
    $script:report.milvus_collection_cleanup_verified = $true
}

try {
    if (-not (Get-Command docker -ErrorAction SilentlyContinue)) { throw "Docker CLI is required" }
    if (-not (Test-Path -LiteralPath $composeFile -PathType Leaf)) { throw "Docker Compose file is missing" }
    if (-not (Test-Path -LiteralPath $envFile -PathType Leaf)) { throw "Project .env is missing" }

    $null = Invoke-Docker (@("compose") + $composeArgs + @("config", "--quiet")) "Docker Compose configuration is invalid"
    $configOutput = Invoke-Docker (@("compose") + $composeArgs + @("config", "--format", "json")) "Docker Compose configuration could not be read"
    $script:composeConfig = [string]::Join([Environment]::NewLine, $configOutput) | ConvertFrom-Json
    Assert-ContainerHealthy "foodmate"
    Assert-ContainerHealthy "foodmate-rocketmq-broker"
    Assert-ContainerHealthy "foodmate-rocketmq-namesrv"
    if ($VectorBackend -eq "milvus") {
        Assert-ContainerHealthy $milvusContainerName
        $publishedPort = Invoke-Docker @("port", $milvusContainerName, "19530/tcp") "Milvus REST port is unavailable"
        $portMatch = [regex]::Match([string]::Join("`n", $publishedPort), ':(?<port>\d+)(?:\s|$)')
        if (-not $portMatch.Success) { throw "Milvus REST port could not be resolved" }
        $milvusRestUri = "http://127.0.0.1:$($portMatch.Groups["port"].Value)"
        $foodmateEnvironment = Get-Field (Get-Field $script:composeConfig.services @("foodmate")) @("environment")
        $milvusDatabase = [string](Get-Field $foodmateEnvironment @("FOODMATE_RAG_MILVUS_DATABASE"))
        if ([string]::IsNullOrWhiteSpace($milvusDatabase)) { $milvusDatabase = "default" }
        $milvusToken = [string](Get-Field $foodmateEnvironment @("FOODMATE_RAG_MILVUS_TOKEN"))
        if (-not [string]::IsNullOrWhiteSpace($milvusToken)) { [void]$secrets.Add($milvusToken) }
        $configuredCollection = [string](Get-Field $foodmateEnvironment @("FOODMATE_RAG_MILVUS_COLLECTION"))
        if ([string]::Equals($configuredCollection, $milvusCollection, [StringComparison]::OrdinalIgnoreCase)) {
            throw "The isolated Knowledge E2E collection conflicts with the configured collection"
        }
        Assert-MilvusTestCollectionAbsent $milvusCollection
    }

    if (-not $Execute) {
        $report.status = "preflight_passed"
    } else {
        $mutex = [System.Threading.Mutex]::new($false, "Local\FoodMateDeterministicKnowledgeE2E")
        $mutexAcquired = $mutex.WaitOne([TimeSpan]::FromMinutes(2))
        if (-not $mutexAcquired) { throw "Another deterministic Knowledge E2E is still running" }
        if ($VectorBackend -eq "milvus") {
            Assert-MilvusTestCollectionAbsent $milvusCollection
            $milvusCleanupAllowed = $true
        }

        if ($SkipBuild) {
            $stage = "verify_existing_image"
            $null = Invoke-Docker @("image", "inspect", "foodmate-foodmate:latest") "Existing Java Runtime image is missing"
            $report.image = "existing"
        } else {
            $stage = "docker_image_build"
            $null = Invoke-Docker (@("compose") + $composeArgs + @("build", "foodmate")) "Java Runtime image build failed"
            $report.image = "built"
        }
        $networkOutput = Invoke-Docker @("inspect", "foodmate", "--format", '{{json .NetworkSettings.Networks}}') "Could not inspect the FoodMate network"
        $networkMap = [string]::Join("", $networkOutput) | ConvertFrom-Json
        $networkName = @($networkMap.PSObject.Properties.Name | Select-Object -First 1)[0]
        if ([string]::IsNullOrWhiteSpace($networkName)) { throw "FoodMate Docker network is missing" }
        if ($VectorBackend -eq "milvus") {
            $milvusNetworkOutput = Invoke-Docker @("inspect", $milvusContainerName, "--format", '{{json .NetworkSettings.Networks}}') "Could not inspect the Milvus network"
            $milvusNetworkMap = [string]::Join("", $milvusNetworkOutput) | ConvertFrom-Json
            if (@($milvusNetworkMap.PSObject.Properties.Name) -notcontains $networkName) {
                throw "Milvus is not attached to the FoodMate Docker network"
            }
        }

        $postgresImage = Get-Config "postgres" "image"
        $redisImage = Get-Config "redis" "image"
        $minioImage = Get-Config "minio" "image"
        $rocketMqService = Get-Field $script:composeConfig.services @("rocketmq-init")
        $rocketMqEnvironment = Get-Field $rocketMqService @("environment")
        $rocketMqVersion = [string](Get-Field $rocketMqEnvironment @("ROCKETMQ_VERSION"))
        if ([string]::IsNullOrWhiteSpace([string]$rocketMqVersion)) { throw "RocketMQ version is missing from Compose" }
        $mqAdmin = "/home/rocketmq/rocketmq-$rocketMqVersion/bin/mqadmin"
        $namesrv = "foodmate-rocketmq-namesrv:9876"

        $postgresPassword = [Guid]::NewGuid().ToString("N")
        $redisPassword = [Guid]::NewGuid().ToString("N")
        $minioUser = "fmit$suffix"
        $minioPassword = [Guid]::NewGuid().ToString("N") + "Aa1!"
        [void]$secrets.Add($postgresPassword)
        [void]$secrets.Add($redisPassword)
        [void]$secrets.Add($minioPassword)

        $postgresAlias = "$containerPrefix-postgres"
        $redisAlias = "$containerPrefix-redis"
        $minioAlias = "$containerPrefix-minio"
        $null = Invoke-Docker @(
                "run", "--rm", "--detach", "--name", $containerNames.postgres,
                "--network", $networkName, "--network-alias", $postgresAlias,
                "--tmpfs", "/var/lib/postgresql/data:rw,noexec,nosuid,size=512m",
                "--env", "POSTGRES_DB=FoodMate", "--env", "POSTGRES_USER=postgres",
                "--env", "POSTGRES_PASSWORD=$postgresPassword", $postgresImage
            ) "Temporary PostgreSQL could not start"
        Wait-Container $containerNames.postgres {
            if ((Get-ContainerHealth $containerNames.postgres) -ne "running") { return $false }
            $null = & docker exec $containerNames.postgres pg_isready -U postgres -d FoodMate 2>$null
            return $LASTEXITCODE -eq 0
        } 90
        $stage = "database_migration"
        $report.database_migrations_applied = Initialize-TemporaryDatabase $containerNames.postgres

        $null = Invoke-Docker @(
                "run", "--rm", "--detach", "--name", $containerNames.redis,
                "--network", $networkName, "--network-alias", $redisAlias,
                "--tmpfs", "/data:rw,noexec,nosuid,size=64m",
                $redisImage, "redis-server", "--save", "", "--appendonly", "no", "--requirepass", $redisPassword
            ) "Temporary Redis could not start"
        Wait-Container $containerNames.redis { (& docker exec $containerNames.redis redis-cli -a $redisPassword ping 2>$null) -contains "PONG" } 60

        $null = Invoke-Docker @(
                "run", "--rm", "--detach", "--name", $containerNames.minio,
                "--network", $networkName, "--network-alias", $minioAlias,
                "--health-cmd", "curl -fsS http://localhost:9000/minio/health/ready || exit 1",
                "--health-interval", "2s", "--health-timeout", "3s", "--health-retries", "30",
                "--tmpfs", "/data:rw,noexec,nosuid,size=512m",
                "--env", "MINIO_ROOT_USER=$minioUser", "--env", "MINIO_ROOT_PASSWORD=$minioPassword",
                $minioImage, "server", "/data", "--console-address", ":9001"
            ) "Temporary MinIO could not start"
        Wait-Container $containerNames.minio { (Get-ContainerHealth $containerNames.minio) -eq "healthy" } 60
        $stage = "minio_bucket"
        Ensure-MinioBucket $containerNames.minio "foodmate-knowledge-it" $minioUser $minioPassword

        $stage = "rocketmq_topology"
        $eventDlqTopic = "%DLQ%$($groups.agentEvent)"
        $eventDlqGroup = "$($groups.agentEvent)-dlq"
        $topology = @(
            [pscustomobject]@{ Topic = $topics.agentCommand; Group = $groups.agentCommand },
            [pscustomobject]@{ Topic = $topics.agentEvent; Group = $groups.agentEvent },
            [pscustomobject]@{ Topic = $topics.agentProposal; Group = $groups.agentProposal },
            [pscustomobject]@{ Topic = $topics.agentResult; Group = $groups.agentResult },
            [pscustomobject]@{ Topic = $topics.knowledgeIndex; Group = $groups.knowledgeIndex },
            [pscustomobject]@{ Topic = $topics.knowledgeIndexResult; Group = $groups.knowledgeIndexResult },
            [pscustomobject]@{ Topic = $topics.knowledgeVisibility; Group = $groups.knowledgeVisibility },
            [pscustomobject]@{ Topic = $topics.knowledgePurge; Group = $groups.knowledgePurge },
            [pscustomobject]@{ Topic = $topics.knowledgePurgeResult; Group = $groups.knowledgePurgeResult },
            [pscustomobject]@{ Topic = $eventDlqTopic; Group = $eventDlqGroup }
        )
        foreach ($channel in $topology) {
            Ensure-RocketMqTopic $mqAdmin $namesrv $channel.Topic
            Ensure-RocketMqGroup $mqAdmin $namesrv $channel.Group
            Reset-RocketMqOffset $mqAdmin $namesrv $channel.Group $channel.Topic
        }
        Ensure-RocketMqTopic $mqAdmin $namesrv "%RETRY%$($groups.agentEvent)"

        $portListener = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback, 0)
        $portListener.Start()
        $port = ([System.Net.IPEndPoint]$portListener.LocalEndpoint).Port
        $portListener.Stop()
        $baseUrl = "http://127.0.0.1:$port"
        $appEnvironment = [ordered]@{
            DB_URL = "jdbc:postgresql://$($postgresAlias):5432/FoodMate"
            DB_USERNAME = "postgres"
            DB_PASSWORD = $postgresPassword
            REDIS_URL = "redis://:$redisPassword@$redisAlias`:6379"
            MINIO_ENDPOINT = "http://$minioAlias`:9000"
            MINIO_ACCESS_KEY = $minioUser
            MINIO_SECRET_KEY = $minioPassword
            MINIO_BUCKET = "foodmate-knowledge-it"
            FOODMATE_COOKIE_SECURE = "false"
            FOODMATE_AGENT_TRANSPORT = "rocketmq"
            FOODMATE_AGENT_ADMISSION_ENABLED = "false"
            FOODMATE_JAVA_RUNTIME_ENABLED = "false"
            FOODMATE_KNOWLEDGE_JAVA_ENABLED = "true"
            FOODMATE_RETENTION_EXECUTION_ENABLED = "false"
            RUNTIME_SERVICE_JWT_ENABLED = "false"
            FOODMATE_ROCKETMQ_NAMESRV_ADDR = $namesrv
            FOODMATE_ROCKETMQ_PRODUCER_GROUP_JAVA = "foodmate-java-agent-it-producer-v1"
            FOODMATE_ROCKETMQ_TOPIC_AGENT_COMMAND = $topics.agentCommand
            FOODMATE_ROCKETMQ_TOPIC_AGENT_EVENT = $topics.agentEvent
            FOODMATE_ROCKETMQ_TOPIC_AGENT_PROPOSAL = $topics.agentProposal
            FOODMATE_ROCKETMQ_TOPIC_AGENT_RESULT = $topics.agentResult
            FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_AGENT_COMMAND = $groups.agentCommand
            FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_AGENT_EVENT = $groups.agentEvent
            FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_AGENT_PROPOSAL = $groups.agentProposal
            FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_AGENT_RESULT = $groups.agentResult
            FOODMATE_ROCKETMQ_TOPIC_KNOWLEDGE_INDEX = $topics.knowledgeIndex
            FOODMATE_ROCKETMQ_TOPIC_KNOWLEDGE_INDEX_RESULT = $topics.knowledgeIndexResult
            FOODMATE_ROCKETMQ_TOPIC_KNOWLEDGE_VISIBILITY = $topics.knowledgeVisibility
            FOODMATE_ROCKETMQ_TOPIC_KNOWLEDGE_PURGE = $topics.knowledgePurge
            FOODMATE_ROCKETMQ_TOPIC_KNOWLEDGE_PURGE_RESULT = $topics.knowledgePurgeResult
            FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_KNOWLEDGE_INDEX = $groups.knowledgeIndex
            FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_KNOWLEDGE_INDEX_RESULT = $groups.knowledgeIndexResult
            FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_KNOWLEDGE_VISIBILITY = $groups.knowledgeVisibility
            FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_KNOWLEDGE_PURGE = $groups.knowledgePurge
            FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_KNOWLEDGE_PURGE_RESULT = $groups.knowledgePurgeResult
            FOODMATE_MODEL_HTTP_ENABLED = "false"
            FOODMATE_MODEL_PROVIDER_CLOUD_PRIMARY_API_KEY = ""
            FOODMATE_MODEL_PROVIDER_CLOUD_PRIMARY_EMBEDDING_API_KEY = ""
            FOODMATE_MODEL_PROVIDER_CLOUD_PRIMARY_BASE_URL = ""
            FOODMATE_MODEL_PROVIDER_CLOUD_PRIMARY_EMBEDDING_BASE_URL = ""
            FOODMATE_RAG_EMBEDDING_API_KEY = ""
            FOODMATE_RAG_EMBEDDING_BASE_URL = ""
            FOODMATE_RUNTIME_MODEL_ENABLED = "false"
            FOODMATE_DOCKER_PAID_EXECUTION_ENABLED = "false"
            FOODMATE_MODEL_GOVERNANCE_DEFAULT_PROVIDER = "deterministic"
            FOODMATE_MODEL_GOVERNANCE_DEFAULT_MODEL = "deterministic-local-v1"
            FOODMATE_MODEL_GOVERNANCE_DEFAULT_EMBEDDING_PROVIDER = "deterministic"
            FOODMATE_MODEL_GOVERNANCE_DEFAULT_EMBEDDING_MODEL = "deterministic-local-v1"
            FOODMATE_MODEL_GOVERNANCE_ROUTE_VERSION = "knowledge-it-v1"
            FOODMATE_MODEL_GOVERNANCE_PRICE_VERSION = "knowledge-it-v1"
            FOODMATE_MODEL_GOVERNANCE_BUDGET_POLICY_VERSION = "knowledge-it-v1"
            FOODMATE_MODEL_GOVERNANCE_INPUT_PRICE_PER_MILLION = "0"
            FOODMATE_MODEL_GOVERNANCE_OUTPUT_PRICE_PER_MILLION = "0"
            FOODMATE_RAG_MODE = "local"
            FOODMATE_RAG_JAVA_INDEX_BACKEND = $VectorBackend
            FOODMATE_RAG_EMBEDDING_PROVIDER = "deterministic"
            FOODMATE_RAG_EMBEDDING_MODEL = "deterministic-local-v1"
            FOODMATE_RAG_EMBEDDING_DIMENSIONS = "64"
            FOODMATE_RAG_DETERMINISTIC_DIMENSION = "64"
            FOODMATE_RAG_NUTRITION_INDEX_BACKEND = "disabled"
            FOODMATE_RAG_BATCH_COST_LIMIT = "0"
        }
        if ($VectorBackend -eq "milvus") {
            $appEnvironment.FOODMATE_RAG_MILVUS_URI = "http://milvus:19530"
            $appEnvironment.FOODMATE_RAG_MILVUS_DATABASE = $milvusDatabase
            $appEnvironment.FOODMATE_RAG_MILVUS_TOKEN = $milvusToken
            $appEnvironment.FOODMATE_RAG_MILVUS_COLLECTION = $milvusCollection
        }
        $runArgs = @("compose") + $composeArgs + @(
            "run", "--detach", "--no-deps", "--name", $containerNames.app,
            "--publish", "127.0.0.1:$port`:8080"
        )
        foreach ($entry in $appEnvironment.GetEnumerator()) {
            $runArgs += @("-e", "$($entry.Key)=$($entry.Value)")
        }
        $runArgs += "foodmate"
        $stage = "java_runtime_start"
        $null = Invoke-Docker $runArgs "Isolated Java Knowledge Runtime could not start"
        Wait-HttpReady "$baseUrl/actuator/health/readiness" 180
        foreach ($group in @(
                $groups.agentEvent,
                $groups.agentProposal,
                $groups.knowledgeIndex,
                $groups.knowledgeIndexResult,
                $groups.knowledgeVisibility,
                $groups.knowledgePurge,
                $groups.knowledgePurgeResult,
                $eventDlqGroup
            )) {
            Wait-Consumer $mqAdmin $namesrv $group 60
        }

        $context = New-ApiContext
        $username = "knowledge_it_$suffix"
        $password = "${suffix}Aa1!" + [Guid]::NewGuid().ToString("N")
        [void]$secrets.Add($password)
        $stage = "register"
        $register = Invoke-Api $context "POST" "$baseUrl/api/auth/register" `
            @{ username = $username; email = "$username@example.com"; password = $password; nickname = "Knowledge IT" }
        $registeredId = [long](Get-Field $register.data @("user_id", "userId"))
        if ($registeredId -le 0) { throw "Temporary admin user registration did not return an ID" }
        $promoted = & docker exec $containerNames.postgres psql -U postgres -d FoodMate -tA -q `
            -v ON_ERROR_STOP=1 -c "UPDATE public.users SET role='admin' WHERE user_id=$registeredId RETURNING user_id" 2>&1
        if ($LASTEXITCODE -ne 0 -or [string]::Join("", @($promoted)).Trim() -ne [string]$registeredId) {
            $promotedOutput = [string]::Join(" ", @($promoted)).Trim()
            throw "Temporary admin role setup failed: $promotedOutput"
        }
        $stage = "login"
        [void](Invoke-Api $context "POST" "$baseUrl/api/auth/login" `
            @{ username_or_email = $username; password = $password })
        $csrf = Get-Csrf $context $baseUrl

        $phrase = "FoodMate deterministic knowledge $suffix"
        $query = "$phrase recommends balanced meals with tofu, eggs, beans, protein, vegetables, and whole grains."
        $document = "# $phrase`n`n$query`n"
        $multipart = [System.Net.Http.MultipartFormDataContent]::new()
        try {
            $fields = [ordered]@{
                source_type = "admin_upload"
                source_name = "FoodMate deterministic Knowledge E2E"
                source_version = "it-$suffix"
                license_notice = "Temporary local integration test content"
                idempotency_key = "knowledge-it-$suffix"
            }
            foreach ($field in $fields.GetEnumerator()) {
                $part = [System.Net.Http.StringContent]::new([string]$field.Value, [Text.Encoding]::UTF8)
                [void]$multipart.Add($part, [string]$field.Key)
            }
            $filePart = [System.Net.Http.ByteArrayContent]::new([Text.Encoding]::UTF8.GetBytes($document))
            $filePart.Headers.ContentType = [System.Net.Http.Headers.MediaTypeHeaderValue]::Parse("text/markdown")
            [void]$multipart.Add($filePart, "files", "knowledge-it.md")
            $stage = "upload_batch"
            $upload = Invoke-Api $context "POST" "$baseUrl/api/admin/knowledge-documents/upload-batches" `
                $null $multipart @{ "X-CSRF-Token" = $csrf; "Idempotency-Key" = $fields.idempotency_key }
        } finally {
            $multipart.Dispose()
        }
        $batchId = [long](Get-Field $upload.data @("batch_id", "batchId"))
        if ($batchId -le 0) { throw "Knowledge upload did not return a batch ID" }
        $report.batch_id = $batchId

        $stage = "await_index_result"
        $batch = Wait-Batch $context $baseUrl $batchId $TimeoutSeconds
        $report.batch_status = [string](Get-Field $batch.job @("status"))
        $documentId = [long](Get-Field $batch.items[0] @("document_id", "documentId"))
        if ($documentId -le 0) { throw "Indexed Knowledge item did not return a document ID" }
        $report.document_id = $documentId
        $stage = "verify_outbox"
        $outboxCount = Get-PublishedOutboxCount $containerNames.postgres $batchId $topics.knowledgeIndex
        if ($outboxCount -lt 1) { throw "Knowledge Index Outbox did not reach published state" }
        $report.outbox_published = $true

        $headers = @{ "X-CSRF-Token" = $csrf }
        $stage = "publish_document"
        [void](Invoke-Api $context "POST" "$baseUrl/api/admin/knowledge-documents/$documentId/publish" $null $null $headers)
        $stage = "verify_public_search"
        $citations = Wait-Search $context $baseUrl $query $csrf $documentId $true $TimeoutSeconds
        if ($citations.Count -eq 0) { throw "Published Knowledge document was not returned by public search" }
        $report.search_published = $true

        $stage = "disable_document"
        [void](Invoke-Api $context "POST" "$baseUrl/api/admin/knowledge-documents/$documentId/disable" $null $null $headers)
        $stage = "verify_disabled_search"
        [void](Wait-Search $context $baseUrl $query $csrf $documentId $false $TimeoutSeconds)
        $report.visibility_disabled = $true
        $stage = "delete_document"
        [void](Invoke-Api $context "POST" "$baseUrl/api/admin/knowledge-documents/$documentId/delete" $null $null $headers)
        $documentDeleted = $true
        $report.status = "passed"
    }
} catch {
    $report.status = "failed"
    $report.stage = $stage
    $diagnostic = Get-ContainerFailureDiagnostic $containerNames.app
    if ($null -ne $diagnostic) {
        $report.failure_type = $diagnostic.failure_type
        $report.failure_component = $diagnostic.failure_component
        $detail = [string]$diagnostic.failure_detail
        foreach ($secret in $secrets) {
            if (-not [string]::IsNullOrWhiteSpace($secret)) { $detail = $detail.Replace($secret, "[redacted]") }
        }
        $detail = [regex]::Replace($detail, "(?i)(password|api[_ -]?key|authorization|token)\s*[:=]\s*\S+", '$1=[redacted]')
        $detail = [regex]::Replace($detail, "\s+", " ").Trim()
        if ($detail.Length -gt 512) { $detail = $detail.Substring(0, 512) }
        $report.failure_detail = if ([string]::IsNullOrWhiteSpace($detail)) { $null } else { $detail }
        $report.database_sql_state = $diagnostic.database_sql_state
    }
    $message = [string]$_.Exception.Message
    foreach ($secret in $secrets) {
        if (-not [string]::IsNullOrWhiteSpace($secret)) { $message = $message.Replace($secret, "[redacted]") }
    }
    $message = [regex]::Replace($message, "(?i)(password|api[_ -]?key|authorization|token)\s*[:=]\s*\S+", '$1=[redacted]')
    $message = [regex]::Replace($message, "\s+", " ").Trim()
    if ($message.Length -gt 256) { $message = $message.Substring(0, 256) }
    $report.error_summary = $message
} finally {
    if ($null -ne $context) {
        if ($documentId -gt 0 -and -not $documentDeleted -and -not [string]::IsNullOrWhiteSpace($csrf)) {
            try {
                $null = Invoke-Api $context "POST" "http://127.0.0.1:$port/api/admin/knowledge-documents/$documentId/delete" `
                    $null $null @{ "X-CSRF-Token" = $csrf }
            } catch { $report.cleanup_errors += "temporary document delete request did not complete" }
        }
        $context.Client.Dispose()
    }
    $appContainerStopped = $false
    try {
        Stop-TemporaryContainer $containerNames.app
        $null = & docker inspect --format '{{.Id}}' $containerNames.app 2>$null
        $appContainerStopped = $LASTEXITCODE -ne 0
        if (-not $appContainerStopped) { throw "Temporary Java Runtime container remains after cleanup" }
    } catch {
        $report.cleanup_errors += "temporary service cleanup failed: $($containerNames.app)"
    }
    if ($VectorBackend -eq "milvus" -and $milvusCleanupAllowed) {
        if ($appContainerStopped) {
            try { Remove-MilvusTestCollection $milvusCollection } catch { $report.cleanup_errors += "Milvus test collection cleanup failed" }
        } else {
            $report.cleanup_errors += "Milvus test collection cleanup skipped because the Java test container did not stop"
        }
    }
    foreach ($name in @($containerNames.minio, $containerNames.redis, $containerNames.postgres)) {
        try { Stop-TemporaryContainer $name } catch { $report.cleanup_errors += "temporary service cleanup failed: $name" }
    }
    if ($mutexAcquired -and $null -ne $mutex) { $mutex.ReleaseMutex() }
    if ($null -ne $mutex) { $mutex.Dispose() }
}

$report.cleanup_errors = @($report.cleanup_errors)
Write-Output ($report | ConvertTo-Json -Depth 12)
if ($report.status -eq "failed") { exit 1 }
