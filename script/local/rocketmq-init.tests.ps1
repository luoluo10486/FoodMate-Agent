$ErrorActionPreference = "Stop"
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "../..")).Path
$scriptText = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $repoRoot "docker/rocketmq/init-topics.sh")
$composeText = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $repoRoot "docker/compose.yml")
$envExampleText = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $repoRoot "docker/.env.example")

if ($scriptText -notmatch '^#!/bin/sh') {
    throw "RocketMQ initialization must remain executable by POSIX sh"
}
foreach ($token in @(
        'ROCKETMQ_INIT_TIMEOUT_SECONDS',
        'ROCKETMQ_MQADMIN_TIMEOUT_SECONDS',
        'ROCKETMQ_MQADMIN_READ_TIMEOUT_SECONDS',
        'ROCKETMQ_MQADMIN_KILL_GRACE_SECONDS',
        'ROCKETMQ_TOPIC_VISIBILITY_ATTEMPTS',
        'ROCKETMQ_BROKER_READY_ATTEMPTS'
    )) {
    if ($scriptText -notmatch [regex]::Escape($token)) {
        throw "RocketMQ initialization is missing bounded execution setting: $token"
    }
}
foreach ($token in @(
        'validate_positive_integer',
        'DEADLINE_AT',
        'remaining_seconds',
        'sleep_with_deadline',
        'track_temp_file',
        'trap cleanup 0 1 2 3 15',
        'timeout -k'
    )) {
    if ($scriptText -notmatch [regex]::Escape($token)) {
        throw "RocketMQ initialization is missing bounded cleanup contract: $token"
    }
}
if ($scriptText -match 'timeout\s+(10|30)\s+"\$MQADMIN"') {
    throw "RocketMQ initialization must route mqadmin through the bounded wrapper"
}
if ($scriptText -notmatch 'getConsumerConfig') {
    throw "RocketMQ initialization must check existing consumer groups before updating them"
}
if ($scriptText -notmatch 'topic_exists_status' -or $scriptText -notmatch 'group_query_status') {
    throw "RocketMQ initialization must preserve mqadmin timeout status before deciding to update"
}
if ($scriptText -notmatch '最终 Topic 列表为空') {
    throw "RocketMQ initialization must verify a non-empty final topic list before success"
}

foreach ($token in @(
        'ROCKETMQ_INIT_TIMEOUT_SECONDS:',
        'ROCKETMQ_MQADMIN_TIMEOUT_SECONDS:',
        'ROCKETMQ_MQADMIN_READ_TIMEOUT_SECONDS:',
        'ROCKETMQ_MQADMIN_KILL_GRACE_SECONDS:',
        'ROCKETMQ_TOPIC_VISIBILITY_ATTEMPTS:',
        'ROCKETMQ_BROKER_READY_ATTEMPTS:'
    )) {
    if ($composeText -notmatch [regex]::Escape($token)) {
        throw "Compose must pass RocketMQ initialization setting into the one-shot container: $token"
    }
}
if ($composeText -notmatch 'service_completed_successfully') {
    throw "Foodmate must remain gated on successful RocketMQ initialization"
}

foreach ($token in @(
        'FOODMATE_ROCKETMQ_INIT_TIMEOUT_SECONDS=300',
        'FOODMATE_ROCKETMQ_MQADMIN_TIMEOUT_SECONDS=30',
        'FOODMATE_ROCKETMQ_MQADMIN_READ_TIMEOUT_SECONDS=15',
        'FOODMATE_ROCKETMQ_MQADMIN_KILL_GRACE_SECONDS=3'
    )) {
    if ($envExampleText -notmatch [regex]::Escape($token)) {
        throw "Docker env example is missing RocketMQ bounded startup setting: $token"
    }
}

Write-Output "rocketmq_init_contract=passed"
