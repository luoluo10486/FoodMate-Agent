package com.foodmate.application.knowledge.messaging;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.foodmate.application.knowledge.service.KnowledgeIndexWorkerService;
import com.foodmate.application.runtime.messaging.MqConsumeDecision;
import com.foodmate.application.runtime.messaging.MqMessageHandler;
import com.foodmate.shared.runtime.RuntimeException;
import org.springframework.stereotype.Service;

/** 消费 Java 知识可见性命令并更新向量索引元数据。 */
@Service
public final class KnowledgeVisibilityMessageProcessor implements MqMessageHandler {
    private final KnowledgeIndexWorkerService worker;
    private final ObjectMapper mapper = new ObjectMapper();

    public KnowledgeVisibilityMessageProcessor(KnowledgeIndexWorkerService worker) {
        this.worker = worker;
    }

    @Override
    public MqConsumeDecision handle(String body, MqMessageContext context) {
        try {
            JsonNode node = mapper.readTree(body);
            if (node == null
                    || !node.isObject()
                    || node.path("document_id").asLong(0) <= 0
                    || node.path("version").asText("").isBlank()
                    || node.path("visibility").asText("").isBlank())
                return MqConsumeDecision.REJECT;
            worker.updateVisibility(
                    new KnowledgeIndexWorkerService.VisibilityRequest(
                            node.path("document_id").asLong(0),
                            node.path("version").asText(""),
                            node.path("visibility").asText(""),
                            node.path("tenant_id").asInt(0),
                            node.path("scope").asText("public_published"),
                            node.path("current_version").asBoolean(true)));
            return MqConsumeDecision.ACK;
        } catch (com.fasterxml.jackson.core.JsonProcessingException
                | IllegalArgumentException error) {
            return MqConsumeDecision.REJECT;
        } catch (RuntimeException error) {
            return MqConsumeDecision.REJECT;
        } catch (java.lang.RuntimeException error) {
            return MqConsumeDecision.RETRY;
        }
    }
}
