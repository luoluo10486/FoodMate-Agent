package com.foodmate.application.runtime.model;

import com.foodmate.application.runtime.port.out.ModelProviderException;
import com.foodmate.application.runtime.port.out.ModelUsage;
import java.math.BigDecimal;
import java.math.RoundingMode;

/** 按固化价格版本计算模型成本，并在生产审计开启时对缺价配置失败关闭。 */
public final class ModelCostCalculator {
    private static final BigDecimal MILLION = new BigDecimal("1000000");

    private ModelCostCalculator() {}

    public static BigDecimal calculate(
            String providerCode,
            ModelUsage usage,
            BigDecimal inputPricePerMillion,
            BigDecimal outputPricePerMillion,
            boolean priceAuditRequired) {
        if (usage == null) throw new IllegalArgumentException("usage is null");
        if ("deterministic".equals(providerCode)) return BigDecimal.ZERO.setScale(8);
        if (inputPricePerMillion == null || outputPricePerMillion == null) {
            if (priceAuditRequired)
                throw new ModelProviderException(
                        "MODEL_PRICE_UNCONFIGURED", "audited model price is not configured", false);
            return null;
        }
        requirePrice(inputPricePerMillion, "input price");
        requirePrice(outputPricePerMillion, "output price");
        int regularInputTokens = usage.inputTokens() - usage.cachedInputTokens();
        BigDecimal inputCost =
                BigDecimal.valueOf(regularInputTokens)
                        .multiply(inputPricePerMillion)
                        .add(
                                BigDecimal.valueOf(usage.cachedInputTokens())
                                        .multiply(inputPricePerMillion))
                        .divide(MILLION, 12, RoundingMode.HALF_UP);
        BigDecimal outputCost =
                BigDecimal.valueOf(usage.outputTokens())
                        .multiply(outputPricePerMillion)
                        .divide(MILLION, 12, RoundingMode.HALF_UP);
        return inputCost.add(outputCost).setScale(8, RoundingMode.HALF_UP);
    }

    private static void requirePrice(BigDecimal value, String name) {
        if (value.signum() < 0 || !value.abs().equals(value))
            throw new ModelProviderException("MODEL_PRICE_INVALID", name + " is invalid", false);
    }
}
