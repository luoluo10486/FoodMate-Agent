package com.foodmate.application.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.foodmate.application.runtime.admission.AgentAdmissionService;
import com.foodmate.application.runtime.port.out.BudgetExtensionRepository;
import com.foodmate.application.runtime.port.out.BudgetExtensionRepository.DispatchResult;
import com.foodmate.application.runtime.port.out.BudgetExtensionRepository.ExistingExtension;
import com.foodmate.application.runtime.port.out.BudgetExtensionRepository.PreviousDispatch;
import com.foodmate.application.runtime.port.out.BudgetExtensionRepository.RunRow;
import com.foodmate.application.runtime.port.out.BudgetExtensionRepository.Snapshot;
import com.foodmate.application.runtime.service.BudgetExtensionService;
import com.foodmate.application.runtime.service.impl.BudgetExtensionServiceImpl;
import com.foodmate.shared.id.IdGenerator;
import com.foodmate.shared.runtime.enums.RunStatus;
import java.math.BigDecimal;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;

/** 预算确认、幂等和新 dispatch 入队契约测试。 */
class BudgetExtensionServiceImplTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @Test
    void confirmationAppendsSnapshotAndQueuesExtendedDispatch() throws Exception {
        BudgetExtensionRepository store = Mockito.mock(BudgetExtensionRepository.class);
        IdGenerator ids = Mockito.mock(IdGenerator.class);
        AgentAdmissionService admission = Mockito.mock(AgentAdmissionService.class);
        Snapshot current = snapshot(2, 1000, "0.50");
        Instant deadline = Instant.now().plusSeconds(120);
        when(store.lockRun(1L, 7L))
                .thenReturn(new RunRow(RunStatus.COMPLETED.code(), "safety_degraded", 9L));
        when(store.findConfirmed(1L, "sha256:confirm")).thenReturn(null);
        when(store.lockLatestSnapshot(1L)).thenReturn(current);
        when(store.nextExtensionNo(1L)).thenReturn(3);
        when(store.lockPreviousDispatch(1L))
                .thenReturn(
                        new PreviousDispatch(
                                11L,
                                4,
                                8L,
                                "{\"run_id\":\"1\",\"dispatch_id\":\"old\","
                                        + "\"attempt\":4,\"request_id\":\"old-req\","
                                        + "\"deadline_at\":\""
                                        + deadline
                                        + "\",\"runtime_options\":{"
                                        + "\"budget_snapshot\":{\"max_total_tokens\":1000,"
                                        + "\"max_cost_cny\":0.50,\"revision\":2}},"
                                        + "\"request_hash\":\"sha256:old\"}"));
        when(ids.nextId()).thenReturn(100L, 101L, 102L, 103L);
        when(admission.admit("1", 7L, 9L, 20))
                .thenReturn(
                        new AgentAdmissionService.Admission(
                                AgentAdmissionService.State.QUEUED, java.util.List.of()));

        BudgetExtensionService service = service(store, ids, admission, 2000, "1.00");
        BudgetExtensionService.ExtensionResult result =
                service.confirm(7L, 1L, 500, new BigDecimal("0.25"), "sha256:confirm");

        assertEquals("1", result.runId());
        assertEquals(5, result.attempt());
        assertEquals(3, result.budgetRevision());
        assertEquals("queued", result.status());
        verify(store)
                .insertExtension(
                        eq(100L),
                        eq(1L),
                        eq(3),
                        eq(500),
                        eq(new BigDecimal("0.25")),
                        eq("sha256:confirm"),
                        any(Instant.class));
        verify(store)
                .insertSnapshot(
                        eq(101L),
                        eq(1L),
                        eq(3),
                        eq(1500),
                        eq(new BigDecimal("0.75")),
                        eq(current),
                        eq("sha256:confirm"));
        verify(store).expireDispatch(11L);
        verify(store).expireOutbox(11L);

        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> requestHash = ArgumentCaptor.forClass(String.class);
        verify(store)
                .insertOutbox(
                        eq(103L),
                        eq(102L),
                        eq(1L),
                        eq(result.dispatchId()),
                        eq(5),
                        any(Instant.class),
                        eq(9L),
                        payload.capture(),
                        requestHash.capture());
        JsonNode body = mapper.readTree(payload.getValue());
        assertEquals(result.dispatchId(), body.path("dispatch_id").asText());
        assertEquals(5, body.path("attempt").asInt());
        assertEquals(
                1500,
                body.path("runtime_options")
                        .path("budget_snapshot")
                        .path("max_total_tokens")
                        .asInt());
        assertEquals(
                new BigDecimal("0.75"),
                body.path("runtime_options")
                        .path("budget_snapshot")
                        .path("max_cost_cny")
                        .decimalValue());
        assertEquals(
                3, body.path("runtime_options").path("budget_snapshot").path("revision").asInt());
        assertEquals(requestHash.getValue(), body.path("request_hash").asText());
        verify(admission).admit("1", 7L, 9L, 20);
        verify(store).markOutboxQueued(1L, result.dispatchId(), 20);
        verify(store).markRunQueued(1L, 102L);
    }

    @Test
    void repeatedConfirmationReturnsExistingDispatchWithoutMutation() {
        BudgetExtensionRepository store = Mockito.mock(BudgetExtensionRepository.class);
        IdGenerator ids = Mockito.mock(IdGenerator.class);
        AgentAdmissionService admission = Mockito.mock(AgentAdmissionService.class);
        when(store.lockRun(1L, 7L))
                .thenReturn(new RunRow(RunStatus.COMPLETED.code(), "safety_degraded", 9L));
        when(store.findConfirmed(1L, "sha256:confirm"))
                .thenReturn(new ExistingExtension(500, new BigDecimal("0.25"), 3));
        when(store.latestDispatchResult(1L)).thenReturn(new DispatchResult("d-current", 5, 3));

        BudgetExtensionService.ExtensionResult result =
                service(store, ids, admission, 2000, "1.00")
                        .confirm(7L, 1L, 500, new BigDecimal("0.25"), "sha256:confirm");

        assertEquals(
                new BudgetExtensionService.ExtensionResult("1", "d-current", 5, 3, "queued"),
                result);
        verify(store, never()).lockLatestSnapshot(1L);
        verify(store, never())
                .insertSnapshot(anyLong(), anyLong(), eq(3), eq(1500), any(), any(), anyString());
        verify(ids, never()).nextId();
        verify(admission, never()).admit(anyString(), anyLong(), anyLong(), any(Integer.class));
    }

    @Test
    void repeatedConfirmationWithDifferentBudgetIsRejected() {
        BudgetExtensionRepository store = Mockito.mock(BudgetExtensionRepository.class);
        when(store.lockRun(1L, 7L))
                .thenReturn(new RunRow(RunStatus.COMPLETED.code(), "safety_degraded", 9L));
        when(store.findConfirmed(1L, "sha256:confirm"))
                .thenReturn(new ExistingExtension(500, new BigDecimal("0.25"), 3));

        com.foodmate.shared.runtime.RuntimeException exception =
                assertThrows(
                        com.foodmate.shared.runtime.RuntimeException.class,
                        () ->
                                service(
                                                store,
                                                Mockito.mock(IdGenerator.class),
                                                Mockito.mock(AgentAdmissionService.class),
                                                2000,
                                                "1.00")
                                        .confirm(
                                                7L,
                                                1L,
                                                500,
                                                new BigDecimal("0.30"),
                                                "sha256:confirm"));

        assertEquals("BUDGET_CONFIRMATION_INVALID", exception.code());
    }

    @Test
    void invalidExtensionLimitIsRejectedBeforeReadingRun() {
        BudgetExtensionRepository store = Mockito.mock(BudgetExtensionRepository.class);

        com.foodmate.shared.runtime.RuntimeException exception =
                assertThrows(
                        com.foodmate.shared.runtime.RuntimeException.class,
                        () ->
                                service(
                                                store,
                                                Mockito.mock(IdGenerator.class),
                                                Mockito.mock(AgentAdmissionService.class),
                                                2000,
                                                "1.00")
                                        .confirm(
                                                7L,
                                                1L,
                                                2001,
                                                new BigDecimal("0.25"),
                                                "sha256:confirm"));

        assertEquals("BUDGET_EXTENSION_LIMIT_EXCEEDED", exception.code());
        verify(store, never()).lockRun(1L, 7L);
    }

    @Test
    void completedRunWithoutSafetyDegradedResultCannotExtendBudget() {
        BudgetExtensionRepository store = Mockito.mock(BudgetExtensionRepository.class);
        when(store.lockRun(1L, 7L))
                .thenReturn(new RunRow(RunStatus.COMPLETED.code(), "success", 9L));

        com.foodmate.shared.runtime.RuntimeException exception =
                assertThrows(
                        com.foodmate.shared.runtime.RuntimeException.class,
                        () ->
                                service(
                                                store,
                                                Mockito.mock(IdGenerator.class),
                                                Mockito.mock(AgentAdmissionService.class),
                                                2000,
                                                "1.00")
                                        .confirm(
                                                7L,
                                                1L,
                                                500,
                                                new BigDecimal("0.25"),
                                                "sha256:confirm"));

        assertEquals("RUNTIME_STATE_CONFLICT", exception.code());
        verify(store, never()).findConfirmed(1L, "sha256:confirm");
    }

    private BudgetExtensionService service(
            BudgetExtensionRepository store,
            IdGenerator ids,
            AgentAdmissionService admission,
            int maxTokens,
            String maxCost) {
        return new BudgetExtensionServiceImpl(
                provider(store),
                ids,
                admission,
                provider(null),
                maxTokens,
                new BigDecimal(maxCost),
                60);
    }

    private static Snapshot snapshot(int revision, int tokens, String cost) {
        return new Snapshot(
                revision,
                tokens,
                new BigDecimal(cost),
                2,
                1,
                1,
                12,
                8,
                30,
                120,
                30,
                900,
                "budget-v1");
    }

    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = Mockito.mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }
}
