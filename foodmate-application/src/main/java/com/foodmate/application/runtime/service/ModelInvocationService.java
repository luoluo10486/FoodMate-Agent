package com.foodmate.application.runtime.service;

import com.foodmate.application.runtime.model.ModelBudgetGuard;
import com.foodmate.application.runtime.model.ModelCostCalculator;
import com.foodmate.application.runtime.port.out.ChatModelPort;
import com.foodmate.application.runtime.port.out.EmbeddingPort;
import com.foodmate.application.runtime.port.out.ModelGovernanceRepository.ModelGovernanceSnapshot;
import com.foodmate.application.runtime.port.out.ModelProviderException;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** 固化模型治理路由、fallback 和单 Run 预算，并返回可审计的 provider attempt。 */
@Service
public final class ModelInvocationService {
    private final ModelGovernanceService governance;
    private final List<ChatModelPort> chatPorts;
    private final List<EmbeddingPort> embeddingPorts;
    private final ModelBudgetGuard budgetGuard = new ModelBudgetGuard();

    @Autowired
    public ModelInvocationService(
            ModelGovernanceService governance,
            List<ChatModelPort> chatPorts,
            List<EmbeddingPort> embeddingPorts) {
        this.governance = Objects.requireNonNull(governance);
        this.chatPorts = chatPorts == null ? List.of() : List.copyOf(chatPorts);
        this.embeddingPorts = embeddingPorts == null ? List.of() : List.copyOf(embeddingPorts);
    }

    public ChatInvocation completeChat(
            String scene,
            String modelType,
            ChatModelPort.ChatRequest request,
            ModelBudgetGuard.Totals totals) {
        ModelGovernanceSnapshot policy = governance.resolve(scene, modelType);
        ModelBudgetGuard.Totals safeTotals =
                totals == null ? ModelBudgetGuard.Totals.empty() : totals;
        List<String> candidates = candidates(policy);
        List<ModelProviderException.ProviderAttempt> attempts = new ArrayList<>();
        for (String providerCode : candidates) {
            String modelName =
                    providerCode.equals(policy.providerCode())
                            ? policy.modelName()
                            : policy.fallbackModelName();
            ChatModelPort port = chatPort(providerCode);
            if (port == null) {
                attempts.add(failedAttempt(providerCode, modelName, "MODEL_PROVIDER_UNAVAILABLE"));
                continue;
            }
            Instant started = Instant.now();
            try {
                ChatModelPort.ChatResponse response =
                        port.complete(request.withRoute(providerCode, modelName));
                BigDecimal cost =
                        ModelCostCalculator.calculate(
                                providerCode,
                                response.usage(),
                                policy.inputPricePerMillion(),
                                policy.outputPricePerMillion(),
                                priceAuditRequired(policy, providerCode));
                ModelBudgetGuard.Totals next =
                        budgetGuard.accept(policy, safeTotals, response.usage(), cost);
                attempts.add(
                        new ModelProviderException.ProviderAttempt(
                                providerCode,
                                modelName,
                                "success",
                                response.usage(),
                                cost,
                                elapsedMillis(started),
                                response.providerRequestId(),
                                null));
                return new ChatInvocation(policy, response, cost, next, List.copyOf(attempts));
            } catch (ModelProviderException exception) {
                attempts.add(
                        new ModelProviderException.ProviderAttempt(
                                providerCode,
                                modelName,
                                status(exception),
                                null,
                                null,
                                elapsedMillis(started),
                                null,
                                exception.code()));
                if (!exception.retryable()) throw withAttempts(exception, attempts);
            }
        }
        throw new ModelProviderException(
                "MODEL_PROVIDER_UNAVAILABLE",
                "all configured model providers failed",
                true,
                attempts);
    }

    public EmbeddingInvocation embed(
            String scene,
            String modelType,
            EmbeddingPort.EmbeddingRequest request,
            ModelBudgetGuard.Totals totals) {
        ModelGovernanceSnapshot policy = governance.resolve(scene, modelType);
        ModelBudgetGuard.Totals safeTotals =
                totals == null ? ModelBudgetGuard.Totals.empty() : totals;
        List<ModelProviderException.ProviderAttempt> attempts = new ArrayList<>();
        for (String providerCode : candidates(policy)) {
            String modelName =
                    providerCode.equals(policy.providerCode())
                            ? policy.modelName()
                            : policy.fallbackModelName();
            EmbeddingPort port = embeddingPort(providerCode);
            if (port == null) {
                attempts.add(failedAttempt(providerCode, modelName, "MODEL_PROVIDER_UNAVAILABLE"));
                continue;
            }
            Instant started = Instant.now();
            try {
                EmbeddingPort.EmbeddingResponse response =
                        port.embed(request.withRoute(providerCode, modelName));
                BigDecimal cost =
                        ModelCostCalculator.calculate(
                                providerCode,
                                response.usage(),
                                policy.inputPricePerMillion(),
                                policy.outputPricePerMillion(),
                                priceAuditRequired(policy, providerCode));
                ModelBudgetGuard.Totals next =
                        budgetGuard.accept(policy, safeTotals, response.usage(), cost);
                attempts.add(
                        new ModelProviderException.ProviderAttempt(
                                providerCode,
                                modelName,
                                "success",
                                response.usage(),
                                cost,
                                elapsedMillis(started),
                                response.providerRequestId(),
                                null));
                return new EmbeddingInvocation(policy, response, cost, next, List.copyOf(attempts));
            } catch (ModelProviderException exception) {
                attempts.add(
                        new ModelProviderException.ProviderAttempt(
                                providerCode,
                                modelName,
                                status(exception),
                                null,
                                null,
                                elapsedMillis(started),
                                null,
                                exception.code()));
                if (!exception.retryable()) throw withAttempts(exception, attempts);
            }
        }
        throw new ModelProviderException(
                "MODEL_PROVIDER_UNAVAILABLE",
                "all configured embedding providers failed",
                true,
                attempts);
    }

    private ChatModelPort chatPort(String providerCode) {
        return chatPorts.stream()
                .filter(port -> port.supports(providerCode))
                .findFirst()
                .orElse(null);
    }

    private EmbeddingPort embeddingPort(String providerCode) {
        return embeddingPorts.stream()
                .filter(port -> port.supports(providerCode))
                .findFirst()
                .orElse(null);
    }

    private boolean priceAuditRequired(ModelGovernanceSnapshot policy, String providerCode) {
        return !"deterministic".equals(providerCode)
                && (policy.inputPricePerMillion() == null
                        || policy.outputPricePerMillion() == null);
    }

    private List<String> candidates(ModelGovernanceSnapshot policy) {
        if (policy.fallbackProviderCode() == null
                || policy.fallbackProviderCode().isBlank()
                || policy.fallbackModelName() == null
                || policy.fallbackModelName().isBlank()
                || policy.fallbackProviderCode().equals(policy.providerCode()))
            return List.of(policy.providerCode());
        return List.of(policy.providerCode(), policy.fallbackProviderCode());
    }

    private ModelProviderException.ProviderAttempt failedAttempt(
            String providerCode, String modelName, String code) {
        return new ModelProviderException.ProviderAttempt(
                providerCode, modelName, "failed", null, null, 0, null, code);
    }

    private ModelProviderException withAttempts(
            ModelProviderException exception,
            List<ModelProviderException.ProviderAttempt> attempts) {
        return new ModelProviderException(
                exception.code(), exception.getMessage(), false, attempts);
    }

    private String status(ModelProviderException exception) {
        return "MODEL_TIMEOUT".equals(exception.code()) ? "timeout" : "failed";
    }

    private long elapsedMillis(Instant started) {
        return Math.max(0, Duration.between(started, Instant.now()).toMillis());
    }

    public record ChatInvocation(
            ModelGovernanceSnapshot policy,
            ChatModelPort.ChatResponse response,
            BigDecimal costCny,
            ModelBudgetGuard.Totals totals,
            List<ModelProviderException.ProviderAttempt> attempts) {}

    public record EmbeddingInvocation(
            ModelGovernanceSnapshot policy,
            EmbeddingPort.EmbeddingResponse response,
            BigDecimal costCny,
            ModelBudgetGuard.Totals totals,
            List<ModelProviderException.ProviderAttempt> attempts) {}
}
