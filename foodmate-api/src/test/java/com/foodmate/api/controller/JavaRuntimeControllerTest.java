package com.foodmate.api.controller;

import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.foodmate.api.advice.GlobalExceptionHandler;
import com.foodmate.api.controller.runtime.JavaRuntimeController;
import com.foodmate.application.runtime.service.JavaRuntimeCommandService;
import com.foodmate.shared.runtime.V1RunCommand;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class JavaRuntimeControllerTest {
    private final JavaRuntimeCommandService service = mock(JavaRuntimeCommandService.class);
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc =
                MockMvcBuilders.standaloneSetup(
                                new JavaRuntimeController(service, "v1", false, "", "", ""))
                        .setControllerAdvice(new GlobalExceptionHandler())
                        .build();
    }

    @Test
    void healthEndpointsExposeTypedJavaRuntimeStatus() throws Exception {
        mockMvc.perform(get("/foodmate/internal/health/live"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status", is("UP")))
                .andExpect(jsonPath("$.runtime", is("java")))
                .andExpect(jsonPath("$.phase", is("live")));
        mockMvc.perform(get("/foodmate/internal/health/ready"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.phase", is("protocol-shell")));
    }

    @Test
    void dispatchUsesV1PayloadAndReturnsSnakeCaseAcceptanceResponse() throws Exception {
        V1RunCommand command = command();
        when(service.dispatch(any()))
                .thenReturn(
                        new JavaRuntimeCommandService.Result(
                                command.runId(),
                                command.dispatchId(),
                                command.attempt(),
                                "completed"));

        mockMvc.perform(
                        post("/foodmate/internal/v1/runs")
                                .header("X-Contract-Version", "v1")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(mapper.writeValueAsString(command)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.success", is(true)))
                .andExpect(jsonPath("$.data.run_id", is("1001")))
                .andExpect(jsonPath("$.data.dispatch_id", is("dispatch-1")))
                .andExpect(jsonPath("$.data.attempt", is(1)))
                .andExpect(jsonPath("$.data.status", is("completed")));

        ArgumentCaptor<V1RunCommand> captor = ArgumentCaptor.forClass(V1RunCommand.class);
        verify(service).dispatch(captor.capture());
        org.junit.jupiter.api.Assertions.assertEquals("1001", captor.getValue().runId());
    }

    private V1RunCommand command() {
        return new V1RunCommand(
                "v1",
                "1001",
                "dispatch-1",
                1,
                "request-1",
                "trace-1",
                "sha256:request",
                Instant.parse("2099-01-01T00:00:00Z"),
                new V1RunCommand.V1Message("message-1", "hello", List.of()),
                new V1RunCommand.AuthorizedContext(
                        "session-1",
                        "Asia/Shanghai",
                        "zh-CN",
                        "v1",
                        List.of(),
                        null,
                        List.of(),
                        null,
                        "private"),
                new V1RunCommand.RuntimeOptions(
                        "prompt-v1",
                        12,
                        true,
                        new V1RunCommand.BudgetSnapshot(
                                12000,
                                new BigDecimal("5"),
                                2,
                                1,
                                1,
                                12,
                                12,
                                30,
                                120,
                                30,
                                900,
                                1,
                                "fixture-v1")),
                null);
    }
}
