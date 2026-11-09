package com.foodmate.application.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.foodmate.application.runtime.model.DeterministicChatModelPort;
import com.foodmate.application.runtime.model.DeterministicEmbeddingPort;
import com.foodmate.application.runtime.model.ModelBudgetGuard;
import com.foodmate.application.runtime.model.ModelCostCalculator;
import com.foodmate.application.runtime.port.out.ChatModelPort;
import com.foodmate.application.runtime.port.out.EmbeddingPort;
import com.foodmate.application.runtime.port.out.ModelGovernanceRepository.ModelGovernanceSnapshot;
import com.foodmate.application.runtime.port.out.ModelProviderException;
import com.foodmate.application.runtime.port.out.ModelUsage;
import com.foodmate.application.runtime.service.ModelGovernanceService;
import com.foodmate.application.runtime.service.ModelInvocationService;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Phase 3 首个迭代的模型端口、deterministic provider 和预算契约测试。 */
class ModelInvocationServiceTest {
    @Test
    void deterministicChatIsStableAndReportsUsage() {
        DeterministicChatModelPort port = new DeterministicChatModelPort();
        ChatModelPort.ChatRequest request = chatRequest("deterministic", "stub-chat-v1");

        ChatModelPort.ChatResponse first = port.complete(request);
        ChatModelPort.ChatResponse second = port.complete(request);

        assertEquals("deterministic:composer", first.content());
        assertEquals(first, second);
        assertEquals(5, first.usage().inputTokens());
        assertTrue(first.providerRequestId().startsWith("det-"));
    }

    @Test
    void deterministicEmbeddingIsStableAndNormalized() {
        DeterministicEmbeddingPort port = new DeterministicEmbeddingPort();
        EmbeddingPort.EmbeddingRequest request =
                new EmbeddingPort.EmbeddingRequest(
                        "knowledge_index",
                        "deterministic",
                        "stub-embed-v1",
                        List.of("apple", "banana"),
                        8,
                        Instant.now().plusSeconds(30),
                        Duration.ofSeconds(1),
                        "trace-1");

        EmbeddingPort.EmbeddingResponse first = port.embed(request);
        EmbeddingPort.EmbeddingResponse second = port.embed(request);

        assertEquals(first, second);
        assertEquals(2, first.vectors().size());
        assertEquals(8, first.vectors().getFirst().size());
        double norm =
                Math.sqrt(
                        first.vectors().getFirst().stream()
                                .mapToDouble(value -> value * value)
                                .sum());
        assertEquals(1.0, norm, 0.000001);
        assertEquals(11, first.usage().inputTokens());
    }

    @Test
    void cloudCostUsesAuditedPriceAndCachedTokens() {
        BigDecimal cost =
                ModelCostCalculator.calculate(
                        "cloud_primary",
                        new ModelUsage(100, 50, 25),
                        new BigDecimal("2"),
                        new BigDecimal("4"),
                        true);

        assertEquals(new BigDecimal("0.00040000"), cost);
    }

    @Test
    void cloudCallWithoutAuditedPriceFailsClosed() {
        ModelProviderException exception =
                assertThrows(
                        ModelProviderException.class,
                        () ->
                                ModelCostCalculator.calculate(
                                        "cloud_primary",
                                        new ModelUsage(1, 1, 0),
                                        null,
                                        null,
                                        true));

        assertEquals("MODEL_PRICE_UNCONFIGURED", exception.code());
        assertEquals(false, exception.retryable());
    }

    @Test
    void budgetGuardStopsCallsTokensAndCost() {
        ModelBudgetGuard guard = new ModelBudgetGuard();
        ModelGovernanceSnapshot policy = snapshot(1, 10, new BigDecimal("0.01"));

        ModelBudgetGuard.Totals totals =
                guard.accept(
                        policy,
                        ModelBudgetGuard.Totals.empty(),
                        new ModelUsage(5, 5, 0),
                        new BigDecimal("0.001"));
        assertEquals(1, totals.modelCalls());

        ModelProviderException exception =
                assertThrows(
                        ModelProviderException.class,
                        () ->
                                guard.accept(
                                        policy, totals, new ModelUsage(1, 1, 0), BigDecimal.ZERO));
        assertEquals("MODEL_BUDGET_CALLS_EXCEEDED", exception.code());
    }

    @Test
    void invocationServiceUsesGovernedDeterministicRoute() {
        ModelGovernanceService governance =
                new ModelGovernanceService(
                        null,
                        "deterministic",
                        "stub-chat-v1",
                        "route-v1",
                        "price-v1",
                        "budget-v1",
                        100,
                        new BigDecimal("0.50"),
                        4,
                        1,
                        1000,
                        BigDecimal.ZERO,
                        BigDecimal.ZERO);
        ModelInvocationService service =
                new ModelInvocationService(
                        governance,
                        List.of(new DeterministicChatModelPort()),
                        List.of(new DeterministicEmbeddingPort()));

        ModelInvocationService.ChatInvocation result =
                service.completeChat(
                        "agent_run",
                        "chat",
                        chatRequest("deterministic", "caller-model"),
                        ModelBudgetGuard.Totals.empty());

        assertEquals("stub-chat-v1", result.policy().modelName());
        assertEquals("deterministic:composer", result.response().content());
        assertEquals(BigDecimal.ZERO.setScale(8), result.costCny());
        assertEquals(1, result.attempts().size());
        assertEquals("success", result.attempts().getFirst().status());
    }

    private ChatModelPort.ChatRequest chatRequest(String provider, String model) {
        return new ChatModelPort.ChatRequest(
                "composer",
                provider,
                model,
                "hello",
                64,
                BigDecimal.ZERO,
                Instant.now().plusSeconds(30),
                Duration.ofSeconds(1),
                "trace-1");
    }

    private ModelGovernanceSnapshot snapshot(int calls, int tokens, BigDecimal cost) {
        return new ModelGovernanceSnapshot(
                "agent_run",
                "chat",
                "route-v1",
                "deterministic",
                "stub-chat-v1",
                null,
                null,
                "price-v1",
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                "budget-v1",
                tokens,
                cost,
                calls,
                1,
                1000,
                Instant.EPOCH);
    }
}
