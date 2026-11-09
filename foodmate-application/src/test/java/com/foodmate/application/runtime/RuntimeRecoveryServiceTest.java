package com.foodmate.application.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.foodmate.application.runtime.admission.AgentAdmissionService;
import com.foodmate.application.runtime.port.out.RuntimeRecoveryRepository;
import com.foodmate.application.runtime.port.out.RuntimeRecoveryRepository.CheckpointFact;
import com.foodmate.application.runtime.port.out.RuntimeRecoveryRepository.RecoveryRun;
import com.foodmate.application.runtime.service.RuntimeRecoveryService;
import com.foodmate.application.runtime.service.impl.RuntimeRecoveryServiceImpl;
import com.foodmate.shared.id.IdGenerator;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;

class RuntimeRecoveryServiceTest {
    @Test
    void recoveryCreatesNewAttemptWithReconciliationContext() throws Exception {
        RuntimeRecoveryRepository store = Mockito.mock(RuntimeRecoveryRepository.class);
        AgentAdmissionService admission = Mockito.mock(AgentAdmissionService.class);
        IdGenerator ids = Mockito.mock(IdGenerator.class);
        ObjectProvider<RuntimeRecoveryRepository> provider = Mockito.mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(store);
        when(ids.nextId()).thenReturn(100L, 101L);
        when(admission.admit("1", 7L, 9L, 10))
                .thenReturn(
                        new AgentAdmissionService.Admission(
                                AgentAdmissionService.State.ACTIVE, List.of()));
        Instant deadline = Instant.now().plusSeconds(60);
        when(store.lockRun(1L, 7L))
                .thenReturn(
                        new RecoveryRun(
                                "executing",
                                9L,
                                12L,
                                "d1",
                                1,
                                3L,
                                deadline,
                                2,
                                """
                                {"run_id":"1","dispatch_id":"d1","attempt":1,
                                 "request_id":"req-old","deadline_at":"%s",
                                 "runtime_options":{"budget_snapshot":{"revision":2}}}
                                """
                                        .formatted(deadline)));
        when(store.completedInvocationIds(1L)).thenReturn(List.of("inv-1"));
        when(store.completedToolResults(1L))
                .thenReturn(
                        List.of(
                                "{\"proposal_id\":\"p1\",\"invocation_id\":\"inv-1\","
                                        + "\"task_id\":\"task-1\","
                                        + "\"request_hash\":\"sha256:p1\",\"status\":\"succeeded\","
                                        + "\"error_code\":\"\",\"rows\":[]}"));
        when(store.latestCheckpoint(1L, "d1"))
                .thenReturn(
                        new CheckpointFact(
                                4,
                                "sha256:checkpoint",
                                2,
                                "tool_wait",
                                "[\"inv-1\"]",
                                "{\"task_plan_version\":\"task-plan-v1\",\"tasks\":["
                                        + "{\"task_id\":\"task-1\",\"source_order\":1,"
                                        + "\"task_text\":\"query diet\",\"intent\":\"analysis\","
                                        + "\"confidence\":0.9,\"entities\":{},\"missing_slots\":[],"
                                        + "\"risk_level\":\"low\",\"depends_on\":[]},"
                                        + "{\"task_id\":\"task-2\",\"source_order\":2,"
                                        + "\"task_text\":\"make plan\",\"intent\":\"planning\","
                                        + "\"confidence\":0.9,\"entities\":{},\"missing_slots\":[],"
                                        + "\"risk_level\":\"low\",\"depends_on\":[\"task-1\"]}]}",
                                "task-2",
                                "[\"task-1\"]",
                                "[]",
                                "[]",
                                "[\"task-2\"]",
                                "sha256:results"));

        RuntimeRecoveryService service =
                new RuntimeRecoveryServiceImpl(provider, ids, admission, 10);
        RuntimeRecoveryService.RecoveryResult result =
                service.recover(
                        new RuntimeRecoveryService.RecoveryCommand(
                                7L, 1L, 4, "sha256:checkpoint", List.of("inv-1")));

        assertEquals("1", result.runId());
        assertEquals(2, result.attempt());
        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(store)
                .insertOutbox(
                        anyLong(),
                        anyLong(),
                        anyLong(),
                        any(),
                        anyInt(),
                        any(),
                        anyLong(),
                        payload.capture(),
                        any());
        String body = payload.getValue();
        assertEquals(
                "d1",
                new ObjectMapper()
                        .readTree(body)
                        .path("recovery_context")
                        .path("previous_dispatch_id")
                        .asText());
        assertEquals(
                1,
                new ObjectMapper()
                        .readTree(body)
                        .path("recovery_context")
                        .path("previous_attempt")
                        .asInt());
        assertEquals(
                "inv-1",
                new ObjectMapper()
                        .readTree(body)
                        .path("recovery_context")
                        .path("completed_tool_results")
                        .get(0)
                        .path("invocation_id")
                        .asText());
        var taskPlan = new ObjectMapper().readTree(body).path("recovery_context").path("task_plan");
        assertEquals("completed", taskPlan.path("tasks").get(0).path("status").asText());
        assertEquals("waiting_result", taskPlan.path("tasks").get(1).path("status").asText());
        verify(store).expireDispatch(12L);
        verify(store).expireOutbox(12L);
    }

    @Test
    void persistedCheckpointTriggerBuildsRecoveryRequestFromJavaFact() {
        RuntimeRecoveryRepository store = Mockito.mock(RuntimeRecoveryRepository.class);
        AgentAdmissionService admission = Mockito.mock(AgentAdmissionService.class);
        IdGenerator ids = Mockito.mock(IdGenerator.class);
        ObjectProvider<RuntimeRecoveryRepository> provider = Mockito.mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(store);
        when(ids.nextId()).thenReturn(100L, 101L);
        when(admission.admit("1", 7L, 9L, 10))
                .thenReturn(
                        new AgentAdmissionService.Admission(
                                AgentAdmissionService.State.ACTIVE, List.of()));
        Instant deadline = Instant.now().plusSeconds(60);
        RecoveryRun run =
                new RecoveryRun(
                        "executing",
                        9L,
                        12L,
                        "d1",
                        1,
                        3L,
                        deadline,
                        2,
                        "{\"run_id\":\"1\",\"dispatch_id\":\"d1\",\"attempt\":1,\"deadline_at\":\""
                                + deadline
                                + "\"}");
        when(store.lockRun(1L, 7L)).thenReturn(run);
        when(store.latestCheckpoint(1L, "d1"))
                .thenReturn(new CheckpointFact(4, "sha256:checkpoint", 2, "execution", "[]"));
        when(store.completedInvocationIds(1L)).thenReturn(List.of());

        RuntimeRecoveryService service =
                new RuntimeRecoveryServiceImpl(provider, ids, admission, 10);
        RuntimeRecoveryService.RecoveryResult result =
                service.recoverFromPersistedCheckpoint(7L, 1L);

        assertEquals(2, result.attempt());
        verify(store, org.mockito.Mockito.atLeastOnce()).latestCheckpoint(1L, "d1");
    }

    @Test
    void confirmedApprovalRecoveryKeepsWaitingTaskAndOriginalProposalInput() throws Exception {
        RuntimeRecoveryRepository store = Mockito.mock(RuntimeRecoveryRepository.class);
        AgentAdmissionService admission = Mockito.mock(AgentAdmissionService.class);
        IdGenerator ids = Mockito.mock(IdGenerator.class);
        ObjectProvider<RuntimeRecoveryRepository> provider = Mockito.mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(store);
        when(ids.nextId()).thenReturn(100L, 101L);
        when(admission.admit("1", 7L, 9L, 10))
                .thenReturn(
                        new AgentAdmissionService.Admission(
                                AgentAdmissionService.State.ACTIVE, List.of()));
        Instant deadline = Instant.now().plusSeconds(60);
        when(store.lockRun(1L, 7L))
                .thenReturn(
                        new RecoveryRun(
                                "waiting_user",
                                9L,
                                12L,
                                "d1",
                                1,
                                3L,
                                deadline,
                                2,
                                "{\"run_id\":\"1\",\"dispatch_id\":\"d1\",\"attempt\":1,"
                                        + "\"deadline_at\":\""
                                        + deadline
                                        + "\"}"));
        when(store.latestCheckpoint(1L, "d1"))
                .thenReturn(
                        new CheckpointFact(
                                4,
                                "sha256:checkpoint",
                                2,
                                "execution",
                                "[]",
                                "{\"task_plan_version\":\"task-plan-v1\",\"tasks\":["
                                        + "{\"task_id\":\"task-1\",\"source_order\":1,"
                                        + "\"task_text\":\"记录午餐\",\"intent\":\"record\","
                                        + "\"confidence\":0.9,\"entities\":{},\"missing_slots\":[],"
                                        + "\"risk_level\":\"low\",\"depends_on\":[],"
                                        + "\"status\":\"waiting_confirmation\","
                                        + "\"preview\":{\"confirmation_ref\":\"1001\"}}]}",
                                null,
                                "[]",
                                "[]",
                                "[]",
                                "[\"task-1\"]",
                                "sha256:results"));
        when(store.completedInvocationIds(1L)).thenReturn(List.of());
        when(store.completedToolResults(1L)).thenReturn(List.of());
        when(store.confirmedProposalPayloads(1L, List.of("1001")))
                .thenReturn(
                        List.of(
                                "{\"proposal_id\":\"p1\",\"task_id\":\"task-1\","
                                        + "\"tool_name\":\"food_log_writer\","
                                        + "\"confirmation_ref\":\"1001\","
                                        + "\"input\":{\"items\":[]},"
                                        + "\"payload\":{\"invocation_id\":\"original\","
                                        + "\"idempotency_key\":\"food-key\"}}"));

        RuntimeRecoveryService service =
                new RuntimeRecoveryServiceImpl(provider, ids, admission, 10);
        RuntimeRecoveryService.RecoveryResult result =
                service.recoverFromPersistedCheckpoint(7L, 1L, List.of("1001"), List.of());

        assertEquals(2, result.attempt());
        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(store)
                .insertOutbox(
                        anyLong(),
                        anyLong(),
                        anyLong(),
                        any(),
                        anyInt(),
                        any(),
                        anyLong(),
                        payload.capture(),
                        any());
        var recovery = new ObjectMapper().readTree(payload.getValue()).path("recovery_context");
        assertEquals("1001", recovery.path("confirmed_approval_request_ids").get(0).asText());
        assertEquals(
                "1001",
                recovery.path("confirmed_tool_proposals").get(0).path("confirmation_ref").asText());
        assertEquals(
                "waiting_confirmation",
                recovery.path("task_plan").path("tasks").get(0).path("status").asText());
        assertEquals(
                "1001",
                recovery.path("task_plan")
                        .path("tasks")
                        .get(0)
                        .path("preview")
                        .path("confirmation_ref")
                        .asText());
    }

    @Test
    void terminalRunCannotBeRecovered() {
        RuntimeRecoveryRepository store = Mockito.mock(RuntimeRecoveryRepository.class);
        ObjectProvider<RuntimeRecoveryRepository> provider = Mockito.mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(store);
        when(store.lockRun(1L, 7L))
                .thenReturn(
                        new RecoveryRun(
                                "completed",
                                9L,
                                12L,
                                "d1",
                                1,
                                3L,
                                Instant.now().plusSeconds(60),
                                2,
                                "{}"));

        RuntimeRecoveryService service =
                new RuntimeRecoveryServiceImpl(
                        provider,
                        Mockito.mock(IdGenerator.class),
                        Mockito.mock(AgentAdmissionService.class),
                        10);

        assertEquals(
                "RECOVERY_RUN_TERMINAL",
                assertThrows(
                                com.foodmate.shared.runtime.RuntimeException.class,
                                () ->
                                        service.recover(
                                                new RuntimeRecoveryService.RecoveryCommand(
                                                        7L, 1L, 1, "sha256:x", List.of())))
                        .code());
    }

    @Test
    void nonRetryableFailedRunCannotBeRetried() {
        RuntimeRecoveryRepository store = Mockito.mock(RuntimeRecoveryRepository.class);
        ObjectProvider<RuntimeRecoveryRepository> provider = Mockito.mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(store);
        when(store.lockRun(1L, 7L))
                .thenReturn(
                        new RecoveryRun(
                                "failed",
                                9L,
                                12L,
                                "d1",
                                1,
                                3L,
                                Instant.now().plusSeconds(60),
                                2,
                                "{\"run_id\":\"1\"}",
                                false));

        RuntimeRecoveryService service =
                new RuntimeRecoveryServiceImpl(
                        provider,
                        Mockito.mock(IdGenerator.class),
                        Mockito.mock(AgentAdmissionService.class),
                        10);

        assertEquals(
                "RUNTIME_RETRY_NOT_ALLOWED",
                assertThrows(
                                com.foodmate.shared.runtime.RuntimeException.class,
                                () -> service.retryFailedRun(7L, 1L))
                        .code());
    }

    @Test
    void retryableFailedRunWithoutCheckpointCreatesFreshAttempt() throws Exception {
        RuntimeRecoveryRepository store = Mockito.mock(RuntimeRecoveryRepository.class);
        AgentAdmissionService admission = Mockito.mock(AgentAdmissionService.class);
        IdGenerator ids = Mockito.mock(IdGenerator.class);
        ObjectProvider<RuntimeRecoveryRepository> provider = Mockito.mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(store);
        when(ids.nextId()).thenReturn(100L, 101L);
        when(admission.admit("1", 7L, 9L, 10))
                .thenReturn(
                        new AgentAdmissionService.Admission(
                                AgentAdmissionService.State.ACTIVE, List.of()));
        Instant deadline = Instant.now().plusSeconds(60);
        when(store.lockRun(1L, 7L))
                .thenReturn(
                        new RecoveryRun(
                                "failed",
                                9L,
                                12L,
                                "d1",
                                1,
                                3L,
                                deadline,
                                2,
                                "{\"run_id\":\"1\",\"dispatch_id\":\"d1\",\"attempt\":1,\"request_id\":\"req-old\",\"deadline_at\":\""
                                        + deadline
                                        + "\"}",
                                true));
        when(store.latestCheckpoint(1L, "d1")).thenReturn(null);

        RuntimeRecoveryService service =
                new RuntimeRecoveryServiceImpl(provider, ids, admission, 10);
        RuntimeRecoveryService.RecoveryResult result = service.retryFailedRun(7L, 1L);

        assertEquals(2, result.attempt());
        assertNotEquals("d1", result.dispatchId());
        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(store)
                .insertOutbox(
                        anyLong(),
                        anyLong(),
                        anyLong(),
                        any(),
                        anyInt(),
                        any(),
                        anyLong(),
                        payload.capture(),
                        any());
        ObjectMapper mapper = new ObjectMapper();
        assertEquals(2, mapper.readTree(payload.getValue()).path("attempt").asInt());
        assertNotEquals("req-old", mapper.readTree(payload.getValue()).path("request_id").asText());
    }

    @Test
    void retryableFailedRunRejectsWhenRetryLimitIsReached() {
        RuntimeRecoveryRepository store = Mockito.mock(RuntimeRecoveryRepository.class);
        ObjectProvider<RuntimeRecoveryRepository> provider = Mockito.mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(store);
        when(store.lockRun(1L, 7L))
                .thenReturn(
                        new RecoveryRun(
                                "failed",
                                9L,
                                12L,
                                "d1",
                                3,
                                3L,
                                Instant.now().plusSeconds(60),
                                2,
                                "{\"run_id\":\"1\"}",
                                true,
                                2));

        RuntimeRecoveryService service =
                new RuntimeRecoveryServiceImpl(
                        provider,
                        Mockito.mock(IdGenerator.class),
                        Mockito.mock(AgentAdmissionService.class),
                        10);

        assertEquals(
                "RUNTIME_RETRY_LIMIT_EXCEEDED",
                assertThrows(
                                com.foodmate.shared.runtime.RuntimeException.class,
                                () -> service.retryFailedRun(7L, 1L))
                        .code());
    }

    @Test
    void retryableFailedRunWithCheckpointReusesCompletedResults() throws Exception {
        RuntimeRecoveryRepository store = Mockito.mock(RuntimeRecoveryRepository.class);
        AgentAdmissionService admission = Mockito.mock(AgentAdmissionService.class);
        IdGenerator ids = Mockito.mock(IdGenerator.class);
        ObjectProvider<RuntimeRecoveryRepository> provider = Mockito.mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(store);
        when(ids.nextId()).thenReturn(100L, 101L);
        when(admission.admit("1", 7L, 9L, 10))
                .thenReturn(
                        new AgentAdmissionService.Admission(
                                AgentAdmissionService.State.ACTIVE, List.of()));
        Instant deadline = Instant.now().plusSeconds(60);
        when(store.lockRun(1L, 7L))
                .thenReturn(
                        new RecoveryRun(
                                "failed",
                                9L,
                                12L,
                                "d1",
                                1,
                                3L,
                                deadline,
                                2,
                                "{\"run_id\":\"1\",\"dispatch_id\":\"d1\",\"attempt\":1,\"deadline_at\":\""
                                        + deadline
                                        + "\"}",
                                true));
        when(store.latestCheckpoint(1L, "d1"))
                .thenReturn(
                        new CheckpointFact(
                                4,
                                "sha256:checkpoint",
                                2,
                                "tool_wait",
                                "[\"inv-1\"]",
                                null,
                                null,
                                "[]",
                                "[]",
                                "[]",
                                "[]",
                                null,
                                "{\"model_calls\":1,\"total_tokens\":123,\"cost_cny\":0.10}"));
        when(store.completedInvocationIds(1L)).thenReturn(List.of("inv-1"));
        when(store.completedToolResults(1L))
                .thenReturn(
                        List.of(
                                "{\"proposal_id\":\"p1\",\"invocation_id\":\"inv-1\",\"request_hash\":\"sha256:p1\",\"status\":\"succeeded\",\"rows\":[]}"));

        RuntimeRecoveryService service =
                new RuntimeRecoveryServiceImpl(provider, ids, admission, 10);
        RuntimeRecoveryService.RecoveryResult result = service.retryFailedRun(7L, 1L);

        assertEquals(2, result.attempt());
        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(store)
                .insertOutbox(
                        anyLong(),
                        anyLong(),
                        anyLong(),
                        any(),
                        anyInt(),
                        any(),
                        anyLong(),
                        payload.capture(),
                        any());
        ObjectMapper mapper = new ObjectMapper();
        var recovery = mapper.readTree(payload.getValue()).path("recovery_context");
        assertEquals("d1", recovery.path("previous_dispatch_id").asText());
        assertEquals("inv-1", recovery.path("completed_invocation_ids").get(0).asText());
        assertEquals(
                "succeeded",
                recovery.path("completed_tool_results").get(0).path("status").asText());
        assertEquals(1, recovery.path("model_totals").path("model_calls").asInt());
        assertEquals(123, recovery.path("model_totals").path("total_tokens").asInt());
    }

    @Test
    void retryableFailedRunRejectsNullModelTotalsInCheckpoint() {
        RuntimeRecoveryRepository store = Mockito.mock(RuntimeRecoveryRepository.class);
        AgentAdmissionService admission = Mockito.mock(AgentAdmissionService.class);
        IdGenerator ids = Mockito.mock(IdGenerator.class);
        ObjectProvider<RuntimeRecoveryRepository> provider = Mockito.mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(store);
        when(admission.admit("1", 7L, 9L, 10))
                .thenReturn(
                        new AgentAdmissionService.Admission(
                                AgentAdmissionService.State.ACTIVE, List.of()));
        Instant deadline = Instant.now().plusSeconds(60);
        when(store.lockRun(1L, 7L))
                .thenReturn(
                        new RecoveryRun(
                                "failed",
                                9L,
                                12L,
                                "d1",
                                1,
                                3L,
                                deadline,
                                2,
                                "{\"run_id\":\"1\",\"dispatch_id\":\"d1\",\"attempt\":1,\"deadline_at\":\""
                                        + deadline
                                        + "\"}",
                                true));
        when(store.latestCheckpoint(1L, "d1"))
                .thenReturn(
                        new CheckpointFact(
                                4,
                                "sha256:checkpoint",
                                2,
                                "tool_wait",
                                "[]",
                                null,
                                null,
                                "[]",
                                "[]",
                                "[]",
                                "[]",
                                null,
                                "null"));
        when(store.completedInvocationIds(1L)).thenReturn(List.of());
        when(store.completedToolResults(1L)).thenReturn(List.of());

        RuntimeRecoveryService service =
                new RuntimeRecoveryServiceImpl(provider, ids, admission, 10);

        assertEquals(
                "RECOVERY_CONTEXT_INVALID",
                assertThrows(
                                com.foodmate.shared.runtime.RuntimeException.class,
                                () -> service.retryFailedRun(7L, 1L))
                        .code());
    }
}
