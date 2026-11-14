package com.foodmate.infrastructure.client.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.foodmate.application.runtime.port.out.ChatModelPort;
import com.foodmate.application.runtime.port.out.EmbeddingPort;
import com.foodmate.application.runtime.port.out.ModelProviderException;
import com.foodmate.application.runtime.port.out.ModelUsage;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** OpenAI-compatible Chat 和 Embedding provider 的 HTTP 适配器。 */
@Component
@ConditionalOnProperty(name = "foodmate.model.http.enabled", havingValue = "true")
public final class OpenAiCompatibleModelClient implements ChatModelPort, EmbeddingPort {
    private static final String CHAT_PATH = "/chat/completions";
    private static final String EMBEDDING_PATH = "/embeddings";

    private final URI baseUri;
    private final URI embeddingBaseUri;
    private final String providerCode;
    private final String apiKey;
    private final String embeddingApiKey;
    private final HttpClient client;
    private final ObjectMapper mapper;
    private final Duration requestTimeout;
    private final int maxRetries;
    private final Duration retryBackoff;
    private final int circuitFailureThreshold;
    private final Duration circuitOpenDuration;
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private final AtomicLong circuitOpenUntilNanos = new AtomicLong();

    /** 使用 Spring 配置创建 provider，默认关闭，避免未配置密钥时访问外网。 */
    @Autowired
    public OpenAiCompatibleModelClient(
            @Value("${foodmate.model.http.base-url:http://model-gateway.internal/v1}")
                    String baseUrl,
            @Value("${foodmate.model.http.provider-code:cloud_primary}") String providerCode,
            @Value("${foodmate.model.http.api-key:}") String apiKey,
            @Value(
                            "${foodmate.model.http.embedding-base-url:${foodmate.model.http.base-url:http://model-gateway.internal/v1}}")
                    String embeddingBaseUrl,
            @Value("${foodmate.model.http.embedding-api-key:}") String embeddingApiKey,
            @Value("${foodmate.model.http.request-timeout-ms:30000}") long requestTimeoutMs,
            @Value("${foodmate.model.http.max-retries:2}") int maxRetries,
            @Value("${foodmate.model.http.retry-backoff-ms:100}") long retryBackoffMs,
            @Value("${foodmate.model.http.circuit-failure-threshold:3}")
                    int circuitFailureThreshold,
            @Value("${foodmate.model.http.circuit-open-ms:30000}") long circuitOpenMs,
            ObjectMapper mapper) {
        this(
                URI.create(baseUrl),
                URI.create(embeddingBaseUrl),
                providerCode,
                apiKey,
                embeddingApiKey,
                HttpClient.newBuilder().connectTimeout(Duration.ofMillis(requestTimeoutMs)).build(),
                mapper,
                Duration.ofMillis(requestTimeoutMs),
                maxRetries,
                Duration.ofMillis(retryBackoffMs),
                circuitFailureThreshold,
                Duration.ofMillis(circuitOpenMs));
    }

    /** 供契约测试和非 Spring 装配使用的显式构造函数。 */
    public OpenAiCompatibleModelClient(
            URI baseUri,
            String providerCode,
            String apiKey,
            HttpClient client,
            ObjectMapper mapper,
            Duration requestTimeout,
            int maxRetries,
            Duration retryBackoff,
            int circuitFailureThreshold,
            Duration circuitOpenDuration) {
        this(
                baseUri,
                baseUri,
                providerCode,
                apiKey,
                apiKey,
                client,
                mapper,
                requestTimeout,
                maxRetries,
                retryBackoff,
                circuitFailureThreshold,
                circuitOpenDuration);
    }

    /** 供独立 Chat 和 Embedding 凭据场景使用的显式构造函数。 */
    public OpenAiCompatibleModelClient(
            URI baseUri,
            URI embeddingBaseUri,
            String providerCode,
            String apiKey,
            String embeddingApiKey,
            HttpClient client,
            ObjectMapper mapper,
            Duration requestTimeout,
            int maxRetries,
            Duration retryBackoff,
            int circuitFailureThreshold,
            Duration circuitOpenDuration) {
        this.baseUri = normalizeBaseUri(baseUri);
        this.embeddingBaseUri = normalizeBaseUri(embeddingBaseUri);
        this.providerCode = required(providerCode, "providerCode");
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.embeddingApiKey = embeddingApiKey == null ? "" : embeddingApiKey.trim();
        this.client = require(client, "client");
        this.mapper = require(mapper, "mapper").findAndRegisterModules();
        this.requestTimeout = positive(requestTimeout, "requestTimeout");
        if (maxRetries < 0) throw new IllegalArgumentException("maxRetries must not be negative");
        this.maxRetries = maxRetries;
        this.retryBackoff = nonNegative(retryBackoff, "retryBackoff");
        if (circuitFailureThreshold <= 0)
            throw new IllegalArgumentException("circuitFailureThreshold must be positive");
        this.circuitFailureThreshold = circuitFailureThreshold;
        this.circuitOpenDuration = positive(circuitOpenDuration, "circuitOpenDuration");
    }

    @Override
    public boolean supports(String providerCode) {
        return this.providerCode.equals(providerCode);
    }

    @Override
    public ChatResponse complete(ChatRequest request) {
        if (!supports(request.providerCode()))
            throw unavailable("requested provider is not configured");
        ObjectNode body = mapper.createObjectNode();
        body.put("model", request.modelName());
        ArrayNode messages = body.putArray("messages");
        messages.addObject().put("role", "user").put("content", request.prompt());
        body.put("max_tokens", request.maxOutputTokens());
        body.put("temperature", request.temperature());
        JsonNode response =
                send(
                        baseUri,
                        apiKey,
                        CHAT_PATH,
                        body,
                        request.deadlineAt(),
                        request.timeout(),
                        request.traceId());
        JsonNode choice = response.path("choices").path(0);
        String content = choice.path("message").path("content").asText("");
        if (content.isBlank()) content = choice.path("text").asText("");
        if (content.isBlank()) throw invalidResponse("chat response has no content");
        return new ChatResponse(
                content, usage(response.path("usage"), true), providerRequestId(response));
    }

    @Override
    public EmbeddingResponse embed(EmbeddingRequest request) {
        if (!supports(request.providerCode()))
            throw unavailable("requested provider is not configured");
        ObjectNode body = mapper.createObjectNode();
        body.put("model", request.modelName());
        ArrayNode texts = body.putArray("input");
        request.texts().forEach(texts::add);
        body.put("dimensions", request.dimensions());
        JsonNode response =
                send(
                        embeddingBaseUri,
                        embeddingApiKey,
                        EMBEDDING_PATH,
                        body,
                        request.deadlineAt(),
                        request.timeout(),
                        request.traceId());
        JsonNode data = response.path("data");
        if (!data.isArray() || data.isEmpty()) throw invalidResponse("embedding response is empty");
        List<JsonNode> records = new ArrayList<>();
        data.forEach(records::add);
        records.sort(
                Comparator.comparingInt(
                        item ->
                                item.path("index").isIntegralNumber()
                                        ? item.path("index").asInt()
                                        : Integer.MAX_VALUE));
        List<List<Double>> vectors = new ArrayList<>();
        for (JsonNode record : records)
            vectors.add(vector(record.path("embedding"), request.dimensions()));
        if (vectors.size() != request.texts().size())
            throw invalidResponse("embedding response size does not match request");
        return new EmbeddingResponse(
                vectors, usage(response.path("usage"), false), providerRequestId(response));
    }

    private JsonNode send(
            URI endpoint,
            String credential,
            String path,
            ObjectNode body,
            Instant deadlineAt,
            Duration timeout,
            String traceId) {
        if (credential.isBlank())
            throw new ModelProviderException(
                    "MODEL_PROVIDER_AUTH_INVALID",
                    "model provider API key is not configured",
                    false);
        if (!deadlineAt.isAfter(Instant.now()))
            throw new ModelProviderException(
                    "RUNTIME_DEADLINE_EXCEEDED", "model request deadline has expired", false);
        if (circuitOpen())
            throw new ModelProviderException(
                    "MODEL_PROVIDER_CIRCUIT_OPEN", "model provider circuit is open", true);

        ModelProviderException last = null;
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                HttpResponse<String> response =
                        sendOnce(endpoint, credential, path, body, deadlineAt, timeout, traceId);
                if (response.statusCode() >= 200 && response.statusCode() < 300) {
                    recordSuccess();
                    return readBody(response.body());
                }
                last = httpFailure(response.statusCode());
            } catch (java.net.http.HttpTimeoutException exception) {
                last =
                        new ModelProviderException(
                                "MODEL_TIMEOUT", "model provider timed out", true);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new ModelProviderException(
                        "MODEL_PROVIDER_INTERRUPTED",
                        "model provider request was interrupted",
                        false);
            } catch (IOException exception) {
                last =
                        new ModelProviderException(
                                "MODEL_PROVIDER_UNAVAILABLE",
                                "model provider is unavailable",
                                true);
            }
            if (last == null || !last.retryable() || attempt >= maxRetries) {
                if (last != null && last.retryable()) recordFailure();
                throw last == null
                        ? new ModelProviderException(
                                "MODEL_PROVIDER_UNAVAILABLE", "model provider failed", true)
                        : last;
            }
            waitBeforeRetry(attempt, deadlineAt);
        }
        throw new ModelProviderException(
                "MODEL_PROVIDER_UNAVAILABLE", "model provider failed", true);
    }

    private HttpResponse<String> sendOnce(
            URI endpoint,
            String credential,
            String path,
            ObjectNode body,
            Instant deadlineAt,
            Duration timeout,
            String traceId)
            throws IOException, InterruptedException {
        Duration effectiveTimeout = effectiveTimeout(deadlineAt, timeout);
        HttpRequest request =
                HttpRequest.newBuilder(uri(endpoint, path))
                        .timeout(effectiveTimeout)
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + credential)
                        .header("X-Trace-Id", traceId)
                        .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                        .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode readBody(String body) {
        try {
            return mapper.readTree(body);
        } catch (IOException exception) {
            throw invalidResponse("model provider returned invalid JSON");
        }
    }

    private ModelProviderException httpFailure(int status) {
        if (status == 401 || status == 403)
            return new ModelProviderException(
                    "MODEL_PROVIDER_AUTH_INVALID", "model provider rejected credentials", false);
        if (status == 408 || status == 429 || status >= 500)
            return new ModelProviderException(
                    status == 429 ? "MODEL_PROVIDER_RATE_LIMITED" : "MODEL_PROVIDER_UNAVAILABLE",
                    "model provider returned a retryable response",
                    true);
        return new ModelProviderException(
                status == 400 || status == 422
                        ? "MODEL_REQUEST_INVALID"
                        : "MODEL_PROVIDER_RESPONSE_INVALID",
                "model provider rejected the request",
                false);
    }

    private ModelUsage usage(JsonNode raw, boolean outputRequired) {
        if (!raw.isObject()) throw invalidResponse("model provider omitted usage");
        int input = nonNegativeInt(raw, "prompt_tokens");
        int output = outputRequired ? nonNegativeInt(raw, "completion_tokens") : 0;
        int cached =
                raw.path("prompt_tokens_details").path("cached_tokens").isNumber()
                        ? raw.path("prompt_tokens_details").path("cached_tokens").asInt()
                        : 0;
        if (cached < 0 || cached > input) throw invalidResponse("cached token count is invalid");
        return new ModelUsage(input, output, cached);
    }

    private List<Double> vector(JsonNode raw, int dimensions) {
        if (!raw.isArray() || raw.size() != dimensions)
            throw invalidResponse("embedding dimensions are invalid");
        List<Double> vector = new ArrayList<>(dimensions);
        for (JsonNode value : raw) {
            if (!value.isNumber() || !Double.isFinite(value.asDouble()))
                throw invalidResponse("embedding value is invalid");
            vector.add(value.asDouble());
        }
        return vector;
    }

    private String providerRequestId(JsonNode response) {
        String id = response.path("id").asText("");
        return id.isBlank() ? null : id.length() > 256 ? id.substring(0, 256) : id;
    }

    private Duration effectiveTimeout(Instant deadlineAt, Duration requested) {
        Duration remaining = Duration.between(Instant.now(), deadlineAt);
        if (remaining.isNegative() || remaining.isZero())
            throw new ModelProviderException(
                    "RUNTIME_DEADLINE_EXCEEDED", "model request deadline has expired", false);
        Duration configured = requested.compareTo(requestTimeout) < 0 ? requested : requestTimeout;
        Duration effective = configured.compareTo(remaining) < 0 ? configured : remaining;
        return effective.isZero() || effective.isNegative() ? Duration.ofMillis(1) : effective;
    }

    private void waitBeforeRetry(int attempt, Instant deadlineAt) {
        long multiplier = 1L << Math.min(attempt, 6);
        long delay = Math.min(retryBackoff.toMillis() * multiplier, 30_000L);
        if (delay <= 0) return;
        long remaining = Duration.between(Instant.now(), deadlineAt).toMillis();
        if (remaining <= delay)
            throw new ModelProviderException(
                    "RUNTIME_DEADLINE_EXCEEDED", "model retry deadline has expired", false);
        try {
            Thread.sleep(delay);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new ModelProviderException(
                    "MODEL_PROVIDER_INTERRUPTED", "model retry was interrupted", false);
        }
    }

    private boolean circuitOpen() {
        long until = circuitOpenUntilNanos.get();
        if (until == 0 || System.nanoTime() >= until) {
            if (until != 0) {
                circuitOpenUntilNanos.compareAndSet(until, 0);
                consecutiveFailures.set(0);
            }
            return false;
        }
        return true;
    }

    private void recordSuccess() {
        consecutiveFailures.set(0);
        circuitOpenUntilNanos.set(0);
    }

    private void recordFailure() {
        if (consecutiveFailures.incrementAndGet() >= circuitFailureThreshold)
            circuitOpenUntilNanos.set(System.nanoTime() + circuitOpenDuration.toNanos());
    }

    private URI uri(URI endpoint, String path) {
        return URI.create(endpoint.toString() + path);
    }

    private ModelProviderException unavailable(String message) {
        return new ModelProviderException("MODEL_PROVIDER_UNAVAILABLE", message, true);
    }

    private ModelProviderException invalidResponse(String message) {
        return new ModelProviderException("MODEL_PROVIDER_RESPONSE_INVALID", message, false);
    }

    private static URI normalizeBaseUri(URI value) {
        URI uri = require(value, "baseUri");
        String scheme = uri.getScheme();
        String normalizedScheme = scheme == null ? "" : scheme.toLowerCase(Locale.ROOT);
        if ((!"http".equals(normalizedScheme) && !"https".equals(normalizedScheme))
                || uri.getHost() == null
                || uri.getUserInfo() != null
                || uri.getQuery() != null
                || uri.getFragment() != null) {
            throw new IllegalArgumentException(
                    "baseUri must be an absolute HTTP(S) URI without user info, query or fragment");
        }
        String raw = uri.toString();
        return URI.create(raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw);
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank())
            throw new IllegalArgumentException(name + " is blank");
        return value.trim();
    }

    private static <T> T require(T value, String name) {
        if (value == null) throw new IllegalArgumentException(name + " is null");
        return value;
    }

    private static Duration positive(Duration value, String name) {
        require(value, name);
        if (value.isZero() || value.isNegative())
            throw new IllegalArgumentException(name + " must be positive");
        return value;
    }

    private static Duration nonNegative(Duration value, String name) {
        require(value, name);
        if (value.isNegative()) throw new IllegalArgumentException(name + " must not be negative");
        return value;
    }

    private static int nonNegativeInt(JsonNode object, String field) {
        JsonNode value = object.path(field);
        if (!value.isIntegralNumber() || value.asInt() < 0)
            throw new ModelProviderException(
                    "MODEL_PROVIDER_RESPONSE_INVALID", "model usage is invalid", false);
        return value.asInt();
    }
}
