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
    /** Family/runtime list payload (loaded models; empty until something is started). */
    private volatile String familyModelsJson = "[{\"id\":\"ollama:demo:1\",\"name\":\"demo:1\","
            + "\"provider\":\"ollama\",\"engine\":\"ollama\",\"sizeBytes\":1024,"
            + "\"available\":true},{\"id\":\"evo-native:demo.evo\",\"name\":\"demo.evo\","
            + "\"provider\":\"evo-native\",\"engine\":\"evo native\","
            + "\"sizeBytes\":2048,\"available\":true}]";
    /** Manager installed-catalog payload (available even when nothing is loaded). */
    private volatile String catalogModelsJson = "{\"models\":[]}";
    private volatile int startStatus = 200;
    private volatile int stopStatus = 200;
    private volatile String lastStartPayload = "";
    private volatile String lastStopPayload = "";
    /** Runtime id registered by a successful manager start (catalog alias case). */
    private volatile String managerStartRuntimeId = "";
    /** Runtime id currently registered by the stub runtime. */
    private volatile String loadedRuntimeId = "";
    /** Forces the family load surface to reject a model so the manager fallback runs. */
    private volatile boolean familyLoadRejects;

    @BeforeEach
    void setUp() throws Exception {
        stubServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubServer.createContext("/health", exchange -> respond(exchange, 200,
                "{\"application\":\"ENR\",\"status\":\"UP\"}"));
        stubServer.createContext("/enr/v1/models", exchange -> respond(exchange, 200,
                familyModelsJson));
        stubServer.createContext("/api/v1/catalog/models", exchange -> respond(exchange, 200,
                catalogModelsJson));
        stubServer.createContext("/api/v1/models/start", exchange -> {
            lastStartPayload = new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8);
            if (startStatus == 200 && !managerStartRuntimeId.isBlank()) {
                loadedRuntimeId = managerStartRuntimeId;
                loaded = true;
            }
            respond(exchange, startStatus, startStatus == 200
                    ? "{\"model\":{\"id\":\"started\",\"loaded\":true}}"
                    : "{\"error\":{\"code\":\"START_FAILED\",\"message\":\"cannot start\"}}");
        });
        stubServer.createContext("/api/v1/models/stop", exchange -> {
            lastStopPayload = new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8);
            respond(exchange, stopStatus, stopStatus == 200
                    ? "{\"stopped\":\"stopped\"}"
                    : "{\"error\":{\"code\":\"CONFLICT\",\"message\":\"model in use\"}}");
        });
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
                if (familyLoadRejects || "catalog-only".equals(model) || "missing".equals(model)) {
                    respond(exchange, 404,
                            "{\"code\":\"NOT_FOUND\",\"message\":\"Model not found: " + model + "\"}");
                    return;
                }
                loaded = true;
                loadedRuntimeId = model;
                respond(exchange, 200, "{\"model\":\"" + model + "\",\"success\":true,\"state\":\"ready\"}");
                return;
            }
            if ("unload".equals(action)) {
                if ("manager-only".equals(model)) {
                    respond(exchange, 404,
                            "{\"code\":\"NOT_FOUND\",\"message\":\"Model not loaded: "
                                    + model + "\"}");
                    return;
                }
                if ("busy".equals(model)) {
                    respond(exchange, 409,
                            "{\"code\":\"CONFLICT\",\"message\":\"Model " + model
                                    + " has 1 active session(s); cannot unload without force\"}");
                    return;
                }
                loaded = false;
                if (model.equals(loadedRuntimeId)) {
                    loadedRuntimeId = "";
                }
                respond(exchange, 200, "{\"model\":\"" + model + "\",\"success\":true}");
                return;
            }
            if ((!loadedRuntimeId.isBlank() && loadedRuntimeId.equals(model))
                    || (loaded && "evo".equals(model))) {
                respond(exchange, 200,
                        "{\"id\":\"" + model + "\",\"name\":\"" + model
                                + "\",\"state\":\"ready\",\"loaded\":true}");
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
    void discoversInstalledCatalogWhenNothingIsLoaded() throws Exception {
        familyModelsJson = "[]";
        catalogModelsJson = "{\"models\":["
                + "{\"id\":\"Qwen-Qwen3-14B-GGUF:Q4_K_M\",\"loaded\":false},"
                + "{\"id\":\"tiny-evo\",\"loaded\":false}]}";

        List<AIProvider.ProviderModelMetadata> models = provider().listAvailableModels()
                .get(10, TimeUnit.SECONDS);
        assertEquals(2, models.size(), "the installed catalog must be discovered even when "
                + "no model is loaded");
        assertTrue(models.stream().anyMatch(m -> m.name().equals("tiny-evo")));
    }

    @Test
    void mergesRuntimeAndCatalogModelsWithoutDuplicates() throws Exception {
        catalogModelsJson = "{\"models\":[{\"id\":\"ollama:demo:1\"},"
                + "{\"id\":\"installed-only\"}]}";
        List<String> ids = provider().listAvailableModels().get(10, TimeUnit.SECONDS)
                .stream().map(AIProvider.ProviderModelMetadata::name).toList();
        assertEquals(3, ids.size(), "runtime and catalog models are merged once: " + ids);
        assertTrue(ids.contains("ollama:demo:1"));
        assertTrue(ids.contains("evo-native:demo.evo"));
        assertTrue(ids.contains("installed-only"));
    }

    @Test
    void loadFallsBackToTheManagerStartApi() throws Exception {
        EnrProvider provider = provider();
        provider.listAvailableModels().get(10, TimeUnit.SECONDS);
        assertTrue(provider.loadModel("catalog-only").get(15, TimeUnit.SECONDS),
                "a catalog model that the family load cannot resolve is started by ENR");
        assertTrue(lastStartPayload.contains("catalog-only"), lastStartPayload);
    }

    @Test
    void unloadFallsBackToTheManagerStopApi() throws Exception {
        EnrProvider provider = provider();
        provider.listAvailableModels().get(10, TimeUnit.SECONDS);
        assertTrue(provider.unloadModel("manager-only").get(15, TimeUnit.SECONDS),
                "a started model that the family unload cannot resolve is stopped by ENR");
        assertTrue(lastStopPayload.contains("manager-only"), lastStopPayload);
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
    void catalogModelIsAddressableByItsEnrRuntimeId() throws Exception {
        // ENR registers a manager-started installed catalog model under its artifact
        // file base name (Ollama blob), not under the catalog id. TRYST must map the
        // catalog id to the runtime id for state, chat and unload.
        familyModelsJson = "[]";
        catalogModelsJson = "{\"models\":["
                + "{\"id\":\"Qwen-Qwen3-14B-GGUF:Q4_K_M\","
                + "\"file_name\":\"sha256-abc.gguf\"}]}";
        managerStartRuntimeId = "sha256-abc";
        familyLoadRejects = true;

        EnrProvider provider = provider();
        provider.listAvailableModels().get(10, TimeUnit.SECONDS);

        assertEquals(AIProvider.ModelLoadingState.NOT_LOADED,
                provider.modelLoadingState("Qwen-Qwen3-14B-GGUF:Q4_K_M")
                        .get(10, TimeUnit.SECONDS),
                "the catalog model is not loaded before the start");
        assertTrue(provider.loadModel("Qwen-Qwen3-14B-GGUF:Q4_K_M")
                        .get(15, TimeUnit.SECONDS),
                "the manager start must load the installed catalog model");
        assertEquals(AIProvider.ModelLoadingState.LOADED,
                provider.modelLoadingState("Qwen-Qwen3-14B-GGUF:Q4_K_M")
                        .get(10, TimeUnit.SECONDS),
                "the loaded state must be found through the runtime file alias");
        AIProvider.InferenceResponse response = provider.generateResponse(
                new AIProvider.InferenceRequest("Qwen-Qwen3-14B-GGUF:Q4_K_M",
                        List.of(AIProvider.ChatMessage.user("hello"))))
                .get(10, TimeUnit.SECONDS);
        assertEquals("enr answer for sha256-abc", response.content(),
                "chat must address the runtime id ENR registered");
        assertTrue(provider.unloadModel("Qwen-Qwen3-14B-GGUF:Q4_K_M")
                        .get(15, TimeUnit.SECONDS),
                "unload must release the runtime alias");
        assertEquals(AIProvider.ModelLoadingState.NOT_LOADED,
                provider.modelLoadingState("Qwen-Qwen3-14B-GGUF:Q4_K_M")
                        .get(10, TimeUnit.SECONDS));
    }

    @Test
    void loadedRuntimeAliasIsHiddenFromTheModelList() throws Exception {
        familyModelsJson = "[{\"id\":\"sha256-abc\",\"name\":\"sha256-abc\"}]";
        catalogModelsJson = "{\"models\":["
                + "{\"id\":\"Qwen-Qwen3-14B-GGUF:Q4_K_M\","
                + "\"file_name\":\"sha256-abc.gguf\"}]}";

        List<String> ids = provider().listAvailableModels().get(10, TimeUnit.SECONDS)
                .stream().map(AIProvider.ProviderModelMetadata::name).toList();
        assertTrue(ids.contains("Qwen-Qwen3-14B-GGUF:Q4_K_M"),
                "the installed catalog id must be offered: " + ids);
        assertFalse(ids.contains("sha256-abc"),
                "the artifact-alias id must not duplicate the model in the UI: " + ids);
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
        // Both lifecycle surfaces reject the model: the family error and the manager error
        // must both be preserved in the diagnostic message.
        startStatus = 404;
        try {
            provider().loadModel("missing").get(15, TimeUnit.SECONDS);
            org.junit.jupiter.api.Assertions.fail("expected failure");
        } catch (Exception expected) {
            Throwable cause = expected.getCause() != null ? expected.getCause() : expected;
            String message = cause.getMessage();
            assertTrue(message.contains("missing"), message);
            assertTrue(message.contains("START_FAILED"), message);
            assertTrue(message.contains("NOT_FOUND"), message);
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
    void doesNotMapDifferentModelsByTagAlone() throws Exception {
        // The catalog serves a renamed model that shares only the ":Q4_K_M" tag with the
        // configured identifier. That is a different name and must never be substituted.
        familyModelsJson = "[{\"id\":\"Qwen-Qwen3-14B-GGUF:Q4_K_M\"}]";
        EnrProvider provider = provider();
        provider.listAvailableModels().get(10, TimeUnit.SECONDS);

        assertEquals("hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M",
                provider.resolveModelIdentifier("hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M"),
                "a shared tag alone must not map one model onto another");
        assertEquals("Qwen-Qwen3-14B-GGUF:Q4_K_M",
                provider.resolveModelIdentifier("Qwen-Qwen3-14B-GGUF:Q4_K_M"),
                "the exact catalog identifier is preserved");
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
