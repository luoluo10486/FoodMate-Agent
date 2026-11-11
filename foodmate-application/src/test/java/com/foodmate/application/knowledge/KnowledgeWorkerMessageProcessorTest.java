package com.foodmate.application.knowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.foodmate.application.common.port.out.ObjectStoragePort;
import com.foodmate.application.knowledge.messaging.KnowledgeIndexWorkerMessageProcessor;
import com.foodmate.application.knowledge.messaging.KnowledgePurgeWorkerMessageProcessor;
import com.foodmate.application.knowledge.messaging.KnowledgeVisibilityMessageProcessor;
import com.foodmate.application.knowledge.port.out.KnowledgeVectorIndexPort;
import com.foodmate.application.knowledge.service.KnowledgeIndexWorkerService;
import com.foodmate.application.runtime.messaging.MqConsumeDecision;
import com.foodmate.application.runtime.model.DeterministicChatModelPort;
import com.foodmate.application.runtime.model.DeterministicEmbeddingPort;
import com.foodmate.application.runtime.model.EmbeddingRouteConfiguration;
import com.foodmate.application.runtime.port.out.MessagePublisherPort;
import com.foodmate.application.runtime.service.ModelGovernanceService;
import com.foodmate.application.runtime.service.ModelInvocationService;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class KnowledgeWorkerMessageProcessorTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private ObjectStoragePort storage;
    private KnowledgeIndexWorkerService worker;
    private CapturingPublisher publisher;

    @BeforeEach
    void setUp() {
        storage = mock(ObjectStoragePort.class);
        ModelGovernanceService governance =
                new ModelGovernanceService(
                        null,
                        "deterministic",
                        "deterministic-local-v1",
                        "deterministic",
                        "deterministic-local-v1",
                        "route-v1",
                        "price-v1",
                        "budget-v1",
                        10000,
                        BigDecimal.ZERO,
                        20,
                        2,
                        10000,
                        BigDecimal.ZERO,
                        BigDecimal.ZERO);
        ModelInvocationService models =
                new ModelInvocationService(
                        governance,
                        List.of(new DeterministicChatModelPort()),
                        List.of(new DeterministicEmbeddingPort()));
        KnowledgeVectorIndexPort index = mock(KnowledgeVectorIndexPort.class);
        when(index.deleteDocument(7, "v1"))
                .thenReturn(new KnowledgeVectorIndexPort.DeletionResult("memory", 1, true));
        worker =
                new KnowledgeIndexWorkerService(
                        storage,
                        models,
                        index,
                        new EmbeddingRouteConfiguration(
                                "stub",
                                "deterministic",
                                "deterministic",
                                "cloud_primary",
                                "",
                                "deterministic-local-v1",
                                8),
                        "bucket",
                        32,
                        100000,
                        BigDecimal.ZERO,
                        1000,
                        700,
                        80);
        publisher = new CapturingPublisher();
    }

    @Test
    void processorsAckValidMessagesAndPublishResults() throws Exception {
        when(storage.read("bucket", "knowledge/public/7/guide.md"))
                .thenReturn("# Protein\n\nProtein".getBytes(StandardCharsets.UTF_8));
        KnowledgeIndexWorkerMessageProcessor indexProcessor =
                new KnowledgeIndexWorkerMessageProcessor(
                        worker, publisher, "foodmate-knowledge-index-result-v1");
        KnowledgeVisibilityMessageProcessor visibilityProcessor =
                new KnowledgeVisibilityMessageProcessor(worker);
        KnowledgePurgeWorkerMessageProcessor purgeProcessor =
                new KnowledgePurgeWorkerMessageProcessor(
                        worker, publisher, "foodmate-knowledge-purge-result-v1");

        assertEquals(
                MqConsumeDecision.ACK,
                indexProcessor.handle(
                        "{\"item_id\":10,\"document_id\":7,\"version\":\"v1\",\"attempt\":1,\"mode\":\"stub\",\"tenant_id\":0,\"scope\":\"public_published\",\"title\":\"Guide\",\"object_key\":\"knowledge/public/7/guide.md\",\"embedding_model\":\"deterministic-local-v1\",\"trace_id\":\"trace-1\"}",
                        null));
        assertEquals(
                MqConsumeDecision.ACK,
                visibilityProcessor.handle(
                        "{\"document_id\":7,\"version\":\"v1\",\"visibility\":\"published\",\"tenant_id\":0,\"scope\":\"public_published\",\"current_version\":true}",
                        null));
        assertEquals(
                MqConsumeDecision.ACK,
                purgeProcessor.handle(
                        "{\"task_id\":20,\"request_id\":30,\"document_id\":7,\"version\":\"v1\",\"tenant_id\":0,\"scope\":\"public_published\"}",
                        null));

        JsonNode indexResult = mapper.readTree(publisher.messages.getFirst().body());
        JsonNode purgeResult = mapper.readTree(publisher.messages.getLast().body());
        assertEquals("indexed", indexResult.path("status").asText());
        assertEquals("succeeded", purgeResult.path("status").asText());
    }

    @Test
    void rejectsMalformedIndexMessage() {
        KnowledgeIndexWorkerMessageProcessor processor =
                new KnowledgeIndexWorkerMessageProcessor(
                        worker, publisher, "foodmate-knowledge-index-result-v1");

        assertEquals(MqConsumeDecision.REJECT, processor.handle("{}", null));
    }

    private static final class CapturingPublisher implements MessagePublisherPort {
        private final java.util.List<PublishRequest> messages = new java.util.ArrayList<>();

        @Override
        public PublishResult publish(PublishRequest request) {
            messages.add(request);
            return new PublishResult("message-1");
        }
    }
}
