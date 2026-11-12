$ErrorActionPreference = "Stop"
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "../..")).Path
$scriptPath = Join-Path $repoRoot "script/local/deterministic-agent-e2e.ps1"
$scriptText = Get-Content -Raw -LiteralPath $scriptPath

if ($scriptText -notmatch 'FOODMATE_DOCKER_MODEL_GOVERNANCE_DEFAULT_PROVIDER"\s*=\s*"deterministic"') {
    throw "deterministic Agent E2E must select the Compose model governance default provider"
}
if ($scriptText -notmatch 'FOODMATE_DOCKER_MODEL_HTTP_ENABLED"\s*=\s*"false"') {
    throw "deterministic Agent E2E must disable HTTP model requests"
}
if ($scriptText -notmatch 'Reset-E2eRocketMqConsumerOffsets') {
    throw "deterministic Agent E2E must advance its isolated consumer groups before startup"
}
if ($scriptText -notmatch '\$prompt\s*=\s*"1 \+ 1"') {
    throw "deterministic Agent E2E must use a non-mutating calculator task"
}
if ($scriptText -notmatch 'FOODMATE_DOCKER_PAID_EXECUTION_ENABLED') { throw "deterministic Agent E2E must explicitly disable paid execution" }
if ($scriptText -notmatch '\[switch\]\$EnableDeterministicModel' -or
    $scriptText -notmatch '\$values\["FOODMATE_DOCKER_RUNTIME_MODEL_ENABLED"\]\s*=\s*"true"') {
    throw "deterministic Agent E2E must expose an opt-in deterministic Runtime model mode"
}
if ($scriptText -notmatch 'FOODMATE_DOCKER_MODEL_HTTP_ENABLED"\s*=\s*"false"' -or
    $scriptText -notmatch 'FOODMATE_DOCKER_MODEL_GOVERNANCE_INPUT_PRICE_PER_MILLION"\s*=\s*"0"' -or
    $scriptText -notmatch 'FOODMATE_DOCKER_MODEL_GOVERNANCE_OUTPUT_PRICE_PER_MILLION"\s*=\s*"0"') {
    throw "deterministic Runtime model E2E must disable HTTP calls and model costs"
}
if ($scriptText -notmatch 'run\.model_usage' -or
    $scriptText -notmatch 'planner.*composer.*eval' -or
    $scriptText -notmatch 'persisted_model_usage_event_count' -or
    $scriptText -notmatch 'model_usage_logs' -or
    $scriptText -notmatch 'persisted_model_usage_log_count') {
    throw "deterministic Runtime model E2E must verify usage events, persistence and audit rows"
}
if ($scriptText -notmatch 'api/auth/register') { throw "deterministic Agent E2E must create an isolated account" }
if ($scriptText -notmatch 'api/chat/runs') { throw "deterministic Agent E2E must use the real ChatRun creation API" }
if ($scriptText -notmatch 'api/agent-runs/.*/stream') { throw "deterministic Agent E2E must use the persisted AgentRun SSE API" }
if ($scriptText -notmatch 'Last-Event-ID') { throw "deterministic Agent E2E must verify SSE cursor replay" }
if ($scriptText -notmatch 'run.completed') { throw "deterministic Agent E2E must assert the successful terminal event" }
if ($scriptText -notmatch 'api/sessions/.+DELETE|api/sessions/\$\(') { throw "deterministic Agent E2E must retain session cleanup" }
if ($scriptText -notmatch 'Wait-RocketMqInit') { throw "deterministic Agent E2E must wait for RocketMQ initialization" }
if ($scriptText -notmatch 'Ensure-JavaRuntimeStarted') { throw "deterministic Agent E2E must verify Java Runtime startup" }
if ($scriptText -notmatch 'Wait-JavaRuntimeConsumers') { throw "deterministic Agent E2E must wait for its isolated RocketMQ consumers to connect" }
if ($scriptText -notmatch 'docker start foodmate') { throw "deterministic Agent E2E must start a created Java Runtime container" }
if ($scriptText -match '(?i)ExecutePaid|API_KEY|password\s*=\s*Read-Host|Start-Job|ForEach-Object.*parallel|WarmupSeconds|SteadySeconds|reboot|acknowledge[-_ ]?loss') {
    throw "deterministic Agent E2E must stay local, bounded and free of credential/pressure-test behavior"
}
$startRuntime = [regex]::Match($scriptText, '(?ms)^function Start-JavaRuntime\(.*?^\}')
if (-not $startRuntime.Success) { throw "deterministic Agent E2E must define Start-JavaRuntime" }
$startDependencies = $startRuntime.Value.IndexOf('up -d postgres redis minio rocketmq-init')
$resetOffsets = $startRuntime.Value.IndexOf('Reset-E2eRocketMqConsumerOffsets')
$startApplication = $startRuntime.Value.IndexOf('--force-recreate --no-deps foodmate')
if ($startDependencies -lt 0 -or $resetOffsets -lt $startDependencies -or $startApplication -lt $resetOffsets) {
    throw "E2E consumer offsets must be reset after RocketMQ initialization and before Java Runtime starts"
}
$httpReady = $scriptText.IndexOf('Wait-HttpReady "Java"')
$consumerReady = $scriptText.LastIndexOf('Wait-JavaRuntimeConsumers')
$registerAccount = $scriptText.IndexOf('api/auth/register')
if ($httpReady -lt 0 -or $consumerReady -lt $httpReady -or $registerAccount -lt $consumerReady) {
    throw "E2E must wait for all isolated RocketMQ consumers before creating its account and run"
}

$composeText = Get-Content -Raw -LiteralPath (Join-Path $repoRoot "docker/compose.yml")
foreach ($key in @(
        "FOODMATE_ROCKETMQ_TOPIC_AGENT_EVENT",
        "FOODMATE_ROCKETMQ_TOPIC_AGENT_PROPOSAL",
        "FOODMATE_ROCKETMQ_TOPIC_AGENT_COMMAND",
        "FOODMATE_ROCKETMQ_TOPIC_AGENT_RESULT",
        "FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_AGENT_EVENT",
        "FOODMATE_ROCKETMQ_CONSUMER_GROUP_JAVA_AGENT_PROPOSAL")) {
    if ([regex]::Matches($composeText, [regex]::Escape($key)).Count -lt 2) {
        throw "Foodmate Compose must pass $key to both RocketMQ initialization and Java Runtime"
    }
}

$topicScriptPath = Join-Path $repoRoot "docker/rocketmq/init-topics.sh"
$topicScriptText = Get-Content -Raw -LiteralPath $topicScriptPath
if ($topicScriptText -notmatch 'getConsumerConfig') { throw "RocketMQ initialization must check existing consumer groups before updating them" }
if ($topicScriptText -notmatch 'Consumer group') { throw "RocketMQ initialization must document the idempotent group path" }
$ensureTopic = [regex]::Match($topicScriptText, '(?ms)^ensure_topic\(\)\s*\{.*?^\}')
if (-not $ensureTopic.Success) { throw "RocketMQ initialization must define ensure_topic" }
$existingTopicCheck = $ensureTopic.Value.IndexOf('if topic_exists "$topic"')
$createTopic = $ensureTopic.Value.IndexOf('updateTopic')
$createdTopicWait = $ensureTopic.Value.LastIndexOf('wait_for_topic "$topic"')
if ($existingTopicCheck -lt 0 -or $createTopic -lt $existingTopicCheck -or $createdTopicWait -lt $createTopic) {
    throw "RocketMQ initialization must check once before create and poll only after create"
}

Write-Output "deterministic_agent_e2e_contract=passed"
