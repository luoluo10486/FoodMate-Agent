package com.foodmate.infrastructure.client.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.foodmate.application.runtime.port.out.ChatModelPort;
import com.foodmate.application.runtime.port.out.EmbeddingPort;
import com.foodmate.application.runtime.port.out.ModelProviderException;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class OpenAiCompatibleModelClientTest {
    @Test
    void rejectsUnsafeProviderBaseUrisBeforeSendingRequests() {
        assertThrows(
                IllegalArgumentException.class, () -> client(URI.create("ftp://provider.test/v1")));
        assertThrows(
                IllegalArgumentException.class,
                () -> client(URI.create("https://user:secret@provider.test/v1")));
        assertThrows(
                IllegalArgumentException.class,
                () -> client(URI.create("https://provider.test/v1?token=secret")));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        client(
                                URI.create("https://provider.test/v1"),
                                URI.create("https://provider.test/v1#embedding")));
    }

    @Test
    void chatParsesOpenAiResponseAndSendsOnlyContractFields() throws Exception {
        try (TestServer server = new TestServer()) {
            server.context(
                    "/chat/completions",
                    exchange -> {
                        String body = new String(exchange.getRequestBody().readAllBytes());
                        assertTrue(body.contains("\"model\":\"chat-v1\""));
                        assertTrue(body.contains("\"max_tokens\":32"));
                        assertEquals(
                                "Bearer secret",
                                exchange.getRequestHeaders().getFirst("Authorization"));
                        server.respond(
                                exchange,
                                200,
                                "{\"id\":\"chat-1\",\"choices\":[{\"message\":{\"content\":\"hello\"}}],\"usage\":{\"prompt_tokens\":4,\"completion_tokens\":2,\"prompt_tokens_details\":{\"cached_tokens\":1}}}");
                    });
            server.start();
            OpenAiCompatibleModelClient client = client(server, 1, 0, 3);

            ChatModelPort.ChatResponse response = client.complete(chatRequest());

            assertEquals("hello", response.content());
            assertEquals(
                    new com.foodmate.application.runtime.port.out.ModelUsage(4, 2, 1),
                    response.usage());
            assertEquals("chat-1", response.providerRequestId());
        }
    }

    @Test
    void embeddingSortsIndexesAndValidatesDimensions() throws Exception {
        try (TestServer server = new TestServer()) {
            server.context(
                    "/embeddings",
                    exchange ->
                            server.respond(
                                    exchange,
                                    200,
                                    "{\"id\":\"emb-1\",\"data\":[{\"index\":1,\"embedding\":[0.0,1.0]},{\"index\":0,\"embedding\":[1.0,0.0]}],\"usage\":{\"prompt_tokens\":3}}"));
            server.start();
            OpenAiCompatibleModelClient client = client(server, 1, 0, 3);
            EmbeddingPort.EmbeddingRequest request =
                    new EmbeddingPort.EmbeddingRequest(
                            "knowledge",
                            "cloud_primary",
                            "embed-v1",
                            List.of("first", "second"),
                            2,
                            Instant.now().plusSeconds(10),
                            Duration.ofSeconds(1),
                            "trace-1");

            EmbeddingPort.EmbeddingResponse response = client.embed(request);

            assertEquals(List.of(List.of(1.0, 0.0), List.of(0.0, 1.0)), response.vectors());
            assertEquals(3, response.usage().inputTokens());
        }
    }

    @Test
    void embeddingUsesItsConfiguredEndpointAndCredential() throws Exception {
        try (TestServer chatServer = new TestServer();
                TestServer embeddingServer = new TestServer()) {
            embeddingServer.context(
                    "/embeddings",
                    exchange -> {
                        assertEquals(
                                "Bearer embedding-secret",
                                exchange.getRequestHeaders().getFirst("Authorization"));
                        serverResponse(
                                exchange,
                                "{\"id\":\"emb-2\",\"data\":[{\"index\":0,\"embedding\":[0.5,0.5]}],\"usage\":{\"prompt_tokens\":2}}");
                    });
            chatServer.start();
            embeddingServer.start();
            OpenAiCompatibleModelClient client =
                    new OpenAiCompatibleModelClient(
                            URI.create("http://localhost:" + chatServer.port()),
                            URI.create("http://localhost:" + embeddingServer.port()),
                            "cloud_primary",
                            "chat-secret",
                            "embedding-secret",
                            HttpClient.newHttpClient(),
                            new ObjectMapper(),
                            Duration.ofSeconds(2),
                            0,
                            Duration.ZERO,
                            3,
                            Duration.ofSeconds(10));
            EmbeddingPort.EmbeddingRequest request =
                    new EmbeddingPort.EmbeddingRequest(
                            "nutrition_food_search",
                            "cloud_primary",
                            "embedding-v1",
                            List.of("燕麦"),
                            2,
                            Instant.now().plusSeconds(10),
                            Duration.ofSeconds(1),
                            "trace-embedding");

            EmbeddingPort.EmbeddingResponse response = client.embed(request);

            assertEquals(List.of(List.of(0.5, 0.5)), response.vectors());
            assertEquals("emb-2", response.providerRequestId());
        }
    }

    @Test
    void embeddingDoesNotFallBackToChatCredential() {
        OpenAiCompatibleModelClient client =
                new OpenAiCompatibleModelClient(
                        URI.create("http://localhost:12345/v1"),
                        URI.create("http://localhost:12345/v1"),
                        "cloud_primary",
                        "chat-secret",
                        "",
                        HttpClient.newHttpClient(),
                        new ObjectMapper(),
                        Duration.ofSeconds(2),
                        0,
                        Duration.ZERO,
                        3,
                        Duration.ofSeconds(10));
        EmbeddingPort.EmbeddingRequest request =
                new EmbeddingPort.EmbeddingRequest(
                        "nutrition_food_search",
                        "cloud_primary",
                        "embedding-v1",
                        List.of("燕麦"),
                        2,
                        Instant.now().plusSeconds(10),
                        Duration.ofSeconds(1),
                        "trace-embedding");

        ModelProviderException exception =
                assertThrows(ModelProviderException.class, () -> client.embed(request));

        assertEquals("MODEL_PROVIDER_AUTH_INVALID", exception.code());
    }

    @Test
    void retryableResponseIsRetriedOnce() throws Exception {
        try (TestServer server = new TestServer()) {
            AtomicInteger calls = new AtomicInteger();
            server.context(
                    "/chat/completions",
                    exchange -> {
                        if (calls.incrementAndGet() == 1)
                            server.respond(exchange, 503, "{\"error\":{\"message\":\"busy\"}}");
                        else
                            server.respond(
                                    exchange,
                                    200,
                                    "{\"id\":\"chat-2\",\"choices\":[{\"message\":{\"content\":\"ok\"}}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1}}");
                    });
            server.start();
            OpenAiCompatibleModelClient client = client(server, 1, 0, 3);

            assertEquals("ok", client.complete(chatRequest()).content());
            assertEquals(2, calls.get());
        }
    }

    @Test
    void authenticationFailureDoesNotRetryOrLeakKey() throws Exception {
        try (TestServer server = new TestServer()) {
            AtomicInteger calls = new AtomicInteger();
            server.context(
                    "/chat/completions",
                    exchange -> {
                        calls.incrementAndGet();
                        server.respond(exchange, 401, "{\"error\":{\"message\":\"secret\"}}");
                    });
            server.start();
            OpenAiCompatibleModelClient client = client(server, 2, 0, 3);

            ModelProviderException exception =
                    assertThrows(
                            ModelProviderException.class, () -> client.complete(chatRequest()));

            assertEquals("MODEL_PROVIDER_AUTH_INVALID", exception.code());
            assertEquals(1, calls.get());
            assertTrue(!exception.getMessage().contains("secret"));
        }
    }

    @Test
    void circuitStopsRequestsAfterFailureThreshold() throws Exception {
        try (TestServer server = new TestServer()) {
            AtomicInteger calls = new AtomicInteger();
            server.context(
                    "/chat/completions",
                    exchange -> {
                        calls.incrementAndGet();
                        server.respond(exchange, 503, "{}");
                    });
            server.start();
            OpenAiCompatibleModelClient client = client(server, 0, 0, 1);

            assertEquals(
                    "MODEL_PROVIDER_UNAVAILABLE",
                    assertThrows(ModelProviderException.class, () -> client.complete(chatRequest()))
                            .code());
            assertEquals(
                    "MODEL_PROVIDER_CIRCUIT_OPEN",
                    assertThrows(ModelProviderException.class, () -> client.complete(chatRequest()))
                            .code());
            assertEquals(1, calls.get());
        }
    }

    private OpenAiCompatibleModelClient client(
            TestServer server, int retries, long backoffMs, int failureThreshold) {
        return client(
                URI.create("http://localhost:" + server.port()),
                URI.create("http://localhost:" + server.port()),
                retries,
                backoffMs,
                failureThreshold);
    }

    private OpenAiCompatibleModelClient client(URI baseUri) {
        return client(baseUri, baseUri, 0, 0, 3);
    }

    private OpenAiCompatibleModelClient client(URI baseUri, URI embeddingBaseUri) {
        return client(baseUri, embeddingBaseUri, 0, 0, 3);
    }

    private OpenAiCompatibleModelClient client(
            URI baseUri, URI embeddingBaseUri, int retries, long backoffMs, int failureThreshold) {
        return new OpenAiCompatibleModelClient(
                baseUri,
                embeddingBaseUri,
                "cloud_primary",
                "secret",
                "embedding-secret",
                HttpClient.newHttpClient(),
                new ObjectMapper(),
                Duration.ofSeconds(2),
                retries,
                Duration.ofMillis(backoffMs),
                failureThreshold,
                Duration.ofSeconds(10));
    }

    private ChatModelPort.ChatRequest chatRequest() {
        return new ChatModelPort.ChatRequest(
                "composer",
                "cloud_primary",
                "chat-v1",
                "hello",
                32,
                java.math.BigDecimal.ZERO,
                Instant.now().plusSeconds(10),
                Duration.ofSeconds(1),
                "trace-1");
    }

    private void serverResponse(com.sun.net.httpserver.HttpExchange exchange, String body)
            throws java.io.IOException {
        byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private static final class TestServer implements AutoCloseable {
        private final HttpServer server;

        private TestServer() throws Exception {
            server = HttpServer.create(new InetSocketAddress(0), 0);
        }

        private void context(String path, com.sun.net.httpserver.HttpHandler handler) {
            server.createContext(path, handler);
        }

        private void start() {
            server.start();
        }

        private int port() {
            return server.getAddress().getPort();
        }

        private void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
                throws java.io.IOException {
            byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
