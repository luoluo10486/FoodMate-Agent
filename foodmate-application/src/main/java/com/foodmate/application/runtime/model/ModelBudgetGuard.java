package com.foodmate.application.runtime.model;

import com.foodmate.application.runtime.port.out.ModelGovernanceRepository.ModelGovernanceSnapshot;
import com.foodmate.application.runtime.port.out.ModelProviderException;
import com.foodmate.application.runtime.port.out.ModelUsage;
import java.math.BigDecimal;

/** 对单个 AgentRun 的模型调用次数、Token 和成本做不可绕过的累计校验。 */
public final class ModelBudgetGuard {
    public Totals accept(
            ModelGovernanceSnapshot policy, Totals current, ModelUsage usage, BigDecimal costCny) {
        if (policy == null || current == null || usage == null)
            throw new IllegalArgumentException("model budget inputs are missing");
        if (policy.maxCostCny() == null || policy.maxCostCny().signum() < 0)
            throw new ModelProviderException(
                    "MODEL_BUDGET_INVALID", "model cost budget is invalid", false);
        BigDecimal nextCost = current.costCny().add(costCny == null ? BigDecimal.ZERO : costCny);
        int nextCalls = current.modelCalls() + 1;
        int nextTokens = current.totalTokens() + usage.totalTokens();
        if (nextCalls > policy.maxModelCalls())
            throw exceeded("MODEL_BUDGET_CALLS_EXCEEDED", "model call budget exceeded");
        if (nextTokens > policy.maxTotalTokens())
            throw exceeded("MODEL_BUDGET_TOKENS_EXCEEDED", "model token budget exceeded");
        if (nextCost.compareTo(policy.maxCostCny()) > 0)
            throw exceeded("MODEL_BUDGET_COST_EXCEEDED", "model cost budget exceeded");
        return new Totals(nextCalls, nextTokens, nextCost);
    }

    private ModelProviderException exceeded(String code, String message) {
        return new ModelProviderException(code, message, false);
    }

    public record Totals(int modelCalls, int totalTokens, BigDecimal costCny) {
        public Totals {
            if (modelCalls < 0 || totalTokens < 0 || costCny == null || costCny.signum() < 0)
                throw new IllegalArgumentException("model budget totals are invalid");
        }

        public static Totals empty() {
            return new Totals(0, 0, BigDecimal.ZERO);
        }
    }
}
