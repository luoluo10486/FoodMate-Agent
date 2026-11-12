package com.foodmate.application.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.foodmate.application.runtime.port.out.ToolGatewayPort;
import com.foodmate.application.runtime.port.out.ToolInvocationControlPort;
import com.foodmate.application.runtime.service.ToolGatewayService;
import com.foodmate.application.runtime.service.impl.ToolGatewayServiceImpl;
import com.foodmate.shared.id.IdGenerator;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

class ToolInvocationControlGatewayTest {
    private final ToolGatewayPort store = Mockito.mock(ToolGatewayPort.class);
    private final ToolInvocationControlPort control = Mockito.mock(ToolInvocationControlPort.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final ToolInvocationControlPort.Fence fence =
            new ToolInvocationControlPort.Fence(2L, 3L, "dispatch-1", "fence-1");

    @Test
    void sqlClaimUsesOneAuditRecordAndCommitsTheResult() throws Exception {
        when(store.runContext(42L)).thenReturn(new ToolGatewayPort.RunContext(7L, 8L, 1L));
        when(store.runExists(42L)).thenReturn(true);
        when(store.executeRead("SELECT 1"))
                .thenReturn(List.of(JsonNodeFactory.instance.objectNode().put("value", 1)));
        when(control.claim(any()))
                .thenReturn(ToolInvocationControlPort.Claim.claimed(700L, "owner-1", fence));

        ToolGatewayService.ProposalResult result = gateway().execute(sqlProposal());

        assertEquals("succeeded", result.status());
        assertEquals("700", result.sqlAuditId());
        verify(store, never()).audit(any(ToolGatewayPort.Audit.class));
        ArgumentCaptor<ToolInvocationControlPort.Completion> completion =
                ArgumentCaptor.forClass(ToolInvocationControlPort.Completion.class);
        verify(control).complete(completion.capture());
        assertEquals(ToolInvocationControlPort.Kind.SQL, completion.getValue().kind());
        assertEquals(700L, completion.getValue().recordId());
        assertEquals("succeeded", completion.getValue().status());
        assertEquals(
                "database_query",
                mapper.readTree(completion.getValue().resultJson()).path("tool_name").asText());
    }

    @Test
    void completedInvocationIsReplayedWithoutExecutingSql() throws Exception {
        when(store.runContext(42L)).thenReturn(new ToolGatewayPort.RunContext(7L, 8L, 1L));
        ToolGatewayService.ProposalResult stored =
                new ToolGatewayService.ProposalResult(
                        "proposal-1",
                        "42",
                        "succeeded",
                        null,
                        List.of(JsonNodeFactory.instance.objectNode().put("value", 1)),
                        "700",
                        "database_query");
        when(control.claim(any()))
                .thenReturn(
                        ToolInvocationControlPort.Claim.replay(
                                700L, fence, mapper.writeValueAsString(stored), "succeeded"));

        ToolGatewayService.ProposalResult result = gateway().execute(sqlProposal());

        assertEquals("succeeded", result.status());
        assertEquals("700", result.sqlAuditId());
        verify(store, never()).executeRead(anyString());
        verify(control, never()).complete(any(ToolInvocationControlPort.Completion.class));
    }

    @Test
    void busyInvocationReturnsStableRuntimeUnavailableCode() {
        when(store.runContext(42L)).thenReturn(new ToolGatewayPort.RunContext(7L, 8L, 1L));
        when(control.claim(any()))
                .thenReturn(
                        ToolInvocationControlPort.Claim.rejected(
                                ToolInvocationControlPort.Decision.BUSY,
                                "RUNTIME_UNAVAILABLE",
                                "leased"));

        ToolGatewayService.ProposalResult result = gateway().execute(sqlProposal());

        assertEquals("failed", result.status());
        assertEquals("RUNTIME_UNAVAILABLE", result.errorCode());
        verify(store, never()).executeRead(anyString());
    }

    @Test
    void fenceCancellationIsReturnedToRuntime() {
        when(store.runContext(42L)).thenReturn(new ToolGatewayPort.RunContext(7L, 8L, 1L));
        when(store.runExists(42L)).thenReturn(true);
        when(store.executeRead("SELECT 1"))
                .thenReturn(List.of(JsonNodeFactory.instance.objectNode()));
        when(control.claim(any()))
                .thenReturn(ToolInvocationControlPort.Claim.claimed(700L, "owner-1", fence));
        when(control.complete(any()))
                .thenReturn(
                        new ToolInvocationControlPort.Completion(
                                ToolInvocationControlPort.Kind.SQL,
                                700L,
                                42L,
                                null,
                                fence,
                                "cancelled",
                                "RUN_CANCELLED",
                                null,
                                null,
                                null,
                                "proposal:proposal-1"));

        ToolGatewayService.ProposalResult result = gateway().execute(sqlProposal());

        assertEquals("cancelled", result.status());
        assertEquals("RUN_CANCELLED", result.errorCode());
    }

    private ToolGatewayService gateway() {
        return new ToolGatewayServiceImpl(
                store,
                (IdGenerator) () -> 99L,
                null,
                mapper,
                null,
                null,
                null,
                null,
                null,
                control);
    }

    private static ToolGatewayService.ProposalCommand sqlProposal() {
        return new ToolGatewayService.ProposalCommand(
                "proposal-1",
                "42",
                "sql_read",
                "v1",
                null,
                null,
                null,
                new ToolGatewayService.ProposalPayload("SELECT 1", "invocation-1", "key-1"),
                "request-hash",
                "dispatch-1",
                1);
    }
}
