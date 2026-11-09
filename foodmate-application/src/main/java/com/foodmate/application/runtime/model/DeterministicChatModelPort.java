package com.foodmate.application.runtime.model;

import com.foodmate.application.runtime.port.out.ChatModelPort;
import com.foodmate.application.runtime.port.out.ModelProviderException;
import com.foodmate.application.runtime.port.out.ModelUsage;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.springframework.stereotype.Component;

/** 不访问网络的确定性 Chat provider，只用于本地运行和契约测试。 */
@Component
public final class DeterministicChatModelPort implements ChatModelPort {
    private static final String PROVIDER = "deterministic";

    @Override
    public boolean supports(String providerCode) {
        return PROVIDER.equals(providerCode);
    }

    @Override
    public ChatResponse complete(ChatRequest request) {
        if (!supports(request.providerCode()))
            throw new ModelProviderException(
                    "MODEL_PROVIDER_UNAVAILABLE", "deterministic provider is not selected", true);
        if (!request.deadlineAt().isAfter(java.time.Instant.now()))
            throw new ModelProviderException(
                    "RUNTIME_DEADLINE_EXCEEDED", "run deadline has expired", false);
        String content = "deterministic:" + request.scene();
        ModelUsage usage =
                new ModelUsage(
                        Math.max(1, request.prompt().codePointCount(0, request.prompt().length())),
                        content.codePointCount(0, content.length()),
                        0);
        return new ChatResponse(content, usage, "det-" + digest(request));
    }

    private String digest(ChatRequest request) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(
                                            (request.scene() + "\n" + request.prompt())
                                                    .getBytes(StandardCharsets.UTF_8)))
                    .substring(0, 24);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }
}
