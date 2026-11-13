#!/bin/sh
# FoodMate RocketMQ Topic 与 consumer group 初始化。
#
# 该脚本以 network_mode=service:rocketmq-broker 运行，因此 127.0.0.1:10911 就是 Broker。
# Broker 关闭了 autoCreateTopicEnable/autoCreateSubscriptionGroup，Topic 必须在此显式创建。
# 脚本可重复执行：已存在对象先只读校验，避免重复 updateSubGroup 在 Broker 异常时长时间阻塞。
set -eu

MQADMIN="/home/rocketmq/rocketmq-${ROCKETMQ_VERSION}/bin/mqadmin"
NAMESRV="${NAMESRV_ADDR:-foodmate-rocketmq-namesrv:9876}"
BROKER="${BROKER_ADDR:-127.0.0.1:10911}"
INIT_TIMEOUT_SECONDS="${ROCKETMQ_INIT_TIMEOUT_SECONDS:-300}"
MQADMIN_TIMEOUT_SECONDS="${ROCKETMQ_MQADMIN_TIMEOUT_SECONDS:-30}"
MQADMIN_READ_TIMEOUT_SECONDS="${ROCKETMQ_MQADMIN_READ_TIMEOUT_SECONDS:-15}"
MQADMIN_KILL_GRACE_SECONDS="${ROCKETMQ_MQADMIN_KILL_GRACE_SECONDS:-3}"
TOPIC_VISIBILITY_ATTEMPTS="${ROCKETMQ_TOPIC_VISIBILITY_ATTEMPTS:-12}"
TOPIC_VISIBILITY_INTERVAL_SECONDS="${ROCKETMQ_TOPIC_VISIBILITY_INTERVAL_SECONDS:-1}"
BROKER_READY_ATTEMPTS="${ROCKETMQ_BROKER_READY_ATTEMPTS:-60}"
BROKER_READY_INTERVAL_SECONDS="${ROCKETMQ_BROKER_READY_INTERVAL_SECONDS:-2}"

validate_positive_integer() {
    name="$1"
    value="$2"
    case "$value" in
        ''|*[!0-9]*)
            echo "[foodmate] ${name} 必须是正整数，实际值为: ${value}" >&2
            exit 1
            ;;
    esac
    if [ "$value" -le 0 ]; then
        echo "[foodmate] ${name} 必须大于 0" >&2
        exit 1
    fi
}

validate_positive_integer ROCKETMQ_INIT_TIMEOUT_SECONDS "$INIT_TIMEOUT_SECONDS"
validate_positive_integer ROCKETMQ_MQADMIN_TIMEOUT_SECONDS "$MQADMIN_TIMEOUT_SECONDS"
validate_positive_integer ROCKETMQ_MQADMIN_READ_TIMEOUT_SECONDS "$MQADMIN_READ_TIMEOUT_SECONDS"
validate_positive_integer ROCKETMQ_MQADMIN_KILL_GRACE_SECONDS "$MQADMIN_KILL_GRACE_SECONDS"
validate_positive_integer ROCKETMQ_TOPIC_VISIBILITY_ATTEMPTS "$TOPIC_VISIBILITY_ATTEMPTS"
validate_positive_integer ROCKETMQ_TOPIC_VISIBILITY_INTERVAL_SECONDS "$TOPIC_VISIBILITY_INTERVAL_SECONDS"
validate_positive_integer ROCKETMQ_BROKER_READY_ATTEMPTS "$BROKER_READY_ATTEMPTS"
validate_positive_integer ROCKETMQ_BROKER_READY_INTERVAL_SECONDS "$BROKER_READY_INTERVAL_SECONDS"

STARTED_AT="$(date +%s)"
DEADLINE_AT=$((STARTED_AT + INIT_TIMEOUT_SECONDS))
TEMP_FILES=""

cleanup() {
    exit_code="$?"
    trap - 0 1 2 3 15
    for temp_file in $TEMP_FILES; do
        rm -f "$temp_file" 2>/dev/null || true
    done
    exit "$exit_code"
}

trap cleanup 0 1 2 3 15

track_temp_file() {
    temp_file="$1"
    if [ -n "$TEMP_FILES" ]; then
        TEMP_FILES="${TEMP_FILES} ${temp_file}"
    else
        TEMP_FILES="$temp_file"
    fi
}

remaining_seconds() {
    now="$(date +%s)"
    remaining=$((DEADLINE_AT - now))
    if [ "$remaining" -le 0 ]; then
        echo "[foodmate] RocketMQ 初始化已超过 ${INIT_TIMEOUT_SECONDS} 秒总截止时间" >&2
        return 1
    fi
    printf '%s\n' "$remaining"
}

sleep_with_deadline() {
    requested="$1"
    if ! remaining="$(remaining_seconds)"; then
        return 1
    fi
    if [ "$requested" -gt "$remaining" ]; then
        requested="$remaining"
    fi
    sleep "$requested"
}

# mqadmin 会启动 Java 子进程。timeout 的 kill-after 确保 TERM 未收敛时最终发送 KILL，
# 避免一次性 Compose 容器一直保持 running，进而阻塞 service_completed_successfully。
run_mqadmin_with_timeout() {
    requested_timeout="$1"
    shift
    if ! remaining="$(remaining_seconds)"; then
        return 124
    fi
    timeout_seconds="$requested_timeout"
    if [ "$timeout_seconds" -gt "$remaining" ]; then
        timeout_seconds="$remaining"
    fi
    timeout -k "$MQADMIN_KILL_GRACE_SECONDS" "$timeout_seconds" "$MQADMIN" "$@"
}

run_mqadmin() {
    run_mqadmin_with_timeout "$MQADMIN_TIMEOUT_SECONDS" "$@"
}

run_mqadmin_read() {
    run_mqadmin_with_timeout "$MQADMIN_READ_TIMEOUT_SECONDS" "$@"
}

# RocketMQ 的 Topic 元数据在 updateTopic 返回后可能尚未立即出现在 topicList。
# 轮询有限次数，既避免启动竞态，也避免初始化脚本永久等待。
wait_for_topic() {
    topic="$1"
    attempt=0
    while [ "$attempt" -lt "$TOPIC_VISIBILITY_ATTEMPTS" ]; do
        topic_list=$(mktemp)
        track_temp_file "$topic_list"
        if run_mqadmin_read topicList -n "$NAMESRV" >"$topic_list" 2>/dev/null; then
            if grep -F -x "$topic" "$topic_list" >/dev/null; then
                rm -f "$topic_list"
                return 0
            fi
        fi
        rm -f "$topic_list"
        attempt=$((attempt + 1))
        if ! sleep_with_deadline "$TOPIC_VISIBILITY_INTERVAL_SECONDS"; then
            return 1
        fi
    done
    return 1
}

topic_exists() {
    topic="$1"
    topic_list=$(mktemp)
    track_temp_file "$topic_list"
    if run_mqadmin_read topicList -n "$NAMESRV" >"$topic_list" 2>/dev/null; then
        if grep -F -x "$topic" "$topic_list" >/dev/null; then
            rm -f "$topic_list"
            return 0
        fi
        rm -f "$topic_list"
        return 1
    fi
    mqadmin_status="$?"
    rm -f "$topic_list"
    if [ "$mqadmin_status" -eq 124 ]; then
        echo "[foodmate] 查询 Topic ${topic} 超时，不执行有风险的重复创建" >&2
        return 2
    fi
    return 1
}

ensure_topic() {
    topic="$1"
    read_queues="$2"
    write_queues="$3"
    topic_exists_status=0
    if topic_exists "$topic"; then
        echo "[foodmate] Topic ${topic} 已存在，跳过重复创建"
        return 0
    else
        topic_exists_status="$?"
    fi
    if [ "$topic_exists_status" -eq 2 ]; then
        return 1
    fi
    if ! run_mqadmin updateTopic -n "$NAMESRV" -b "$BROKER" -t "$topic" \
        -r "$read_queues" -w "$write_queues" -p 6 -a +message.type=NORMAL; then
        echo "[foodmate] Topic ${topic} 创建命令超时或失败" >&2
        return 1
    fi
    wait_for_topic "$topic"
}

# 等待 Broker 先完成注册，避免在 Topic/group 初始化阶段重复调用 mqadmin 失败重试。
echo "[foodmate] 等待 Broker ${BROKER} 就绪 ..."
broker_ready=0
i=0
while [ "$i" -lt "$BROKER_READY_ATTEMPTS" ]; do
    if run_mqadmin_read brokerStatus -n "$NAMESRV" -b "$BROKER" >/dev/null 2>&1; then
        broker_ready=1
        echo "[foodmate] Broker 已就绪"
        break
    fi
    i=$((i + 1))
    if ! sleep_with_deadline "$BROKER_READY_INTERVAL_SECONDS"; then
        break
    fi
done
if [ "$broker_ready" -ne 1 ]; then
    echo "[foodmate] Broker 在配置的截止时间内未就绪，初始化失败" >&2
    exit 1
fi

# Java Runtime 使用 RocketMQ remoting PushConsumer。预创建正式消费组对应的
# retry topic，避免 Broker 关闭自动建 Topic 时首次重试失败。
for group in \
    "${GROUP_JAVA_AGENT_EVENT:-foodmate-java-agent-event-v1}" \
    "${GROUP_JAVA_AGENT_PROPOSAL:-foodmate-java-agent-proposal-v1}" \
    "${GROUP_JAVA_AGENT_COMMAND:-foodmate-java-agent-command-v1}" \
    "${GROUP_JAVA_AGENT_RESULT:-foodmate-java-agent-result-v1}" \
    "${GROUP_JAVA_KNOWLEDGE_INDEX:-foodmate-java-knowledge-index-v1}" \
    "${GROUP_JAVA_KNOWLEDGE_VISIBILITY:-foodmate-java-knowledge-visibility-v1}" \
    "${GROUP_JAVA_KNOWLEDGE_PURGE:-foodmate-java-knowledge-purge-v1}" \
    "${GROUP_JAVA_KNOWLEDGE_INDEX_RESULT:-foodmate-java-knowledge-index-result-v1}" \
    "${GROUP_JAVA_KNOWLEDGE_PURGE_RESULT:-foodmate-java-knowledge-purge-result-v1}"; do
    retry_topic="%RETRY%${group}"
    echo "[foodmate] creating gRPC retry topic ${retry_topic}"
    if ! ensure_topic "$retry_topic" 1 1; then
        echo "[foodmate] gRPC retry topic ${retry_topic} is not visible" >&2
        exit 1
    fi
done

# Agent 主链路 Topic（ADR-0005）。读写队列各 4 个：本地单 Broker 够用，
# 又能让同一 consumer group 的多个实例并行消费不同 run_id。
#
# 注意：mqadmin 在子命令抛异常时仍然返回退出码 0，因此不能只靠 set -e。
# 每个对象创建后都要回读校验，否则「初始化成功」会掩盖 Topic 根本不存在。
for topic in \
    "${TOPIC_AGENT_COMMAND:-foodmate-agent-command-v1}" \
    "${TOPIC_AGENT_EVENT:-foodmate-agent-event-v1}" \
    "${TOPIC_AGENT_PROPOSAL:-foodmate-agent-proposal-v1}" \
    "${TOPIC_AGENT_RESULT:-foodmate-agent-result-v1}" \
    "${TOPIC_KNOWLEDGE_INDEX:-foodmate-knowledge-index-v1}" \
    "${TOPIC_KNOWLEDGE_INDEX_RESULT:-foodmate-knowledge-index-result-v1}" \
    "${TOPIC_KNOWLEDGE_VISIBILITY:-foodmate-knowledge-visibility-v1}" \
    "${TOPIC_KNOWLEDGE_PURGE:-foodmate-knowledge-purge-v1}" \
    "${TOPIC_KNOWLEDGE_PURGE_RESULT:-foodmate-knowledge-purge-result-v1}"; do
    echo "[foodmate] 创建 Topic ${topic}"
    # 本地只有一个 Java Runtime 实例；固定单队列，避免单实例只领取一个分配队列时，
    # Producer 把消息随机写到未领取队列。
    if ! ensure_topic "$topic" "${TOPIC_QUEUE_COUNT:-1}" "${TOPIC_QUEUE_COUNT:-1}"; then
        echo "[foodmate] Topic ${topic} 创建后不可见，初始化失败" >&2
        exit 1
    fi
    # Topic 名只允许 ^[%|a-zA-Z0-9_-]+$，点号会被 Broker 拒绝，因此契约使用连字符。
done

# 后台域 Topic 在 ADR-0005 中已预留，但 M1-4 没有生产者/消费者，因此不创建，
# 避免 Topic 列表出现无人负责的空 Topic。

# consumer group 订阅关系。稳定命名，禁止每次启动随机生成（配置指南 §5.9）。
# 最后一个是自动化测试专用组：Broker 关闭了 autoCreateSubscriptionGroup，
# 测试无法临时创建消费组；用独立组消费才不会挪动 Java 正式组的位点。
for group in \
    "${GROUP_JAVA_AGENT_EVENT:-foodmate-java-agent-event-v1}" \
    "${GROUP_JAVA_AGENT_PROPOSAL:-foodmate-java-agent-proposal-v1}" \
    "${GROUP_JAVA_AGENT_COMMAND:-foodmate-java-agent-command-v1}" \
    "${GROUP_JAVA_AGENT_RESULT:-foodmate-java-agent-result-v1}" \
    "${GROUP_JAVA_KNOWLEDGE_INDEX:-foodmate-java-knowledge-index-v1}" \
    "${GROUP_JAVA_KNOWLEDGE_VISIBILITY:-foodmate-java-knowledge-visibility-v1}" \
    "${GROUP_JAVA_KNOWLEDGE_PURGE:-foodmate-java-knowledge-purge-v1}" \
    "${GROUP_JAVA_KNOWLEDGE_INDEX_RESULT:-foodmate-java-knowledge-index-result-v1}" \
    "${GROUP_JAVA_KNOWLEDGE_PURGE_RESULT:-foodmate-java-knowledge-purge-result-v1}" \
    "${GROUP_SELFTEST:-foodmate-selftest-v1}"; do
    echo "[foodmate] 创建 consumer group ${group}"
    # 已存在的 consumer group 不重复调用 updateSubGroup。
    # RocketMQ 5.x 在重复更新已有 group 时可能长时间等待，导致 Compose
    # 一直卡在 service_completed_successfully；只读查询已经存在的配置即可。
    group_config=$(mktemp)
    track_temp_file "$group_config"
    group_query_status=0
    if run_mqadmin_read getConsumerConfig -n "$NAMESRV" -g "$group" >"$group_config" 2>/dev/null \
        && grep -F "groupName" "$group_config" | grep -F "$group" >/dev/null; then
        rm -f "$group_config"
        echo "[foodmate] Consumer group ${group} 已存在，跳过重复更新"
        continue
    else
        group_query_status="$?"
    fi
    rm -f "$group_config"
    if [ "$group_query_status" -eq 124 ]; then
        echo "[foodmate] 查询 consumer group ${group} 超时，不执行重复更新" >&2
        exit 1
    fi

    # RocketMQ 5.x 只有在消费者真正订阅后才建 %RETRY% Topic，因此不能用 topicList 回读；
    # updateSubGroup 成功时会打印 "success"，把它作为校验信号。
    broadcast="false"
    group_output=$(mktemp)
    track_temp_file "$group_output"
    if ! run_mqadmin updateSubGroup -n "$NAMESRV" -b "$BROKER" -g "$group" \
        -s true -m false -d "$broadcast" -q 1 -w 1 >"$group_output" 2>&1; then
        rm -f "$group_output"
        echo "[foodmate] consumer group ${group} 创建命令失败" >&2
        exit 1
    fi
    if ! grep "success" "$group_output" >/dev/null; then
        rm -f "$group_output"
        echo "[foodmate] consumer group ${group} 创建失败" >&2
        exit 1
    fi
    rm -f "$group_output"
done

echo "[foodmate] 已就绪的 FoodMate Topic："
final_topic_list=$(mktemp)
track_temp_file "$final_topic_list"
if ! run_mqadmin_read topicList -n "$NAMESRV" >"$final_topic_list" 2>/dev/null; then
    echo "[foodmate] 最终 Topic 列表查询失败" >&2
    exit 1
fi
if ! grep '^foodmate-' "$final_topic_list"; then
    echo "[foodmate] 最终 Topic 列表为空，初始化失败" >&2
    exit 1
fi
echo "[foodmate] RocketMQ 初始化完成"
