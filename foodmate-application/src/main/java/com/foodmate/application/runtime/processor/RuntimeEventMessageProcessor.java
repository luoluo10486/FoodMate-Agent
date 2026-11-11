package com.foodmate.application.runtime.processor;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.foodmate.application.runtime.messaging.MqConsumeDecision;
import com.foodmate.application.runtime.messaging.MqMessageHandler;
import com.foodmate.application.runtime.messaging.MqMessageHandler.MqMessageContext;
import com.foodmate.application.runtime.port.out.ProtocolAuditRepository;
import com.foodmate.application.runtime.service.V1RuntimeEventService;
import com.foodmate.shared.id.IdGenerator;
import com.foodmate.shared.runtime.V1RunEvent;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 消费 Runtime -> Java 的 RunEvent 消息（ADR-0005 §Outbox 与 Inbox）。
 *
 * <p>处理顺序固定为：解析 -> {@link V1RuntimeEventService#accept} 的 PostgreSQL 事务 （Inbox + 状态机 + 审计 + SSE
 * Outbox）-> 提交 -> 返回 ACK。事务提交后、ACK 前进程崩溃时 Broker 会重投，由 Inbox 的 {@code
 * uk_runtime_event_v2_idempotency} 幂等吸收。
 *
 * <p>失败分类（实施方案 §5.16）：
 *
 * <ul>
 *   <li>schema、digest、权限、fencing 这类确定性错误直接 REJECT，重试不可能成功；
 *   <li>{@code RUNTIME_EVENT_GAP} 是 RETRY——前序事件可能仍在投递中；
 *   <li>{@code RUNTIME_EVENT_OUT_OF_ORDER} 是 ACK——该序号已处理过，属于重投；
 *   <li>其余异常（数据库不可用等）默认 RETRY。
 * </ul>
 */
@Service
public class RuntimeEventMessageProcessor implements MqMessageHandler {
    private static final Logger log = LoggerFactory.getLogger(RuntimeEventMessageProcessor.class);
    private final V1RuntimeEventService events;
    private final ProtocolAuditRepository auditStore;
    private final IdGenerator ids;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    public RuntimeEventMessageProcessor(
            V1RuntimeEventService events, ProtocolAuditRepository auditStore, IdGenerator ids) {
        this.events = events;
        this.auditStore = auditStore;
        this.ids = ids;
    }

    @Override
    public MqConsumeDecision handle(String body, MqMessageContext context) {
        V1RunEvent event;
        try {
            event = mapper.readValue(body, V1RunEvent.class);
        } catch (JsonProcessingException exception) {
            // 还没拿到可信 run_id，属于 PreRunProtocolError：审计成功后丢弃，审计失败则重试。
            return recordProtocolError(context, body, "RUNTIME_CONTRACT_INVALID")
                    ? MqConsumeDecision.REJECT
                    : MqConsumeDecision.RETRY;
        }
        try {
            events.accept(event);
            return MqConsumeDecision.ACK;
        } catch (com.foodmate.shared.runtime.RuntimeException exception) {
            log.warn(
                    "Runtime event rejected: run_id={}, event_type={}, event_seq={}, code={}",
                    event.runId(),
                    event.eventType(),
                    event.eventSeq(),
                    exception.code());
            return switch (exception.code()) {
                // 缺少前序事件：等待重投，顺序消费会挂起该队列直到补齐或进入 DLQ。
                case "RUNTIME_EVENT_GAP" -> MqConsumeDecision.RETRY;
                // 该序号已推进过，是 Broker 重投；accept 内部已登记拒绝原因。
                case "RUNTIME_EVENT_OUT_OF_ORDER" -> MqConsumeDecision.ACK;
                // digest 冲突、dispatch 已失效、事件类型不受支持：确定性错误。
                case "RUNTIME_EVENT_IDEMPOTENCY_CONFLICT",
                        "RUNTIME_STATE_CONFLICT",
                        "RUNTIME_CONTRACT_INVALID" ->
                        MqConsumeDecision.REJECT;
                default -> MqConsumeDecision.RETRY;
            };
        } catch (java.lang.RuntimeException exception) {
            // 数据库不可用、死锁等：事务已回滚，交给 Broker 重投。
            log.warn(
                    "Runtime event processing failed: run_id={}, event_type={}, event_seq={}, error_type={}",
                    event.runId(),
                    event.eventType(),
                    event.eventSeq(),
                    exception.getClass().getSimpleName());
            return MqConsumeDecision.RETRY;
        }
    }

    private boolean recordProtocolError(MqMessageContext context, String body, String errorCode) {
        try {
            // request_id 用消息 ID：同一条消息重投时按 (request_id, fingerprint) 幂等。
            auditStore.insert(
                    ids.nextId(),
                    context.messageId(),
                    digest(body),
                    errorCode,
                    mapper.writeValueAsString(
                            mapper.createObjectNode()
                                    .put("topic", context.topic())
                                    .put(
                                            "message_key",
                                            context.messageKey() == null
                                                    ? ""
                                                    : context.messageKey())
                                    .put("reconsume_times", context.reconsumeTimes())));
            return true;
        } catch (JsonProcessingException | RuntimeException exception) {
            // 消息本身无法修复，但审计事实不能静默丢失；交给 Broker 重试并最终进入 DLQ。
            return false;
        }
    }

    private String digest(String value) {
        try {
            byte[] hash =
                    MessageDigest.getInstance("SHA-256")
                            .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder("sha256:");
            for (byte item : hash) result.append(String.format("%02x", item));
            return result.toString();
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
