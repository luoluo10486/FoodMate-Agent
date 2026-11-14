package com.foodmate.application.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.foodmate.application.runtime.port.out.RuntimeEventRepository;
import com.foodmate.application.runtime.service.impl.V1RuntimeEventServiceImpl;
import com.foodmate.shared.runtime.V1RunEvent;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

/** 验证模型用量审计按逻辑模型调用幂等，而不复用事件传输 request_id。 */
class V1ModelUsageAuditTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void usesModelCallIdForMultipleUsageEventsInOneRun() {
        RuntimeEventRepository store = store();
        V1RuntimeEventServiceImpl service = service(store);

        when(store.dispatch(7L, "dispatch-1"))
                .thenReturn(new RuntimeEventRepository.DispatchRow(1L, 0L, "active", 1));
        service.accept(event(1, "event-planner", usagePayload("model-planner")));

        when(store.dispatch(7L, "dispatch-1"))
                .thenReturn(new RuntimeEventRepository.DispatchRow(1L, 1L, "active", 1));
        service.accept(event(2, "event-composer", usagePayload("model-composer")));

        ArgumentCaptor<String> requestIds = ArgumentCaptor.forClass(String.class);
        verify(store, times(2))
                .insertUsage(
                        anyLong(),
                        requestIds.capture(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any());
        assertEquals(List.of("model-planner", "model-composer"), requestIds.getAllValues());
    }

    @Test
    void fallsBackToStableEventIdWhenModelCallIdIsMissing() throws Exception {
        RuntimeEventRepository store = store();
        V1RuntimeEventServiceImpl service = service(store);
        when(store.dispatch(7L, "dispatch-1"))
                .thenReturn(new RuntimeEventRepository.DispatchRow(1L, 0L, "active", 1));

        service.accept(event(1, "event-legacy-usage", usagePayload(null)));

        ArgumentCaptor<String> requestId = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> usage = ArgumentCaptor.forClass(String.class);
        verify(store)
                .insertUsage(
                        anyLong(),
                        requestId.capture(),
                        any(),
                        any(),
                        any(),
                        any(),
                        usage.capture(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any());
        assertEquals("event-legacy-usage", requestId.getValue());
        assertEquals(
                "event-legacy-usage",
                MAPPER.readTree(usage.getValue()).path("model_call_id").asText());
        assertTrue(!requestId.getValue().equals("run-request"));
    }

    @Test
    void copiesVersionSnapshotIntoUsageJson() throws Exception {
        RuntimeEventRepository store = store();
        V1RuntimeEventServiceImpl service = service(store);
        when(store.eventHash(7L, "event-versioned-usage")).thenReturn(null);
        when(store.dispatch(7L, "dispatch-1"))
                .thenReturn(new RuntimeEventRepository.DispatchRow(1L, 0L, "active", 1));

        service.accept(event(1, "event-versioned-usage", usagePayload("model-versioned")));

        ArgumentCaptor<String> usage = ArgumentCaptor.forClass(String.class);
        verify(store)
                .insertUsage(
                        anyLong(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        usage.capture(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any());
        JsonNode persisted = MAPPER.readTree(usage.getValue());
        assertEquals("eval-1", persisted.path("eval_id").asText());
        assertEquals("prompt-v1", persisted.path("prompt_version").asText());
        assertEquals("rubric-v1", persisted.path("rubric_version").asText());
        assertEquals("route-v1", persisted.path("route_version").asText());
        assertEquals("price-v1", persisted.path("price_version").asText());
        assertEquals("budget-v1", persisted.path("budget_policy_version").asText());
        assertEquals("CNY", persisted.path("currency").asText());
    }

    private static RuntimeEventRepository store() {
        RuntimeEventRepository store = mock(RuntimeEventRepository.class);
        when(store.runExists(7L)).thenReturn(true);
        when(store.eventHash(7L, "event-planner")).thenReturn(null);
        when(store.eventHash(7L, "event-composer")).thenReturn(null);
        when(store.eventHash(7L, "event-legacy-usage")).thenReturn(null);
        return store;
    }

    private static V1RuntimeEventServiceImpl service(RuntimeEventRepository store) {
        return new V1RuntimeEventServiceImpl(provider(store), () -> 100L);
    }

    private static V1RunEvent event(long sequence, String eventId, JsonNode payload) {
        return new V1RunEvent(
                "v1",
                "7",
                "dispatch-1",
                1,
                eventId,
                sequence,
                "run-request",
                "trace-1",
                "hash-" + sequence,
                Instant.parse("2026-11-12T00:00:00Z"),
                "run.model_usage",
                payload);
    }

    private static ObjectNode usagePayload(String modelCallId) {
        ObjectNode payload = MAPPER.createObjectNode();
        if (modelCallId != null) payload.put("model_call_id", modelCallId);
        payload.put("scene", "agent_run");
        payload.put("provider_code", "deterministic");
        payload.put("model_name", "deterministic-local-v1");
        payload.put("eval_id", "eval-1");
        payload.put("prompt_version", "prompt-v1");
        payload.put("rubric_version", "rubric-v1");
        payload.put("route_version", "route-v1");
        payload.put("price_version", "price-v1");
        payload.put("budget_policy_version", "budget-v1");
        payload.put("status", "success");
        payload.put("latency_ms", 1);
        payload.putObject("usage")
                .put("input_tokens", 1)
                .put("output_tokens", 1)
                .put("cached_input_tokens", 0)
                .put("total_tokens", 2);
        payload.putObject("cost").put("amount", 0).put("currency", "CNY");
        return payload;
    }

    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }
}
