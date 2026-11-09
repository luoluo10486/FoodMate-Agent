package com.foodmate.application.runtime.model;

import com.foodmate.application.runtime.port.out.EmbeddingPort;
import com.foodmate.application.runtime.port.out.ModelProviderException;
import com.foodmate.application.runtime.port.out.ModelUsage;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.springframework.stereotype.Component;

/** 不访问网络的确定性向量 provider，确保本地测试结果可重复。 */
@Component
public final class DeterministicEmbeddingPort implements EmbeddingPort {
    private static final String PROVIDER = "deterministic";

    @Override
    public boolean supports(String providerCode) {
        return PROVIDER.equals(providerCode);
    }

    @Override
    public EmbeddingResponse embed(EmbeddingRequest request) {
        if (!supports(request.providerCode()))
            throw new ModelProviderException(
                    "MODEL_PROVIDER_UNAVAILABLE", "deterministic provider is not selected", true);
        if (!request.deadlineAt().isAfter(java.time.Instant.now()))
            throw new ModelProviderException(
                    "RUNTIME_DEADLINE_EXCEEDED", "run deadline has expired", false);
        List<List<Double>> vectors =
                request.texts().stream().map(text -> vector(text, request.dimensions())).toList();
        int tokens =
                request.texts().stream()
                        .mapToInt(value -> Math.max(1, value.codePointCount(0, value.length())))
                        .sum();
        return new EmbeddingResponse(
                vectors, new ModelUsage(tokens, 0, 0), "emb-" + digest(request));
    }

    private List<Double> vector(String text, int dimensions) {
        byte[] digest;
        try {
            digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
        List<Double> values = new ArrayList<>(dimensions);
        double norm = 0;
        for (int index = 0; index < dimensions; index++) {
            double value = (digest[index % digest.length] & 0xff) / 127.5 - 1.0;
            values.add(value);
            norm += value * value;
        }
        double length = Math.sqrt(norm);
        if (length == 0) return values;
        return values.stream().map(value -> value / length).toList();
    }

    private String digest(EmbeddingRequest request) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(
                                            String.join("\n", request.texts())
                                                    .getBytes(StandardCharsets.UTF_8)))
                    .substring(0, 24);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }
}
