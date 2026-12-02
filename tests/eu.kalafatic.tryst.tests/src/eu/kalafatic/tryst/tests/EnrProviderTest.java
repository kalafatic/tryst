package eu.kalafatic.tryst.tests;

import com.sun.net.httpserver.HttpServer;
import eu.kalafatic.tryst.domain.ai.AIProvider;
import eu.kalafatic.tryst.infrastructure.ai.EnrProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TRYST → ENR inference provider wire tests (Phase 6, WP-6.6). Stub ENR /enr/v1 server;
 * live inference verification runs against the real ENR runtime.
 */
class EnrProviderTest {

    private HttpServer stubServer;
    private int stubPort;
    private volatile boolean loaded;

    @BeforeEach
    void setUp() throws Exception {
        stubServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubServer.createContext("/health", exchange -> respond(exchange, 200,
                "{\"application\":\"ENR\",\"status\":\"UP\"}"));
        stubServer.createContext("/enr/v1/models", exchange -> respond(exchange, 200,
                "[{\"id\":\"ollama:demo:1\",\"name\":\"demo:1\",\"provider\":\"ollama\","
                        + "\"engine\":\"ollama\",\"sizeBytes\":1024,\"available\":true},"
                        + "{\"id\":\"evo-native:demo.evo\",\"name\":\"demo.evo\","
                        + "\"provider\":\"evo-native\",\"engine\":\"evo native\","
                        + "\"sizeBytes\":2048,\"available\":true}]"));
        stubServer.createContext("/enr/v1/chat", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            String payload = new String(body, StandardCharsets.UTF_8);
            String model = extract(payload, "model");
            if (model == null || model.isBlank()) {
                respond(exchange, 400,
                        "{\"code\":\"VALIDATION_FAILED\",\"message\":\"Missing 'model' field\","
                                + "\"retryable\":false}");
                return;
            }
            if ("not-loaded".equals(model)) {
                respond(exchange, 400,
                        "{\"code\":\"VALIDATION_FAILED\",\"message\":\"Model not loaded: "
                                + model + "\",\"retryable\":false}");
                return;
            }
            respond(exchange, 200,
                    "{\"content\":\"enr answer for " + model
                            + "\",\"finishReason\":\"stop\",\"engine\":\"ollama\","
                            + "\"model\":\"" + model + "\",\"durationMs\":7}");
        });
        stubServer.createContext("/enr/v1/chat/stream", exchange -> {
            String payload = new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8);
            if ("not-loaded".equals(extract(payload, "model"))) {
                respond(exchange, 400,
                        "{\"code\":\"VALIDATION_FAILED\",\"message\":\"Model not loaded: "
                                + "not-loaded\",\"retryable\":false}");
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(("data: {\"chunk\":\"streamed \",\"done\":false}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.write(("data: {\"chunk\":\"answer\",\"done\":false}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.write(("data: {\"chunk\":\"\",\"done\":true}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
            }
        });
        stubServer.createContext("/enr/v1/models/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String id = java.net.URLDecoder.decode(
                    path.substring("/enr/v1/models/".length()), java.nio.charset.StandardCharsets.UTF_8);
            String model = id;
            String action = "";
            int slash = id.indexOf('/');
            if (slash >= 0) {
                model = id.substring(0, slash);
                action = id.substring(slash + 1);
            }
            if ("load".equals(action)) {
                if ("missing".equals(model)) {
                    respond(exchange, 404,
                            "{\"code\":\"NOT_FOUND\",\"message\":\"Model not found: " + model + "\"}");
                    return;
                }
                loaded = true;
                respond(exchange, 200, "{\"model\":\"" + model + "\",\"success\":true,\"state\":\"ready\"}");
                return;
            }
            if ("unload".equals(action)) {
                if ("busy".equals(model)) {
                    respond(exchange, 409,
                            "{\"code\":\"CONFLICT\",\"message\":\"Model " + model
                                    + " has 1 active session(s); cannot unload without force\"}");
                    return;
                }
                loaded = false;
                respond(exchange, 200, "{\"model\":\"" + model + "\",\"success\":true}");
                return;
            }
            if (loaded && "evo".equals(model)) {
                respond(exchange, 200,
                        "{\"id\":\"evo\",\"name\":\"evo\",\"state\":\"ready\",\"loaded\":true}");
            } else {
                respond(exchange, 404,
                        "{\"code\":\"NOT_FOUND\",\"message\":\"Model not loaded: " + model + "\"}");
            }
        });
        stubServer.start();
        stubPort = stubServer.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        stubServer.stop(0);
    }

    private static String extract(String json, String field) {
        String key = "\"" + field + "\"";
        int idx = json.indexOf(key);
        if (idx < 0) {
            return "";
        }
        int colon = json.indexOf(':', idx + key.length());
        int start = json.indexOf('"', colon + 1);
        int end = json.indexOf('"', start + 1);
        return start < 0 || end < 0 ? "" : json.substring(start + 1, end);
    }

    private void respond(com.sun.net.httpserver.HttpExchange exchange, int status,
            String body) throws java.io.IOException {
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, payload.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(payload);
        }
    }

    private EnrProvider provider() {
        return new EnrProvider("enr-test", "http://127.0.0.1:" + stubPort,
                Duration.ofSeconds(30));
    }

    @Test
    void identityAndEndpoint() {
        EnrProvider provider = provider();
        assertEquals("enr-test", provider.getProviderId());
        assertTrue(provider.getEndpoint().contains(String.valueOf(stubPort)));
        assertEquals("http://localhost:28780", EnrProvider.DEFAULT_ENDPOINT);
    }

    @Test
    void connectionCheck() throws Exception {
        assertTrue(provider().checkConnection().get(10, TimeUnit.SECONDS));
    }

    @Test
    void connectionCheckFailsWhenUnreachable() throws Exception {
        EnrProvider unreachable = new EnrProvider("enr-x", "http://127.0.0.1:1",
                Duration.ofSeconds(5));
        assertFalse(unreachable.checkConnection().get(10, TimeUnit.SECONDS));
    }

    @Test
    void modelDiscovery() throws Exception {
        List<AIProvider.ProviderModelMetadata> models = provider().listAvailableModels()
                .get(10, TimeUnit.SECONDS);
        assertEquals(2, models.size());
        assertTrue(models.stream().anyMatch(m -> m.name().equals("ollama:demo:1")));
        assertTrue(models.stream().anyMatch(m -> m.name().equals("evo-native:demo.evo")));
    }

    @Test
    void generateResponse() throws Exception {
        AIProvider.InferenceRequest request = new AIProvider.InferenceRequest(
                "ollama:demo:1",
                List.of(AIProvider.ChatMessage.user("hello")),
                0.7, 128, java.util.Map.of());
        AIProvider.InferenceResponse response = provider().generateResponse(request)
                .get(10, TimeUnit.SECONDS);
        assertEquals("enr answer for ollama:demo:1", response.content());
        assertEquals("stop", response.finishReason());
    }

    @Test
    void streamResponseDeliversChunks() throws Exception {
        AIProvider.InferenceRequest request = new AIProvider.InferenceRequest(
                "ollama:demo:1",
                List.of(AIProvider.ChatMessage.user("hello")),
                0.7, 128, java.util.Map.of());
        StringBuilder collected = new StringBuilder();
        AtomicInteger chunks = new AtomicInteger();
        provider().streamResponse(request, text -> {
            chunks.incrementAndGet();
            collected.append(text);
        }).get(15, TimeUnit.SECONDS);
        assertEquals(2, chunks.get());
        assertEquals("streamed answer", collected.toString());
    }

    @Test
    void chatFailureIsReported() {
        EnrProvider unreachable = new EnrProvider("enr-x", "http://127.0.0.1:1",
                Duration.ofSeconds(5));
        AIProvider.InferenceRequest request = new AIProvider.InferenceRequest(
                "ollama:demo:1", List.of(AIProvider.ChatMessage.user("hello")));
        try {
            unreachable.generateResponse(request).get(15, TimeUnit.SECONDS);
            org.junit.jupiter.api.Assertions.fail("expected failure");
        } catch (Exception expected) {
            // unreachable ENR endpoint must surface a provider failure
        }
    }

    @Test
    void unloadedModelRejectionIsReportedAsModelProblem() {
        AIProvider.InferenceRequest request = new AIProvider.InferenceRequest(
                "not-loaded", List.of(AIProvider.ChatMessage.user("hello")));
        try {
            provider().generateResponse(request).get(15, TimeUnit.SECONDS);
            org.junit.jupiter.api.Assertions.fail("expected failure");
        } catch (Exception expected) {
            Throwable cause = expected.getCause() != null ? expected.getCause() : expected;
            String message = cause.getMessage();
            // HTTP 400 VALIDATION_FAILED from the ENR family surface is a model
            // configuration problem, never a generic connectivity failure.
            assertTrue(message.contains("not-loaded"),
                    "the rejected model must be named: " + message);
            assertTrue(message.contains("127.0.0.1:" + stubPort),
                    "the endpoint must be reported: " + message);
            assertTrue(message.contains("VALIDATION_FAILED")
                            && message.contains("Model not loaded"),
                    "the ENR error must be preserved: " + message);
            assertFalse(message.contains("ENR chat failed with HTTP 400"),
                    "a model rejection must not be reported as a raw HTTP error: " + message);
        }
    }

    @Test
    void streamingRejectionIsReportedAsModelProblem() {
        AIProvider.InferenceRequest request = new AIProvider.InferenceRequest(
                "not-loaded", List.of(AIProvider.ChatMessage.user("hello")));
        try {
            provider().streamResponse(request, chunk -> { }).get(15, TimeUnit.SECONDS);
            org.junit.jupiter.api.Assertions.fail("expected failure");
        } catch (Exception expected) {
            Throwable cause = expected.getCause() != null ? expected.getCause() : expected;
            assertTrue(cause.getMessage().contains("not-loaded"),
                    "the rejected model must be named: " + cause.getMessage());
        }
    }

    @Test
    void modelLifecycleLoadStateAndUnload() throws Exception {
        EnrProvider provider = provider();
        assertEquals(AIProvider.ModelLoadingState.NOT_LOADED,
                provider.modelLoadingState("evo").get(10, TimeUnit.SECONDS),
                "an unloaded model must be reported as NOT_LOADED");

        assertTrue(provider.loadModel("evo").get(15, TimeUnit.SECONDS),
                "loading a known model must succeed");
        assertEquals(AIProvider.ModelLoadingState.LOADED,
                provider.modelLoadingState("evo").get(10, TimeUnit.SECONDS));

        assertTrue(provider.unloadModel("evo").get(15, TimeUnit.SECONDS),
                "unloading a loaded model must succeed");
        assertEquals(AIProvider.ModelLoadingState.NOT_LOADED,
                provider.modelLoadingState("evo").get(10, TimeUnit.SECONDS));
        assertTrue(provider.supportsExplicitModelLoading(),
                "ENR requires explicit model loading and must advertise it");
    }

    @Test
    void loadFailurePreservesEnrErrorCodeAndDetails() {
        try {
            provider().loadModel("missing").get(15, TimeUnit.SECONDS);
            org.junit.jupiter.api.Assertions.fail("expected failure");
        } catch (Exception expected) {
            Throwable cause = expected.getCause() != null ? expected.getCause() : expected;
            String message = cause.getMessage();
            assertTrue(message.contains("missing"), message);
            assertTrue(message.contains("NOT_FOUND"), message);
            assertTrue(message.contains("Model not found"), message);
            assertTrue(message.contains("127.0.0.1:" + stubPort), message);
        }
    }

    @Test
    void unloadConflictPreservesEnrErrorCode() {
        try {
            provider().unloadModel("busy").get(15, TimeUnit.SECONDS);
            org.junit.jupiter.api.Assertions.fail("expected failure");
        } catch (Exception expected) {
            Throwable cause = expected.getCause() != null ? expected.getCause() : expected;
            String message = cause.getMessage();
            assertTrue(message.contains("CONFLICT"), message);
            assertTrue(message.contains("active session"), message);
            assertTrue(message.contains("HTTP 409"), message);
        }
    }

    @Test
    void resolvesBareModelNamesToEngineQualifiedIds() throws Exception {
        EnrProvider provider = provider();
        // Populates the provider's namespace cache from the stub catalog:
        // ["ollama:demo:1", "evo-native:demo.evo"]
        provider.listAvailableModels().get(10, TimeUnit.SECONDS);

        assertEquals("ollama:demo:1", provider.resolveModelIdentifier("demo:1"),
                "a bare Ollama model name must map to the ollama engine id ENR serves");
        assertEquals("evo-native:demo.evo", provider.resolveModelIdentifier("demo.evo"),
                "a bare evo-native file name must map to its evo-native id");
        assertEquals("ollama:demo:1", provider.resolveModelIdentifier("ollama:demo:1"),
                "an already engine-qualified id is preserved");
        assertEquals("unknown-model", provider.resolveModelIdentifier("unknown-model"),
                "no identifier may be invented for an unknown model");
        assertEquals("", provider.resolveModelIdentifier(""));
    }

    @Test
    void inferenceUsesTheEngineQualifiedId() throws Exception {
        EnrProvider provider = provider();
        provider.listAvailableModels().get(10, TimeUnit.SECONDS);
        AIProvider.InferenceResponse response = provider.generateResponse(
                new AIProvider.InferenceRequest("demo:1",
                        List.of(AIProvider.ChatMessage.user("hello"))))
                .get(10, TimeUnit.SECONDS);
        // The stub echoes the model it received: the engine-qualified id must be sent.
        assertEquals("enr answer for ollama:demo:1", response.content());
    }

    @Test
    void missingModelIsAConfigurationErrorNotAHardcodedModel() {        AIProvider.InferenceRequest request = new AIProvider.InferenceRequest(
                "", List.of(AIProvider.ChatMessage.user("hello")));
        try {
            provider().generateResponse(request).get(15, TimeUnit.SECONDS);
            org.junit.jupiter.api.Assertions.fail("expected failure");
        } catch (Exception expected) {
            Throwable cause = expected.getCause() != null ? expected.getCause() : expected;
            assertTrue(cause.getMessage().contains("explicitly selected model"),
                    "a missing model must be an explicit configuration error: "
                            + cause.getMessage());
        }
    }
}
