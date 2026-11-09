package com.foodmate.application.knowledge.messaging;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.foodmate.application.knowledge.service.KnowledgeIndexWorkerService;
import com.foodmate.application.runtime.messaging.MessageProperties;
import com.foodmate.application.runtime.messaging.MqConsumeDecision;
import com.foodmate.application.runtime.messaging.MqMessageHandler;
import com.foodmate.application.runtime.port.out.MessagePublisherPort;
import com.foodmate.shared.runtime.RuntimeException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** 消费向量索引清理任务并发布可重放的 retention 结果。 */
@Service
public final class KnowledgePurgeWorkerMessageProcessor implements MqMessageHandler {
    private final KnowledgeIndexWorkerService worker;
    private final MessagePublisherPort publisher;
    private final String resultTopic;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @Autowired
    public KnowledgePurgeWorkerMessageProcessor(
            KnowledgeIndexWorkerService worker,
            ObjectProvider<MessagePublisherPort> publisher,
            @Value("${foodmate.retention.rocketmq.result-topic:foodmate-knowledge-purge-result-v1}")
                    String resultTopic) {
        this(worker, publisher == null ? null : publisher.getIfAvailable(), resultTopic);
    }

    public KnowledgePurgeWorkerMessageProcessor(
            KnowledgeIndexWorkerService worker,
            MessagePublisherPort publisher,
            String resultTopic) {
        this.worker = worker;
        this.publisher = publisher;
        this.resultTopic = resultTopic;
    }

    @Override
    public MqConsumeDecision handle(String body, MqMessageContext context) {
        KnowledgeIndexWorkerService.PurgeRequest request;
        try {
            request = request(mapper.readTree(body));
        } catch (com.fasterxml.jackson.core.JsonProcessingException
                | IllegalArgumentException error) {
            return MqConsumeDecision.REJECT;
        }
        try {
            publish(success(worker.purge(request)));
            return MqConsumeDecision.ACK;
        } catch (RuntimeException error) {
            publish(failure(request, error.code(), error.getMessage()));
            return MqConsumeDecision.ACK;
        } catch (java.lang.RuntimeException error) {
            return MqConsumeDecision.RETRY;
        }
    }

    private KnowledgeIndexWorkerService.PurgeRequest request(JsonNode node) {
        if (node == null
                || !node.isObject()
                || node.path("task_id").asLong(0) <= 0
                || node.path("request_id").asLong(0) <= 0
                || node.path("document_id").asLong(0) <= 0
                || node.path("version").asText("").isBlank())
            throw new IllegalArgumentException("knowledge purge request is invalid");
        return new KnowledgeIndexWorkerService.PurgeRequest(
                node.path("task_id").asLong(),
                node.path("request_id").asLong(),
                node.path("document_id").asLong(),
                node.path("version").asText(""),
                node.path("tenant_id").asInt(0),
                node.path("scope").asText("public_published"));
    }

    private PurgeResult success(KnowledgeIndexWorkerService.PurgeResult result) {
        return new PurgeResult(
                result.taskId(),
                result.requestId(),
                result.documentId(),
                result.version(),
                "succeeded",
                result.backend(),
                result.deletedCount(),
                result.verifiedAbsent(),
                null,
                null);
    }

    private PurgeResult failure(
            KnowledgeIndexWorkerService.PurgeRequest request, String code, String message) {
        return new PurgeResult(
                request.taskId(),
                request.requestId(),
                request.documentId(),
                request.version(),
                "failed",
                "memory",
                0,
                false,
                code,
                safeMessage(message));
    }

    private void publish(PurgeResult result) {
        if (publisher == null)
            throw new IllegalStateException("knowledge purge result publisher is unavailable");
        publisher.publish(
                new MessagePublisherPort.PublishRequest(
                        resultTopic,
                        Long.toString(result.taskId()),
                        payload(result).toString(),
                        MessageProperties.of(
                                new MessageProperties.Property(
                                        "foodmate_message_type", "KnowledgePurgeResult"))));
    }

    private ObjectNode payload(PurgeResult result) {
        ObjectNode value = mapper.createObjectNode();
        value.put("task_id", result.taskId());
        value.put("request_id", result.requestId());
        value.put("resource_type", "knowledge_document");
        value.put("resource_id", result.documentId());
        value.put("task_type", "vector_index");
        value.put("document_id", result.documentId());
        value.put("version", result.version());
        value.put("status", result.status());
        value.put("backend", result.backend());
        value.put("deleted_count", result.deletedCount());
        value.put("verified_absent", result.verifiedAbsent());
        value.put("error_code", result.errorCode());
        value.put("error_summary", result.errorSummary());
        return value;
    }

    private String safeMessage(String value) {
        String normalized =
                value == null ? "RAG_PURGE_FAILED" : value.replaceAll("[\\r\\n\\t]+", " ").trim();
        return normalized.length() > 512 ? normalized.substring(0, 512) : normalized;
    }

    private record PurgeResult(
            long taskId,
            long requestId,
            long documentId,
            String version,
            String status,
            String backend,
            int deletedCount,
            boolean verifiedAbsent,
            String errorCode,
            String errorSummary) {}
}
