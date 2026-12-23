package com.foodmate.application.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.foodmate.application.runtime.port.out.RuntimeEventRepository;
import com.foodmate.application.runtime.service.impl.V1RuntimeEventServiceImpl;
import com.foodmate.shared.runtime.V1RunEvent;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

class V1RuntimeAgentWriteTest {
    @Test
    void persistedHistoryCanBeReadWhileAnotherThreadHoldsTheServiceMonitor() throws Exception {
        RuntimeEventRepository store = mock(RuntimeEventRepository.class);
        when(store.events(42L)).thenReturn(List.of());
        when(store.status(42L)).thenReturn("completed");
        V1RuntimeEventServiceImpl service =
                new V1RuntimeEventServiceImpl(provider(store), () -> 1L);

        // 审批事务可能已持有 Run 行锁，读取历史时不能等待事件消费者的 JVM 锁。
        synchronized (service) {
            var read = CompletableFuture.supplyAsync(() -> service.events("42"));
            var status = CompletableFuture.supplyAsync(() -> service.status("42"));
            assertEquals(List.of(), read.get(3, TimeUnit.SECONDS));
            assertEquals("completed", status.get(3, TimeUnit.SECONDS));
        }
    }

    @Test
    void approvalCompletionIsIdempotentAndCreatesOnlyOneTerminalEventInMemory() {
        V1RuntimeEventServiceImpl service = new V1RuntimeEventServiceImpl(nullProvider(), () -> 1L);

        var first = service.completeAgentWrite(42L, 7L, 99L, "request-1", "trace-1", true);
        var replay = service.completeAgentWrite(42L, 7L, 99L, "request-1", "trace-1", true);

        assertEquals(false, first.duplicate());
        assertEquals(true, replay.duplicate());
        assertEquals("completed", service.status("42"));
        assertEquals(1, service.events("42").size());
        assertEquals("run.completed", service.events("42").getFirst().eventType());
        assertEquals("99", service.events("42").getFirst().payload().path("food_log_id").asText());
    }

    @Test
    void rejectedApprovalCompletesSafelyWithoutAResourceId() {
        V1RuntimeEventServiceImpl service = new V1RuntimeEventServiceImpl(nullProvider(), () -> 1L);

        service.completeAgentWrite(42L, 8L, null, "request-2", "trace-2", false);

        var event = service.events("42").getFirst();
        assertEquals("run.completed", event.eventType());
        assertEquals(true, event.payload().path("write_skipped").asBoolean());
        assertEquals(false, event.payload().has("food_log_id"));
    }

    @Test
    void chatHistoryExposesDurableSseCursorSeparatelyFromRuntimeEventId() {
        RuntimeEventRepository store = mock(RuntimeEventRepository.class);
        when(store.events(42L))
                .thenReturn(
                        List.of(
                                new RuntimeEventRepository.EventRow(
                                        "runtime-event-7",
                                        "sse-19",
                                        "dispatch-1",
                                        1,
                                        7,
                                        "run.planned",
                                        Instant.parse("2026-09-16T00:00:00Z"),
                                        "{}",
                                        "sha256:test")));
        V1RuntimeEventServiceImpl service =
                new V1RuntimeEventServiceImpl(provider(store), () -> 1L);

        var event = service.chatEvents("42").getFirst();

        assertEquals("runtime-event-7", event.eventId());
        assertEquals("sse-19", event.sseEventId());
    }

    @Test
    void mealPlanApprovalCompletionIncludesPlanAndShoppingListResources() {
        V1RuntimeEventServiceImpl service = new V1RuntimeEventServiceImpl(nullProvider(), () -> 1L);

        service.completeAgentWrite(
                42L, 10L, 99L, "request-4", "trace-4", "meal_plan", "save_plan", 100L, true);

        var event = service.events("42").getFirst();
        assertEquals("run.completed", event.eventType());
        assertEquals("99", event.payload().path("meal_plan_id").asText());
        assertEquals("100", event.payload().path("shopping_list_id").asText());
        assertEquals("已保存餐食计划并生成购物清单。", event.payload().path("answer").asText());
    }

    @Test
    void persistedApprovalCompletionIsDeduplicatedByTheEventFact() {
        RuntimeEventRepository store = mock(RuntimeEventRepository.class);
        AtomicReference<String> knownHash = new AtomicReference<>();
        when(store.runExists(42L)).thenReturn(true);
        when(store.status(42L)).thenReturn("waiting_user");
        when(store.activeDispatch(42L))
                .thenReturn(new RuntimeEventRepository.ActiveDispatch("dispatch-1", 1, 5));
        when(store.dispatch(42L, "dispatch-1"))
                .thenReturn(new RuntimeEventRepository.DispatchRow(1L, 5L, "active", 1));
        when(store.eventHash(42L, "approval-completed-9"))
                .thenAnswer(invocation -> knownHash.get());
        when(store.lockNextSseSequence(42L)).thenReturn(1L);
        when(store.assistantExists(42L)).thenReturn(true);
        var eventHash = new AtomicReference<String>();
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            V1RunEvent event = invocation.getArgument(2);
                            eventHash.set(event.requestHash());
                            knownHash.set(event.requestHash());
                            return null;
                        })
                .when(store)
                .insertEvent(anyLong(), anyLong(), any(), anyString());
        V1RuntimeEventServiceImpl service =
                new V1RuntimeEventServiceImpl(provider(store), () -> 1L);

        var first = service.completeAgentWrite(42L, 9L, 100L, "request-3", "trace-3", true);
        var replay = service.completeAgentWrite(42L, 9L, 100L, "request-3", "trace-3", true);

        assertEquals(false, first.duplicate());
        assertEquals(true, replay.duplicate());
        assertEquals(first.eventId(), replay.eventId());
        assertEquals("sha256:", eventHash.get().substring(0, 7));
        verify(store, org.mockito.Mockito.times(1))
                .insertEvent(anyLong(), anyLong(), any(), anyString());
        verify(store).updateRun(eq(42L), eq("completed"), anyString());
    }

    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }

    private static ObjectProvider<RuntimeEventRepository> nullProvider() {
        return new ObjectProvider<>() {
            @Override
            public RuntimeEventRepository getObject(Object... args) {
                return null;
            }

            @Override
            public RuntimeEventRepository getIfAvailable() {
                return null;
            }

            @Override
            public RuntimeEventRepository getIfUnique() {
                return null;
            }

            @Override
            public Stream<RuntimeEventRepository> orderedStream() {
                return Stream.empty();
            }

            @Override
            public Stream<RuntimeEventRepository> stream() {
                return Stream.empty();
            }
        };
    }
}
