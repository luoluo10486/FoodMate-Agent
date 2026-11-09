package com.foodmate.application.runtime.port.out;

/** Provider 返回的模型用量事实，不包含 Prompt、答案或任何凭据。 */
public record ModelUsage(int inputTokens, int outputTokens, int cachedInputTokens) {
    public ModelUsage {
        if (inputTokens < 0 || outputTokens < 0 || cachedInputTokens < 0)
            throw new IllegalArgumentException("model token counts must be non-negative");
        if (cachedInputTokens > inputTokens)
            throw new IllegalArgumentException("cached input tokens exceed input tokens");
    }

    public int totalTokens() {
        return inputTokens + outputTokens;
    }
}
