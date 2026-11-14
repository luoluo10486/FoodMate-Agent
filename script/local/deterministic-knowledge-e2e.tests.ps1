$ErrorActionPreference = "Stop"
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "../..")).Path
$scriptPath = Join-Path $repoRoot "script/local/deterministic-knowledge-e2e.ps1"
$applicationPath = Join-Path $repoRoot "foodmate-bootstrap/src/main/resources/application.yml"
$composePath = Join-Path $repoRoot "docker/compose.yml"
$scriptText = Get-Content -Raw -LiteralPath $scriptPath
$applicationText = Get-Content -Raw -LiteralPath $applicationPath
$composeText = Get-Content -Raw -LiteralPath $composePath
$tokens = $null
$parseErrors = $null
[System.Management.Automation.Language.Parser]::ParseFile($scriptPath, [ref]$tokens, [ref]$parseErrors) | Out-Null

if ($parseErrors.Count -gt 0) { throw "Deterministic Knowledge E2E script has PowerShell syntax errors" }
if ($scriptText -notmatch '\[switch\]\$Execute') { throw "E2E execution must require an explicit switch" }
if ($scriptText -notmatch '\[switch\]\$SkipBuild') { throw "E2E must allow reusing a prebuilt Java image" }
if ($scriptText -notmatch '\[ValidateSet\("memory", "milvus"\)\]' -or $scriptText -notmatch '\$VectorBackend\s*=\s*"memory"') {
    throw "Knowledge E2E must default to memory and allow explicit Milvus execution"
}
if ($scriptText -notmatch '\$milvusCollection\s*=\s*"foodmate_knowledge_it_\$suffix"') {
    throw "Milvus Knowledge E2E must use a unique collection"
}
if ($scriptText -notmatch 'foodmate-it-knowledge-index-v1') { throw "Knowledge E2E must use an isolated index topic" }
if ($scriptText -notmatch 'foodmate-java-knowledge-index-it-v1') { throw "Knowledge E2E must use an isolated index consumer group" }
if ($scriptText -notmatch 'DB_URL\s*=\s*"jdbc:postgresql://\$\(\$postgresAlias\):5432/FoodMate"') {
    throw "Knowledge E2E must interpolate the temporary PostgreSQL network alias"
}
if ($scriptText -notmatch 'FOODMATE_RAG_EMBEDDING_PROVIDER\s*=\s*"deterministic"') { throw "Knowledge E2E must use deterministic embeddings" }
if ($scriptText -notmatch 'FOODMATE_RAG_JAVA_INDEX_BACKEND\s*=\s*\$VectorBackend') {
    throw "Knowledge E2E must apply the selected vector backend"
}
if ($scriptText -notmatch 'FOODMATE_RAG_MILVUS_COLLECTION\s*=\s*\$milvusCollection' -or
    $scriptText -notmatch 'Remove-MilvusTestCollection\s+\$milvusCollection') {
    throw "Milvus Knowledge E2E must isolate and remove its test collection"
}
if ($scriptText -notmatch 'FOODMATE_MODEL_HTTP_ENABLED\s*=\s*"false"') { throw "Knowledge E2E must disable HTTP model calls" }
if ($scriptText -notmatch 'FOODMATE_MODEL_PROVIDER_CLOUD_PRIMARY_API_KEY\s*=\s*""') { throw "Knowledge E2E must clear chat model credentials" }
if ($scriptText -notmatch 'FOODMATE_MODEL_PROVIDER_CLOUD_PRIMARY_EMBEDDING_API_KEY\s*=\s*""') { throw "Knowledge E2E must clear embedding model credentials" }
if ($scriptText -notmatch 'FOODMATE_MODEL_PROVIDER_CLOUD_PRIMARY_BASE_URL\s*=\s*""') { throw "Knowledge E2E must clear chat model base URL" }
if ($scriptText -notmatch 'FOODMATE_MODEL_PROVIDER_CLOUD_PRIMARY_EMBEDDING_BASE_URL\s*=\s*""') { throw "Knowledge E2E must clear embedding model base URL" }
if ($scriptText -notmatch 'FOODMATE_RAG_EMBEDDING_API_KEY\s*=\s*""') { throw "Knowledge E2E must clear RAG embedding credentials" }
if ($scriptText -notmatch 'FOODMATE_RAG_EMBEDDING_BASE_URL\s*=\s*""') { throw "Knowledge E2E must clear RAG embedding base URL" }
if ($scriptText -notmatch '\$minioUser\s*=\s*"fmit\$suffix"') { throw "Knowledge E2E MinIO root user must stay within MinIO's 20 character limit" }
if ($scriptText -notmatch 'minio/health/ready') { throw "Knowledge E2E must wait for MinIO readiness before upload" }
if ($scriptText -notmatch 'Ensure-MinioBucket\s+\$containerNames\.minio') { throw "Knowledge E2E must initialize its isolated MinIO bucket" }
if ($scriptText -notmatch 'x-amz-content-sha256') { throw "Knowledge E2E MinIO bucket request must sign the payload hash" }
if ($scriptText -notmatch '\$stage\s*=\s*"minio_bucket"') { throw "Knowledge E2E must report the MinIO bucket stage" }
if ($scriptText -match '\$host\s*=') { throw "Knowledge E2E must not overwrite PowerShell's read-only Host variable" }
if ($scriptText -notmatch 'FOODMATE_MODEL_GOVERNANCE_INPUT_PRICE_PER_MILLION\s*=\s*"0"') { throw "Knowledge E2E must set zero model input cost" }
if ($scriptText -notmatch 'FOODMATE_MODEL_GOVERNANCE_OUTPUT_PRICE_PER_MILLION\s*=\s*"0"') { throw "Knowledge E2E must set zero model output cost" }
if ($scriptText -notmatch 'tmpfs') { throw "Knowledge E2E temporary infrastructure must not use named data volumes" }
if ($scriptText -notmatch 'baseline/V1__init_core_schema\.sql') { throw "Knowledge E2E must apply the isolated database baseline" }
if ($scriptText -notmatch 'migrationDirectory' -or $scriptText -notmatch 'Initialize-TemporaryDatabase \$containerNames\.postgres') {
    throw "Knowledge E2E must apply ordered migrations to the temporary PostgreSQL container"
}
if ($scriptText -notmatch 'chk_knowledge_index_outbox_topic' -or
    $scriptText -notmatch 'foodmate-it-knowledge-index-v1' -or
    $scriptText -notmatch 'chk_knowledge_visibility_outbox_topic' -or
    $scriptText -notmatch 'chk_data_purge_task_topic') {
    throw "Knowledge E2E must permit isolated RocketMQ topics only in its temporary database"
}
if ($scriptText -notmatch 'knowledge-documents/upload-batches') { throw "Knowledge E2E must use the management upload API" }
if ($scriptText -notmatch 'Get-PublishedOutboxCount') { throw "Knowledge E2E must verify PostgreSQL Outbox publication" }
if ($scriptText -notmatch 'psql -U postgres -d FoodMate -tA -q `\s+-v ON_ERROR_STOP=1') {
    throw "Knowledge E2E must keep admin promotion output deterministic"
}
if ($scriptText -notmatch '"run", "--detach", "--no-deps", "--name", \$containerNames\.app') {
    throw "Knowledge E2E must retain the Java container long enough to read failure logs"
}
if ($scriptText -notmatch 'docker rm \$Name') { throw "Knowledge E2E must remove retained temporary containers during cleanup" }
if ($scriptText -notmatch 'failure_detail\s*=\s*\$null') { throw "Knowledge E2E must report a sanitized connection failure detail" }
if ($scriptText -notmatch 'knowledge-index-result') { throw "Knowledge E2E must isolate the index result channel" }
if ($scriptText -notmatch 'Wait-Search') { throw "Knowledge E2E must verify public retrieval" }
if ($scriptText -notmatch 'Get-Field \$_ @\("index_status", "indexStatus"\)') {
    throw "Knowledge E2E must read the index status from nested API views"
}
if ($scriptText -match 'docker\s+(stop|rm)\s+foodmate\b|docker\s+(stop|rm)\s+foodmate-milvus\b|force-recreate\s+foodmate|factory reset|remove-orphans') {
    throw "Knowledge E2E must not stop, recreate, or remove shared project services"
}
if ($applicationText -notmatch 'result-topic:\s*\$\{FOODMATE_ROCKETMQ_TOPIC_KNOWLEDGE_INDEX_RESULT:') {
    throw "Knowledge result publisher and consumer must share the Compose result topic"
}
if ($applicationText -notmatch 'java-result-consumer-group:\s*\$\{FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_KNOWLEDGE_INDEX_RESULT:') {
    throw "Knowledge result consumer must share the Compose result group"
}
if ($applicationText -notmatch 'FOODMATE_ROCKETMQ_TOPIC_KNOWLEDGE_PURGE_RESULT') {
    throw "Retention result topic must be configurable"
}
if ($composeText -notmatch 'FOODMATE_ROCKETMQ_TOPIC_KNOWLEDGE_PURGE:') {
    throw "Compose must pass the Knowledge purge topic to Java Runtime"
}
if ($composeText -notmatch 'FOODMATE_ROCKETMQ_TOPIC_KNOWLEDGE_PURGE_RESULT:') {
    throw "Compose must pass the Knowledge purge result topic to Java Runtime"
}

Write-Output "deterministic_knowledge_e2e_contract=passed"
