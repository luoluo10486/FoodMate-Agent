package com.foodmate.application.retention;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.foodmate.application.retention.messaging.DataRetentionResultMessageProcessor;
import com.foodmate.application.retention.service.DataRetentionDeliveryService;
import com.foodmate.application.runtime.messaging.MessageProperties;
import com.foodmate.application.runtime.messaging.MqConsumeDecision;
import com.foodmate.application.runtime.messaging.MqMessageHandler.MqMessageContext;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

class DataRetentionResultMessageProcessorTest {
    @Test
    void validVectorPurgeResultIsAcceptedWithBoundedErrorSummary() {
        DataRetentionDeliveryService service = Mockito.mock(DataRetentionDeliveryService.class);
        DataRetentionResultMessageProcessor processor =
                new DataRetentionResultMessageProcessor(service, "knowledge-it-purge-result-v1");

        assertEquals(
                MqConsumeDecision.ACK,
                processor.handle(
                        "{\"task_id\":103,\"request_id\":9,\"resource_type\":\"knowledge_document\",\"resource_id\":42,\"task_type\":\"vector_index\",\"document_id\":\"42\",\"version\":\"v1\",\"status\":\"failed\",\"backend\":\"milvus\",\"deleted_count\":0,\"verified_absent\":false,\"error_code\":\"RAG_MILVUS_DELETE_FAILED\",\"error_summary\":\"backend unavailable\"}",
                        context("knowledge-it-purge-result-v1")));

        verify(service).acceptResult(any(DataRetentionDeliveryService.ExternalResult.class));
    }

    @Test
    void malformedOrUnsafePurgeResultIsRejectedBeforePersistence() {
        DataRetentionDeliveryService service = Mockito.mock(DataRetentionDeliveryService.class);
        DataRetentionResultMessageProcessor processor =
                new DataRetentionResultMessageProcessor(
                        service, "foodmate-knowledge-purge-result-v1");

        assertEquals(
                MqConsumeDecision.REJECT,
                processor.handle(
                        "{\"task_id\":0,\"status\":\"succeeded\"}",
                        context("foodmate-knowledge-purge-result-v1")));
        assertEquals(
                MqConsumeDecision.REJECT,
                processor.handle(
                        "{\"task_id\":103,\"status\":\"failed\"}",
                        context("foodmate-knowledge-purge-result-v1")));
        assertEquals(
                MqConsumeDecision.REJECT,
                processor.handle("not-json", context("foodmate-knowledge-purge-result-v1")));

        verifyNoInteractions(service);
    }

    private static MqMessageContext context(String topic) {
        return new MqMessageContext(topic, "message-1", "103", 0, MessageProperties.empty());
    }
}
