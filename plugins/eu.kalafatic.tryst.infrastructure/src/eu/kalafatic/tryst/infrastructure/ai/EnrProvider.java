package eu.kalafatic.tryst.infrastructure.ai;

import eu.kalafatic.tryst.core.error.TrystInfrastructureException;
import eu.kalafatic.tryst.core.log.TrystLog;
import eu.kalafatic.tryst.domain.ai.AIProvider;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * ENR inference provider for TRYST (Phase 6, WP-6.6). Consumes the ENR 1.0 wire contract
 * (base {@code /enr/v1}) over HTTP: health probe, model discovery, blocking chat and SSE
 * streaming. ENR is the default family inference engine; the Ollama provider remains
 * registered as an alternative (fallback), and both are selectable per task through the
 * existing AiModelRegistryService / ModelSelectionService.
 */
public class EnrProvider implements AIProvider {

    public static final String PROVIDER_ID = "enr-default";
    public static final String SYS_ENR_ENDPOINT = "tryst.enr.endpoint";
    public static final String DEFAULT_ENDPOINT = "http://localhost:28780";

    /** Deterministic engine namespace preference when several engines serve one name. */
    private static final List<String> ENGINE_PRIORITY =
            List.of("ollama", "evo-native", "llama-cpp");

    private final String providerId;
    private final String endpoint;
    private final Duration timeout;
    private final HttpClient httpClient;
    /**
     * Model identifiers published by the last successful discovery. ENR exposes one
     * namespace per engine ({@code ollama:<model>}, {@code evo-native:<file>},
     * {@code llama-cpp:<file>}); the catalog is needed to resolve a bare configured
     * identifier to the id ENR actually serves.
     */
    private volatile List<String> catalogIds = List.of();

    public EnrProvider() {
        this(PROVIDER_ID, resolveEndpoint(), Duration.ofSeconds(120));
    }

    public EnrProvider(String providerId, String endpoint, Duration timeout) {
        this.providerId = providerId == null || providerId.isBlank()
                ? PROVIDER_ID : providerId;
        this.endpoint = endpoint == null || endpoint.isBlank()
                ? resolveEndpoint()
                : (endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1)
                        : endpoint);
        this.timeout = timeout == null ? Duration.ofSeconds(120) : timeout;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10)).build();
    }

    public static String resolveEndpoint() {
        String property = System.getProperty(SYS_ENR_ENDPOINT);
        if (property != null && !property.isBlank()) {
            return property.trim();
        }
        String env = System.getenv("TRYST_ENR_ENDPOINT");
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        return DEFAULT_ENDPOINT;
    }

    @Override
    public String getProviderId() {
        return providerId;
    }

    @Override
    public String getEndpoint() {
        return endpoint;
    }

    @Override
    public CompletableFuture<Boolean> checkConnection() {
        return CompletableFuture.supplyAsync(() -> {
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(endpoint + "/health"))
                        .timeout(Duration.ofSeconds(5))
                        .GET().build();
                HttpResponse<String> response = httpClient.send(request,
                        HttpResponse.BodyHandlers.ofString());
                return response.statusCode() == 200;
            } catch (Exception e) {
                TrystLog.warn(EnrProvider.class, "ENR health probe failed: "
                        + e.getMessage());
                return false;
            }
        });
    }

    @Override
    public CompletableFuture<List<ProviderModelMetadata>> listAvailableModels() {
        return CompletableFuture.supplyAsync(() -> {
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(endpoint + "/enr/v1/models"))
                        .timeout(Duration.ofSeconds(15))
                        .GET().build();
                HttpResponse<String> response = httpClient.send(request,
                        HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) {
                    throw new TrystInfrastructureException(
                            "Failed to fetch models from ENR: HTTP "
                                    + response.statusCode());
                }
                List<ProviderModelMetadata> models = new ArrayList<>();
                String body = response.body();
                int index = 0;
                while ((index = body.indexOf("\"id\"", index)) >= 0) {
                    int colon = body.indexOf(':', index + 4);
                    if (colon < 0) {
                        break;
                    }
                    int startQuote = body.indexOf('"', colon + 1);
                    if (startQuote < 0) {
                        break;
                    }
                    int endQuote = body.indexOf('"', startQuote + 1);
                    if (endQuote < 0) {
                        break;
                    }
                    String id = body.substring(startQuote + 1, endQuote);
                    if (!id.isBlank()) {
                        models.add(new ProviderModelMetadata(id, 0, "", "standard",
                                "", ""));
                    }
                    index = endQuote + 1;
                }
                // Publish the parsed namespace for identifier resolution. The cache is
                // replaced atomically after a complete, successful discovery.
                List<String> ids = new ArrayList<>(models.size());
                for (ProviderModelMetadata model : models) {
                    ids.add(model.name());
                }
                this.catalogIds = List.copyOf(ids);
                return models;
            } catch (Exception e) {
                throw new TrystInfrastructureException(
                        "ENR model discovery failed: " + e.getMessage(), e);
            }
        });
    }

    /**
     * ENR model namespace resolution. ENR publishes one namespace per engine
     * ({@code ollama:<model>}, {@code evo-native:<file>}, {@code llama-cpp:<file>}) and its
     * chat surface requires the engine-qualified identifier. A configuration that stores a
     * bare model name (for example an Ollama identifier such as
     * {@code hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M}) is mapped to the catalog id ENR actually
     * serves. No identifier is ever invented: an unmatched value is returned unchanged.
     */
    @Override
    public String resolveModelIdentifier(String model) {
        if (model == null || model.isBlank()) {
            return model;
        }
        List<String> ids = catalogIds;
        if (ids.isEmpty()) {
            return model;
        }
        String trimmed = model.trim();
        if (ids.contains(trimmed)) {
            return trimmed;
        }
        // Bare model name → its engine-qualified catalog id.
        for (String engine : ENGINE_PRIORITY) {
            String candidate = engine + ":" + trimmed;
            if (ids.contains(candidate)) {
                return candidate;
            }
        }
        int colon = trimmed.indexOf(':');
        if (colon > 0) {
            String suffix = trimmed.substring(colon + 1);
            if (!suffix.isBlank()) {
                // A qualified id whose engine prefix is stale/unknown: find the catalog id
                // that serves the same model name.
                for (String engine : ENGINE_PRIORITY) {
                    String candidate = engine + ":" + suffix;
                    if (ids.contains(candidate)) {
                        return candidate;
                    }
                }
                for (String id : ids) {
                    int split = id.indexOf(':');
                    if (split > 0 && id.substring(split + 1).equals(suffix)) {
                        return id;
                    }
                }
            }
        }
        // An unqualified file name served by a file-based engine.
        for (String id : ids) {
            int split = id.indexOf(':');
            if (split > 0 && id.substring(split + 1).equals(trimmed)) {
                return id;
            }
        }
        return model;
    }

    @Override
    public CompletableFuture<InferenceResponse> generateResponse(InferenceRequest request) {
        return CompletableFuture.supplyAsync(() -> {
            String model = resolveModelIdentifier(request.model());
            try {
                String payload = buildChatPayload(request, model);
                HttpRequest httpRequest = HttpRequest.newBuilder()
                        .uri(URI.create(endpoint + "/enr/v1/chat"))
                        .header("Content-Type", "application/json")
                        .timeout(timeout)
                        .POST(HttpRequest.BodyPublishers.ofString(payload))
                        .build();
                long start = System.currentTimeMillis();
                HttpResponse<String> response = httpClient.send(httpRequest,
                        HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) {
                    throw new TrystInfrastructureException(
                            chatError(response.statusCode(), response.body(), model));
                }
                String content = extractJsonString(response.body(), "content");
                String finishReason = extractJsonString(response.body(), "finishReason");
                return new InferenceResponse(content == null ? "" : content,
                        finishReason == null ? "stop" : finishReason,
                        System.currentTimeMillis() - start, 0, 0);
            } catch (TrystInfrastructureException e) {
                throw e;
            } catch (Exception e) {
                throw new TrystInfrastructureException(
                        "ENR chat failed: " + e.getMessage(), e);
            }
        });
    }

    /**
     * Queries the ENR family surface for the loading state of a model:
     * {@code GET /enr/v1/models/{id}} returns 200 for a loaded model and 404 when it is
     * not loaded. The loading state is a hard execution prerequisite for ENR: the chat
     * surface rejects any model that has not been loaded.
     */
    @Override
    public CompletableFuture<ModelLoadingState> modelLoadingState(String requestedModel) {
        return CompletableFuture.supplyAsync(() -> {
            String model = resolveModelIdentifier(requestedModel);
            if (model == null || model.isBlank()) {
                return ModelLoadingState.UNKNOWN;
            }
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(endpoint + "/enr/v1/models/" + encodeId(model)))
                        .timeout(Duration.ofSeconds(15))
                        .GET().build();
                HttpResponse<String> response = httpClient.send(request,
                        HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
                    return ModelLoadingState.LOADED;
                }
                if (response.statusCode() == 404) {
                    return ModelLoadingState.NOT_LOADED;
                }
                TrystLog.warn(EnrProvider.class,
                        "ENR model state probe returned HTTP " + response.statusCode()
                                + " for model " + model);
                return ModelLoadingState.UNKNOWN;
            } catch (Exception e) {
                TrystLog.warn(EnrProvider.class,
                        "ENR model state probe failed for model " + model + ": " + e.getMessage());
                return ModelLoadingState.UNKNOWN;
            }
        });
    }

    /**
     * Loads a model into the ENR runtime via {@code POST /enr/v1/models/{id}/load}.
     * Only models present in ENR's model directories can be loaded; the error code and
     * message returned by ENR are preserved for diagnostics.
     */
    @Override
    public CompletableFuture<Boolean> loadModel(String model) {
        return postModelAction(resolveModelIdentifier(model), "load");
    }

    /**
     * Unloads a model from the ENR runtime via {@code POST /enr/v1/models/{id}/unload}.
     * ENR rejects unloading a model with active sessions (HTTP 409) unless forced; the
     * failure is reported with ENR's own code and message.
     */
    @Override
    public CompletableFuture<Boolean> unloadModel(String model) {
        return postModelAction(resolveModelIdentifier(model), "unload");
    }

    @Override
    public boolean supportsExplicitModelLoading() {
        return true;
    }

    private CompletableFuture<Boolean> postModelAction(String model, String action) {
        return CompletableFuture.supplyAsync(() -> {
            if (model == null || model.isBlank()) {
                throw new TrystInfrastructureException(
                        "ENR " + action + " requires an explicit model identifier; none was provided.");
            }
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(endpoint + "/enr/v1/models/" + encodeId(model)
                                + "/" + action))
                        .header("Content-Type", "application/json")
                        .timeout(timeout)
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build();
                HttpResponse<String> response = httpClient.send(request,
                        HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
                    return true;
                }
                throw new TrystInfrastructureException(
                        modelActionError(action, response.statusCode(), response.body(), model));
            } catch (TrystInfrastructureException e) {
                throw e;
            } catch (Exception e) {
                throw new TrystInfrastructureException("ENR model " + action
                        + " failed for '" + model + "': " + e.getMessage(), e);
            }
        });
    }

    private String modelActionError(String action, int statusCode, String body, String model) {
        TrystLog.error(EnrProvider.class,
                "ENR model " + action + " error HTTP " + statusCode + ": " + body);
        String code = extractJsonString(body, "code");
        String message = extractJsonString(body, "message");
        return "ENR could not " + action + " model '" + model + "' (HTTP " + statusCode + ")."
                + (code == null || code.isBlank() ? "" : "\nENR error: " + code
                        + (message == null || message.isBlank() ? "" : " — " + message))
                + "\nEndpoint: " + endpoint;
    }

    /** Percent-encodes a model id so ids containing '/' stay a single path segment. */
    private static String encodeId(String model) {
        return java.net.URLEncoder.encode(model, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20");
    }

    @Override
    public CompletableFuture<Void> streamResponse(InferenceRequest request,
            Consumer<String> chunkConsumer) {        return CompletableFuture.runAsync(() -> {
            String model = resolveModelIdentifier(request.model());
            try {
                String payload = buildChatPayload(request, model);
                HttpRequest httpRequest = HttpRequest.newBuilder()
                        .uri(URI.create(endpoint + "/enr/v1/chat/stream"))
                        .header("Content-Type", "application/json")
                        .timeout(timeout)
                        .POST(HttpRequest.BodyPublishers.ofString(payload))
                        .build();
                HttpResponse<java.util.stream.Stream<String>> response =
                        httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofLines());
                if (response.statusCode() != 200) {
                    String body;
                    try (java.util.stream.Stream<String> lines = response.body()) {
                        body = lines.limit(20).collect(java.util.stream.Collectors.joining("\n"));
                    }
                    throw new TrystInfrastructureException(
                            chatError(response.statusCode(), body, model));
                }
                try (java.util.stream.Stream<String> lines = response.body()) {
                    lines.forEach(line -> {
                        if (line == null || !line.startsWith("data:")) {
                            return;
                        }
                        String data = line.substring("data:".length()).trim();
                        String chunk = extractJsonString(data, "chunk");
                        boolean done = "true".equals(extractJsonString(data, "done"));
                        if (chunk != null && !chunk.isEmpty()) {
                            chunkConsumer.accept(chunk);
                        }
                        if (done) {
                            // terminal event
                        }
                    });
                }
            } catch (TrystInfrastructureException e) {
                throw e;
            } catch (Exception e) {
                throw new TrystInfrastructureException(
                        "ENR streaming chat failed: " + e.getMessage(), e);
            }
        });
    }

    /**
     * Builds a differentiated ENR chat error message. The ENR family surface rejects a
     * model it has not loaded with HTTP 400 {@code VALIDATION_FAILED} (or 404
     * {@code NOT_FOUND}); that is a model-configuration problem, not a connectivity
     * failure, and must be reported as such with the exact model and endpoint.
     */
    private String chatError(int statusCode, String body, String model) {
        TrystLog.error(EnrProvider.class,
                "ENR inference error HTTP " + statusCode + ": " + body);
        String message = extractJsonString(body, "message");
        String code = extractJsonString(body, "code");
        boolean modelProblem = statusCode == 400 || statusCode == 404;
        if (modelProblem) {
            return "ENR is reachable, but it rejected the inference request.\n\n"
                    + "Selected model: " + (model == null || model.isBlank() ? "(none)" : model)
                    + "\nEndpoint: " + endpoint
                    + (code == null || code.isBlank() ? "" : "\nENR error: " + code
                            + (message == null || message.isBlank() ? "" : " — " + message))
                    + "\n\nENR only serves models it has loaded, and the model must belong to "
                    + "this provider's discovered model list. Select one of the provider's "
                    + "models, or load the model in ENR and refresh the model list.";
        }
        return "ENR chat failed with HTTP " + statusCode + ": " + body;
    }

    private String buildChatPayload(InferenceRequest request, String model) {
        if (model == null || model.isBlank()) {
            // No implicit default: an unconfigured model is a configuration error, never
            // a silently substituted hardcoded model.
            throw new TrystInfrastructureException(
                    "ENR inference requires an explicitly selected model; no model was provided.");
        }
        StringBuilder messages = new StringBuilder();
        for (ChatMessage message : request.messages()) {
            if (messages.length() > 0) {
                messages.append(',');
            }
            messages.append("{\"role\":\"").append(escapeJson(message.role()))
                    .append("\",\"content\":\"").append(escapeJson(message.content()))
                    .append("\"}");
        }
        return "{\"model\":\"" + escapeJson(model) + "\",\"messages\":["
                + messages + "],\"temperature\":" + request.temperature()
                + ",\"maxTokens\":" + request.maxTokens() + "}";
    }

    private static String escapeJson(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }

    private static String extractJsonString(String json, String field) {
        if (json == null) {
            return null;
        }
        String key = "\"" + field + "\"";
        int idx = json.indexOf(key);
        if (idx < 0) {
            return null;
        }
        int colon = json.indexOf(':', idx + key.length());
        if (colon < 0) {
            return null;
        }
        int startQuote = json.indexOf('"', colon + 1);
        if (startQuote < 0) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        boolean escape = false;
        for (int i = startQuote + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (escape) {
                if (c == 'n') sb.append('\n');
                else if (c == 'r') sb.append('\r');
                else if (c == 't') sb.append('\t');
                else sb.append(c);
                escape = false;
            } else if (c == '\\') {
                escape = true;
            } else if (c == '"') {
                return sb.toString();
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
