package com.foodmate.api.controller.runtime;

import com.foodmate.api.response.runtime.JavaRuntimeAcceptedResponse;
import com.foodmate.api.response.runtime.JavaRuntimeHealthResponse;
import com.foodmate.application.runtime.service.JavaRuntimeCommandService;
import com.foodmate.shared.api.ApiResponse;
import com.foodmate.shared.runtime.V1CancelCommand;
import com.foodmate.shared.runtime.V1RunCommand;
import com.foodmate.shared.runtime.V1SkipCommand;
import com.foodmate.shared.security.ServiceJwt;
import com.foodmate.shared.security.ServiceJwt.PublicKeyRing;
import com.foodmate.shared.trace.TraceContextHolder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** Java Runtime 的 V1 HTTP 兼容入口，仅用于显式兼容、回滚和契约测试。 */
@RestController
@ConditionalOnProperty(name = "foodmate.runtime.legacy-http.enabled", havingValue = "true")
public final class JavaRuntimeController {
    private final JavaRuntimeCommandService service;
    private final String contractVersion;
    private final boolean jwtEnabled;
    private final PublicKeyRing publicKeys;

    public JavaRuntimeController(
            JavaRuntimeCommandService service,
            @Value("${foodmate.runtime.contract-version:v1}") String contractVersion,
            @Value("${foodmate.runtime.service-jwt.enabled:false}") boolean jwtEnabled,
            @Value("${foodmate.runtime.service-jwt.java-public-key:}") String publicKey,
            @Value("${foodmate.runtime.service-jwt.java-public-keys:}") String publicKeyRing,
            @Value("${foodmate.runtime.service-jwt.java-kid:}") String keyId) {
        this.service = service;
        this.contractVersion = contractVersion;
        this.jwtEnabled = jwtEnabled;
        this.publicKeys = ServiceJwt.parsePublicKeyRing(publicKeyRing, keyId, publicKey);
    }

    @PostMapping("/foodmate/internal/v1/runs")
    public ResponseEntity<ApiResponse<JavaRuntimeAcceptedResponse>> dispatch(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Contract-Version", required = false) String version,
            @RequestBody V1RunCommand command) {
        authenticate(authorization, version, "runtime:dispatch");
        return accepted(JavaRuntimeAcceptedResponse.from(service.dispatch(command)));
    }

    @PostMapping("/foodmate/internal/v1/runs/{runId}/cancel")
    public ResponseEntity<ApiResponse<JavaRuntimeAcceptedResponse>> cancel(
            @PathVariable String runId,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Contract-Version", required = false) String version,
            @RequestBody V1CancelCommand command) {
        authenticate(authorization, version, "runtime:cancel");
        requirePathRun(runId, command.runId());
        return accepted(JavaRuntimeAcceptedResponse.from(service.cancel(command)));
    }

    @PostMapping("/foodmate/internal/v1/runs/{runId}/tool-proposals/{proposalId}/skip")
    public ResponseEntity<ApiResponse<JavaRuntimeAcceptedResponse>> skip(
            @PathVariable String runId,
            @PathVariable String proposalId,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Contract-Version", required = false) String version,
            @RequestBody V1SkipCommand command) {
        authenticate(authorization, version, "runtime:skip");
        requirePathRun(runId, command.runId());
        if (!proposalId.equals(command.proposalId()))
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_CONTRACT_INVALID", "proposal_id does not match path");
        return accepted(JavaRuntimeAcceptedResponse.from(service.skip(command)));
    }

    @GetMapping("/foodmate/internal/health/live")
    public JavaRuntimeHealthResponse live() {
        return new JavaRuntimeHealthResponse("UP", "java", "live");
    }

    @GetMapping("/foodmate/internal/health/ready")
    public JavaRuntimeHealthResponse ready() {
        return new JavaRuntimeHealthResponse("UP", "java", "protocol-shell");
    }

    private ResponseEntity<ApiResponse<JavaRuntimeAcceptedResponse>> accepted(
            JavaRuntimeAcceptedResponse response) {
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(ApiResponse.success(response, TraceContextHolder.currentOrNew()));
    }

    private void authenticate(String authorization, String version, String scope) {
        if (version != null && !contractVersion.equals(version))
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_CONTRACT_INVALID", "unsupported runtime contract version");
        if (!jwtEnabled) return;
        if (authorization == null || !authorization.startsWith("Bearer ") || publicKeys.isEmpty())
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_AUTH_INVALID", "service JWT is required");
        try {
            ServiceJwt.verify(
                    authorization.substring(7),
                    publicKeys,
                    "foodmate-control-plane",
                    "foodmate-java-runtime",
                    scope);
        } catch (IllegalStateException exception) {
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_AUTH_INVALID", "invalid service JWT");
        }
    }

    private void requirePathRun(String pathRunId, String commandRunId) {
        if (!pathRunId.equals(commandRunId))
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_CONTRACT_INVALID", "run_id does not match path");
    }
}
