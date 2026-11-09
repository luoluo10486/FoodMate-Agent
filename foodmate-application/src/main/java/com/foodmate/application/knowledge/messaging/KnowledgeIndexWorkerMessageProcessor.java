package com.foodmate.application.knowledge.messaging;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.foodmate.application.knowledge.port.out.KnowledgeRepository;
import com.foodmate.application.knowledge.service.KnowledgeIndexWorkerService;
import com.foodmate.application.runtime.messaging.MessageProperties;
import com.foodmate.application.runtime.messaging.MqConsumeDecision;
import com.foodmate.application.runtime.messaging.MqMessageHandler;
import com.foodmate.application.runtime.port.out.MessagePublisherPort;
import com.foodmate.application.runtime.port.out.ModelProviderException;
import com.foodmate.shared.runtime.RuntimeException;
import java.math.BigDecimal;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** 消费 Java 知识索引命令并发布版本化索引结果。 */
@Service
public final class KnowledgeIndexWorkerMessageProcessor implements MqMessageHandler {
    private final KnowledgeIndexWorkerService worker;
    private final MessagePublisherPort publisher;
    private final String resultTopic;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @Autowired
    public KnowledgeIndexWorkerMessageProcessor(
            KnowledgeIndexWorkerService worker,
            ObjectProvider<MessagePublisherPort> publisher,
            @Value("${foodmate.knowledge.rocketmq.result-topic:foodmate-knowledge-index-result-v1}")
                    String resultTopic) {
        this.worker = worker;
        this.publisher = publisher == null ? null : publisher.getIfAvailable();
        this.resultTopic = resultTopic;
    }

    public KnowledgeIndexWorkerMessageProcessor(
            KnowledgeIndexWorkerService worker,
            MessagePublisherPort publisher,
            String resultTopic) {
        this.worker = worker;
        this.publisher = publisher;
        this.resultTopic = resultTopic;
    }

    @Override
    public MqConsumeDecision handle(String body, MqMessageContext context) {
        try {
            JsonNode node = mapper.readTree(body);
            KnowledgeIndexWorkerService.IndexRequest request = request(node);
            publish(worker.index(request));
            return MqConsumeDecision.ACK;
        } catch (com.fasterxml.jackson.core.JsonProcessingException
                | IllegalArgumentException error) {
            return MqConsumeDecision.REJECT;
        } catch (ModelProviderException error) {
            return error.retryable() && shouldRetry(context)
                    ? MqConsumeDecision.RETRY
                    : publishFailure(error.code(), error.getMessage(), body);
        } catch (RuntimeException error) {
            return publishFailure(error.code(), error.getMessage(), body);
        } catch (java.lang.RuntimeException error) {
            return MqConsumeDecision.RETRY;
        }
    }

    private MqConsumeDecision publishFailure(String code, String message, String body) {
        try {
            JsonNode node = mapper.readTree(body);
            KnowledgeIndexWorkerService.IndexRequest request = request(node);
            publish(
                    new KnowledgeRepository.IndexResult(
                            request.itemId(),
                            request.documentId(),
                            request.version(),
                            "index_failed",
                            0,
                            code,
                            safeMessage(message),
                            request.attempt(),
                            0,
                            BigDecimal.ZERO,
                            request.embeddingModel(),
                            request.traceId(),
                            java.util.List.of()));
            return MqConsumeDecision.ACK;
        } catch (com.fasterxml.jackson.core.JsonProcessingException
                | IllegalArgumentException
                | IllegalStateException error) {
            return MqConsumeDecision.RETRY;
        }
    }

    private boolean shouldRetry(MqMessageContext context) {
        return context == null || context.reconsumeTimes() < 8;
    }

    private void publish(
            com.foodmate.application.knowledge.port.out.KnowledgeRepository.IndexResult result) {
        if (publisher == null)
            throw new IllegalStateException("knowledge result publisher is unavailable");
        try {
            publisher.publish(
                    new MessagePublisherPort.PublishRequest(
                            resultTopic,
                            Long.toString(result.itemId()),
                            mapper.writeValueAsString(payload(result)),
                            MessageProperties.of(
                                    new MessageProperties.Property(
                                            "foodmate_message_type", "KnowledgeIndexResult"))));
        } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
            throw new IllegalStateException("knowledge index result is not JSON", exception);
        }
    }

    private ObjectNode payload(
            com.foodmate.application.knowledge.port.out.KnowledgeRepository.IndexResult result) {
        ObjectNode value = mapper.createObjectNode();
        value.put("item_id", result.itemId());
        value.put("document_id", result.documentId());
        value.put("version", result.version());
        value.put("status", result.status());
        value.put("chunk_count", result.chunkCount());
        value.put("error_code", result.errorCode());
        value.put("error_summary", result.errorSummary());
        value.put("attempt", result.attempt());
        value.put("token_count", result.tokenCount());
        value.put("cost_amount", result.costAmount());
        value.put("model_version", result.modelVersion());
        value.put("provider_trace_id", result.providerTraceId());
        ArrayNode chunks = value.putArray("chunks");
        result.chunks()
                .forEach(
                        chunk ->
                                chunks.addObject()
                                        .put("chunk_no", chunk.chunkNo())
                                        .put("embedding_id", chunk.embeddingId())
                                        .put("section_path", chunk.sectionPath())
                                        .put("text", chunk.text()));
        return value;
    }

    private KnowledgeIndexWorkerService.IndexRequest request(JsonNode node) {
        if (node == null
                || !node.isObject()
                || node.path("item_id").asLong(0) <= 0
                || node.path("document_id").asLong(0) <= 0
                || node.path("version").asText("").isBlank()
                || node.path("mode").asText("").isBlank()
                || node.path("object_key").asText("").isBlank()
                || node.path("trace_id").asText("").isBlank())
            throw new IllegalArgumentException("knowledge index request is invalid");
        return new KnowledgeIndexWorkerService.IndexRequest(
                node.path("item_id").asLong(0),
                node.path("document_id").asLong(0),
                node.path("version").asText(""),
                node.path("attempt").asInt(1),
                node.path("mode").asText(""),
                node.path("tenant_id").asInt(0),
                node.path("scope").asText("public_published"),
                node.path("title").asText(""),
                node.path("object_key").asText(""),
                node.path("embedding_model").asText("deterministic-local-v1"),
                node.path("trace_id").asText(""));
    }

    private String safeMessage(String value) {
        String normalized =
                value == null ? "RAG_INDEX_FAILED" : value.replaceAll("[\\r\\n\\t]+", " ").trim();
        return normalized.length() > 512 ? normalized.substring(0, 512) : normalized;
    }
}
