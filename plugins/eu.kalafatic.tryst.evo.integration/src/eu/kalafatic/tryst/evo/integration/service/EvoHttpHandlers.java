package eu.kalafatic.tryst.evo.integration.service;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import eu.kalafatic.tryst.core.log.TrystLog;
import eu.kalafatic.tryst.domain.model.EvoConfiguration;
import eu.kalafatic.tryst.domain.model.EvoExecution;
import eu.kalafatic.tryst.domain.model.EvoExecutionEvent;
import eu.kalafatic.tryst.domain.security.PermissionManager;
import eu.kalafatic.tryst.evo.integration.client.TeipClient;
import eu.kalafatic.tryst.evo.integration.mcp.McpServer;
import eu.kalafatic.tryst.evo.integration.model.TeipModels.*;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * HTTP Handlers exposing /api/integration/evo/* endpoints and /api/mcp endpoint.
 */
public final class EvoHttpHandlers {

    private EvoHttpHandlers() {}

    public static class EvoIntegrationHandler implements HttpHandler {
        private final EvoIntegrationService evoIntegrationService;
        private final PermissionManager permissionManager;

        public EvoIntegrationHandler(EvoIntegrationService evoIntegrationService, PermissionManager permissionManager) {
            this.evoIntegrationService = evoIntegrationService;
            this.permissionManager = permissionManager != null ? permissionManager : new PermissionManager();
        }

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();
            // Handle context path prefix e.g. /tryst/api/integration/evo -> /api/integration/evo
            if (path.contains("/api/integration/evo")) {
                path = path.substring(path.indexOf("/api/integration/evo"));
            }
            String method = exchange.getRequestMethod().toUpperCase();

            // JSON content type; CORS only for explicitly allow-listed origins.
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            eu.kalafatic.tryst.infrastructure.server.HttpCors.apply(exchange,
                    "Content-Type, Authorization, Idempotency-Key");

            if ("OPTIONS".equals(method)) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }

            try {
                if ("/api/integration/evo/config".equals(path)) {
                    if ("GET".equals(method)) {
                        handleGetConfig(exchange);
                    } else if ("POST".equals(method)) {
                        handleUpdateConfig(exchange);
                    } else {
                        sendError(exchange, 405, "Method Not Allowed");
                    }
                    return;
                }

                if ("/api/integration/evo/health".equals(path) && "GET".equals(method)) {
                    handleHealthCheck(exchange);
                    return;
                }

                if ("/api/integration/evo/capabilities".equals(path) && "GET".equals(method)) {
                    handleGetCapabilities(exchange);
                    return;
                }

                if ("/api/integration/evo/executions".equals(path)) {
                    if ("GET".equals(method)) {
                        handleGetExecutions(exchange);
                    } else if ("POST".equals(method)) {
                        handleCreateExecution(exchange);
                    } else {
                        sendError(exchange, 405, "Method Not Allowed");
                    }
                    return;
                }

                if (path.startsWith("/api/integration/evo/executions/")) {
                    String sub = path.substring("/api/integration/evo/executions/".length());
                    if (sub.endsWith("/cancel") && "POST".equals(method)) {
                        String execId = sub.substring(0, sub.length() - "/cancel".length());
                        handleCancelExecution(exchange, execId);
                        return;
                    }
                    if (sub.endsWith("/events") && "GET".equals(method)) {
                        String execId = sub.substring(0, sub.length() - "/events".length());
                        handleGetExecutionEvents(exchange, execId);
                        return;
                    }
                    if (sub.endsWith("/result") && "GET".equals(method)) {
                        String execId = sub.substring(0, sub.length() - "/result".length());
                        handleGetExecutionResult(exchange, execId);
                        return;
                    }
                    if ("GET".equals(method)) {
                        handleGetSingleExecution(exchange, sub);
                        return;
                    }
                }

                sendError(exchange, 404, "Not Found");
            } catch (Exception e) {
                TrystLog.error(EvoIntegrationHandler.class, "Error processing EVO API request: " + e.getMessage(), e);
                sendError(exchange, 500, "Internal Server Error: " + e.getMessage());
            }
        }

        private void handleGetConfig(HttpExchange exchange) throws IOException {
            EvoConfiguration c = evoIntegrationService.getConfiguration();
            String json = String.format("{\"endpoint\":\"%s\",\"enabled\":%b,\"timeoutSeconds\":%d,\"maxRetries\":%d,\"hasAuthToken\":%b}",
                    TeipClient.escapeJson(c.getEndpoint()), c.isEnabled(), c.getTimeoutSeconds(), c.getMaxRetries(),
                    c.getAuthToken() != null && !c.getAuthToken().isBlank());
            sendResponse(exchange, 200, json);
        }

        private void handleUpdateConfig(HttpExchange exchange) throws IOException {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String endpoint = TeipClient.extractJsonString(body, "endpoint");
            String authToken = TeipClient.extractJsonString(body, "authToken");
            boolean enabled = body.contains("\"enabled\":true") || body.contains("\"enabled\": true");
            int timeout = (int) TeipClient.extractJsonLong(body, "timeoutSeconds", 60);
            int maxRetries = (int) TeipClient.extractJsonLong(body, "maxRetries", 3);

            evoIntegrationService.updateConfiguration(endpoint, authToken, enabled, timeout, maxRetries);
            sendResponse(exchange, 200, "{\"success\":true,\"message\":\"EVO configuration updated.\"}");
        }

        private void handleHealthCheck(HttpExchange exchange) throws IOException {
            try {
                TeipHealthResponse hr = evoIntegrationService.checkHealth();
                String json = String.format("{\"connected\":true,\"status\":\"%s\",\"protocol\":\"%s\",\"version\":\"%s\",\"engineVersion\":\"%s\",\"nodeId\":\"%s\",\"uptimeSeconds\":%d}",
                        hr.status(), hr.protocol(), hr.version(), hr.engineVersion(), hr.nodeId(), hr.uptimeSeconds());
                sendResponse(exchange, 200, json);
            } catch (Exception e) {
                String json = String.format("{\"connected\":false,\"status\":\"DOWN\",\"error\":\"%s\"}", TeipClient.escapeJson(e.getMessage()));
                sendResponse(exchange, 200, json);
            }
        }

        private void handleGetCapabilities(HttpExchange exchange) throws IOException {
            try {
                TeipCapabilitiesResponse resp = evoIntegrationService.getCapabilities();
                StringBuilder sb = new StringBuilder("{\"capabilities\":[");
                for (int i = 0; i < resp.capabilities().size(); i++) {
                    if (i > 0) sb.append(",");
                    var c = resp.capabilities().get(i);
                    sb.append(String.format("{\"id\":\"%s\",\"name\":\"%s\",\"supportedModes\":[%s],\"requiredScopes\":[%s]}",
                            c.id(), c.name(),
                            String.join(",", c.supportedModes().stream().map(m -> "\"" + m + "\"").toList()),
                            String.join(",", c.requiredScopes().stream().map(s -> "\"" + s + "\"").toList())));
                }
                sb.append("],\"availableModels\":[");
                for (int i = 0; i < resp.availableModels().size(); i++) {
                    if (i > 0) sb.append(",");
                    var m = resp.availableModels().get(i);
                    sb.append(String.format("{\"id\":\"%s\",\"name\":\"%s\",\"contextWindowTokens\":%d,\"recommended\":%b}",
                            m.id(), m.name(), m.contextWindowTokens(), m.recommended()));
                }
                sb.append("]}");
                sendResponse(exchange, 200, sb.toString());
            } catch (Exception e) {
                sendError(exchange, 503, "Capabilities unavailable: " + e.getMessage());
            }
        }

        private void handleGetExecutions(HttpExchange exchange) throws IOException {
            String query = exchange.getRequestURI().getQuery();
            String taskId = null;
            if (query != null && query.contains("taskId=")) {
                for (String p : query.split("&")) {
                    if (p.startsWith("taskId=")) {
                        taskId = p.substring("taskId=".length());
                    }
                }
            }

            List<EvoExecution> list = taskId != null && !taskId.isBlank()
                    ? evoIntegrationService.getExecutionsForTask(taskId)
                    : evoIntegrationService.getAllExecutions();

            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) sb.append(",");
                EvoExecution ex = list.get(i);
                sb.append(String.format("{\"id\":\"%s\",\"trystTaskId\":\"%s\",\"evoExecutionId\":\"%s\",\"capability\":\"%s\",\"aiMode\":\"%s\",\"status\":\"%s\",\"phase\":\"%s\",\"progress\":%.2f,\"summary\":\"%s\",\"error\":\"%s\",\"createdAt\":\"%s\"}",
                        ex.getId(), ex.getTrystTaskId(),
                        ex.getEvoExecutionId() != null ? ex.getEvoExecutionId() : "",
                        ex.getCapability(), ex.getAiMode(), ex.getStatus(),
                        TeipClient.escapeJson(ex.getPhase()), ex.getProgress(),
                        TeipClient.escapeJson(ex.getSummary()), TeipClient.escapeJson(ex.getError()),
                        ex.getCreatedAt()));
            }
            sb.append("]");
            sendResponse(exchange, 200, sb.toString());
        }

        private void handleCreateExecution(HttpExchange exchange) throws Exception {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String taskId = TeipClient.extractJsonString(body, "trystTaskId");
            String capability = TeipClient.extractJsonString(body, "capability");
            String aiMode = TeipClient.extractJsonString(body, "aiMode");
            String instruction = TeipClient.extractJsonString(body, "instruction");
            String model = TeipClient.extractJsonString(body, "model");
            String idemKey = TeipClient.extractJsonString(body, "idempotencyKey");

            if (taskId == null || taskId.isBlank()) {
                sendError(exchange, 400, "Missing required parameter: trystTaskId");
                return;
            }

            EvoExecution exec = evoIntegrationService.createExecution(
                    taskId,
                    null,
                    capability != null ? capability : "CODE_IMPLEMENTATION",
                    aiMode != null ? aiMode : "DEFAULT",
                    model,
                    instruction != null ? instruction : "Perform task implementation",
                    List.of(),
                    List.of("read:workspace", "read:task", "write:workspace"),
                    idemKey != null ? idemKey : UUID.randomUUID().toString()
            );

            String json = String.format("{\"id\":\"%s\",\"evoExecutionId\":\"%s\",\"status\":\"%s\"}",
                    exec.getId(), exec.getEvoExecutionId() != null ? exec.getEvoExecutionId() : "", exec.getStatus());
            sendResponse(exchange, 201, json);
        }

        private void handleCancelExecution(HttpExchange exchange, String localId) throws Exception {
            evoIntegrationService.cancelExecution(localId);
            sendResponse(exchange, 200, "{\"success\":true,\"message\":\"Execution cancelled\"}");
        }

        private void handleGetSingleExecution(HttpExchange exchange, String localId) throws IOException {
            Optional<EvoExecution> opt = evoIntegrationService.getExecution(localId);
            if (opt.isEmpty()) {
                sendError(exchange, 404, "Execution not found");
                return;
            }
            EvoExecution ex = opt.get();
            String json = String.format("{\"id\":\"%s\",\"trystTaskId\":\"%s\",\"evoExecutionId\":\"%s\",\"capability\":\"%s\",\"aiMode\":\"%s\",\"status\":\"%s\",\"phase\":\"%s\",\"progress\":%.2f,\"summary\":\"%s\",\"error\":\"%s\",\"createdAt\":\"%s\"}",
                    ex.getId(), ex.getTrystTaskId(),
                    ex.getEvoExecutionId() != null ? ex.getEvoExecutionId() : "",
                    ex.getCapability(), ex.getAiMode(), ex.getStatus(),
                    TeipClient.escapeJson(ex.getPhase()), ex.getProgress(),
                    TeipClient.escapeJson(ex.getSummary()), TeipClient.escapeJson(ex.getError()),
                    ex.getCreatedAt());
            sendResponse(exchange, 200, json);
        }

        private void handleGetExecutionEvents(HttpExchange exchange, String localId) throws IOException {
            List<EvoExecutionEvent> events = evoIntegrationService.getExecutionEvents(localId, 0, 100);
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < events.size(); i++) {
                if (i > 0) sb.append(",");
                var ev = events.get(i);
                sb.append(String.format("{\"eventId\":\"%s\",\"sequence\":%d,\"eventType\":\"%s\",\"timestamp\":\"%s\",\"correlationId\":\"%s\",\"data\":%s}",
                        ev.getEventId(), ev.getSequence(), ev.getEventType(), ev.getTimestamp(), ev.getCorrelationId(), ev.getDataJson()));
            }
            sb.append("]");
            sendResponse(exchange, 200, sb.toString());
        }

        private void handleGetExecutionResult(HttpExchange exchange, String localId) throws Exception {
            TeipExecutionResult res = evoIntegrationService.getRemoteResult(localId);
            String json = String.format("{\"executionId\":\"%s\",\"status\":\"%s\",\"summary\":\"%s\",\"patch\":\"%s\",\"completedAt\":\"%s\"}",
                    res.executionId(), res.status(), TeipClient.escapeJson(res.summary()), TeipClient.escapeJson(res.patch()), res.completedAt());
            sendResponse(exchange, 200, json);
        }

        private void sendResponse(HttpExchange exchange, int status, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        }

        private void sendError(HttpExchange exchange, int status, String message) throws IOException {
            sendResponse(exchange, status, String.format("{\"error\":{\"code\":\"ERROR\",\"message\":\"%s\"}}", TeipClient.escapeJson(message)));
        }
    }

    public static class McpHttpHandler implements HttpHandler {
        private final McpServer mcpServer;
        private final EvoIntegrationService evoIntegrationService;

        public McpHttpHandler(McpServer mcpServer, EvoIntegrationService evoIntegrationService) {
            this.mcpServer = Objects.requireNonNull(mcpServer, "mcpServer must not be null");
            this.evoIntegrationService = Objects.requireNonNull(evoIntegrationService, "evoIntegrationService must not be null");
        }

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            eu.kalafatic.tryst.infrastructure.server.HttpCors.apply(exchange,
                    "Content-Type, Authorization, X-Execution-Id, X-Correlation-Id");

            String method = exchange.getRequestMethod().toUpperCase();
            if ("OPTIONS".equals(method)) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }

            // TEIP-SEC 1.1: in production the MCP plane is only reachable through the
            // authenticated, encrypted envelope. There is no plaintext fallback.
            if (eu.kalafatic.tryst.evo.integration.security.TeipSecureTransport.enabled()) {
                writeJsonRpcError(exchange, null, -32000,
                        "SECURITY_REQUIRED: TEIP-SEC secure transport is mandatory. "
                                + "Use the TEIP-SEC MCP channel or set "
                                + "tryst.teip.security.mode=development explicitly for "
                                + "an audited migration window.");
                return;
            }

            if (!"POST".equals(method)) {
                byte[] err = "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32600,\"message\":\"HTTP POST required\"}}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(405, err.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(err);
                }
                return;
            }

            // TEIP 1.1 §8.2: Authorization: Bearer <tryst-mcp-token> is REQUIRED and ENFORCED.
            // The shared token is the configured EVO integration authToken. When no token is
            // configured, only loopback callers are admitted (explicit development fallback).
            String authHeader = exchange.getRequestHeaders().getFirst("Authorization");
            String bearer = parseBearer(authHeader);
            EvoConfiguration config = evoIntegrationService.getConfiguration();
            String expectedToken = config != null ? config.getAuthToken() : "";
            if (expectedToken != null && !expectedToken.isBlank()) {
                if (bearer == null || !constantTimeEquals(bearer, expectedToken)) {
                    writeJsonRpcError(exchange, null, -32000, "Authentication failed: invalid or missing bearer token");
                    return;
                }
            } else {
                java.net.InetAddress remote = exchange.getRemoteAddress().getAddress();
                if (remote == null || !remote.isLoopbackAddress()) {
                    writeJsonRpcError(exchange, null, -32000, "Authentication failed: no MCP token configured; only loopback callers are admitted in development mode");
                    return;
                }
            }

            // TEIP 1.1 §8.2: X-Execution-Id is REQUIRED. Scopes are derived from the
            // creating execution's persisted record (evo_executions.granted_scopes).
            String executionId = exchange.getRequestHeaders().getFirst("X-Execution-Id");
            if (executionId == null || executionId.isBlank()) {
                writeJsonRpcError(exchange, null, -32000, "Missing execution context: X-Execution-Id header required");
                return;
            }
            EvoExecution execution = evoIntegrationService.findExecutionByEvoExecutionId(executionId).orElse(null);
            if (execution == null) {
                writeJsonRpcError(exchange, null, -32000, "Unknown execution: " + executionId);
                return;
            }
            EvoExecution.ExecutionStatus status = execution.getStatus();
            if (status == EvoExecution.ExecutionStatus.COMPLETED
                    || status == EvoExecution.ExecutionStatus.FAILED
                    || status == EvoExecution.ExecutionStatus.CANCELLED) {
                writeJsonRpcError(exchange, null, -32000, "Execution is not active: " + executionId + " (" + status + ")");
                return;
            }

            Set<String> scopes = parseScopes(execution.getGrantedScopes());

            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String respJson = mcpServer.handleJsonRpcRequest(
                    body,
                    executionId,
                    "evo-client",
                    "default-proj",
                    execution.getTrystTaskId(),
                    scopes
            );

            byte[] bytes = respJson.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        }

        private static String parseBearer(String authorizationHeader) {
            if (authorizationHeader == null) return null;
            String trimmed = authorizationHeader.trim();
            if (trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
                String token = trimmed.substring(7).trim();
                return token.isBlank() ? null : token;
            }
            return null;
        }

        private static boolean constantTimeEquals(String a, String b) {
            if (a.length() != b.length()) return false;
            int result = 0;
            for (int i = 0; i < a.length(); i++) {
                result |= a.charAt(i) ^ b.charAt(i);
            }
            return result == 0;
        }

        private static Set<String> parseScopes(String grantedScopes) {
            if (grantedScopes == null || grantedScopes.isBlank()) {
                return Set.of();
            }
            Set<String> scopes = new java.util.LinkedHashSet<>();
            for (String scope : grantedScopes.split(",")) {
                String s = scope.trim();
                if (!s.isBlank()) {
                    scopes.add(s);
                }
            }
            return scopes;
        }

        private static void writeJsonRpcError(HttpExchange exchange, String id, int code, String message) throws IOException {
            String body = String.format("{\"jsonrpc\":\"2.0\",\"id\":%s,\"error\":{\"code\":%d,\"message\":\"%s\"}}",
                    id != null ? id : "null", code, TeipClient.escapeJson(message));
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        }
    }
}
