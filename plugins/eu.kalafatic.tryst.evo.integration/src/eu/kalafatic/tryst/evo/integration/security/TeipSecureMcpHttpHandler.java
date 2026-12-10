package eu.kalafatic.tryst.evo.integration.security;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import eu.kalafatic.tryst.core.log.TrystLog;
import eu.kalafatic.tryst.domain.model.EvoConfiguration;
import eu.kalafatic.tryst.domain.model.EvoExecution;
import eu.kalafatic.tryst.evo.integration.mcp.McpServer;
import eu.kalafatic.tryst.evo.integration.service.EvoIntegrationService;

/**
 * Secure MCP endpoint for TRYST: TEIP-SEC 1.1 handshake plus an authenticated,
 * encrypted JSON-RPC channel for the {@code mcp} service.
 *
 * <p>It reuses the existing {@link McpServer} dispatcher, so MCP semantics,
 * initialization, tool discovery, tool invocation, scopes and error envelopes are
 * unchanged. Only the transport is replaced: plaintext requests are refused while the
 * configured mode requires TEIP-SEC.</p>
 */
public final class TeipSecureMcpHttpHandler implements HttpHandler {

    private static final String HANDSHAKE = "/teip/v1/secure/handshake";
    private static final String REQUEST = "/teip/v1/secure/request";
    private static final String STATUS = "/teip/v1/security";

    private final McpServer mcpServer;
    private final EvoIntegrationService evoIntegrationService;
    private final TeipSecureMcpResponder responder = new TeipSecureMcpResponder();

    public TeipSecureMcpHttpHandler(McpServer mcpServer,
            EvoIntegrationService evoIntegrationService) {
        this.mcpServer = mcpServer;
        this.evoIntegrationService = evoIntegrationService;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        String path = stripContext(exchange.getRequestURI().getPath());
        String method = exchange.getRequestMethod().toUpperCase(java.util.Locale.ROOT);
        try {
            if (HANDSHAKE.equals(path) && "POST".equals(method)) {
                String body = new String(exchange.getRequestBody().readAllBytes(),
                        StandardCharsets.UTF_8);
                String response = responder.handleHandshake(body,
                        remoteAddress(exchange));
                send(exchange, 200, response);
                return;
            }
            if (REQUEST.equals(path) && "POST".equals(method)) {
                handleSecureRequest(exchange);
                return;
            }
            if (STATUS.equals(path) && "GET".equals(method)) {
                send(exchange, 200, responder.status());
                return;
            }
            send(exchange, 404, "{\"code\":\"NOT_FOUND\",\"message\":\"Unknown TEIP-SEC "
                    + "MCP endpoint\"}");
        } catch (TeipSecurityException e) {
            TrystLog.warn(TeipSecureMcpHttpHandler.class,
                    "TEIP-SEC MCP request rejected: " + e.code());
            send(exchange, statusFor(e.code()), "{\"protocol\":\"TEIP-SEC\","
                    + "\"code\":\"" + TeipCryptoSupport.escape(e.code())
                    + "\",\"message\":\"" + TeipCryptoSupport.escape(e.getMessage())
                    + "\"}");
        } catch (Exception e) {
            TrystLog.error(TeipSecureMcpHttpHandler.class,
                    "TEIP-SEC MCP handler failed: " + e.getMessage(), e);
            send(exchange, 500, "{\"code\":\"INTERNAL_ERROR\",\"message\":\""
                    + TeipCryptoSupport.escape(e.getMessage()) + "\"}");
        } finally {
            exchange.close();
        }
    }

    private void handleSecureRequest(HttpExchange exchange) throws Exception {
        String body = new String(exchange.getRequestBody().readAllBytes(),
                StandardCharsets.UTF_8);
        String sessionId = exchange.getRequestHeaders().getFirst(
                TeipSecureTransport.SESSION_HEADER);
        String timestamp = exchange.getRequestHeaders().getFirst(
                TeipSecureTransport.TIMESTAMP_HEADER);
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        TeipSecureMcpResponder.Opened opened = responder.openRequest(sessionId,
                timestamp, body);

        String innerMethod = opened.method();
        String innerPath = opened.path();
        int status;
        String responseBody;
        if (("POST".equalsIgnoreCase(innerMethod))
                && ("/api/mcp".equals(innerPath) || "/mcp".equals(innerPath)
                        || innerPath.endsWith("/api/mcp"))) {
            responseBody = dispatchMcp(opened, authorization);
            status = 200;
        } else {
            status = 404;
            responseBody = "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32600,"
                    + "\"message\":\"Unsupported secure MCP path\"}}";
        }
        String sealed = responder.sealResponse(opened.sessionId(), opened.nonce(),
                status, responseBody);
        send(exchange, 200, sealed);
    }

    private String dispatchMcp(TeipSecureMcpResponder.Opened opened,
            String authorization) throws IOException {
        String rpcBody = opened.body();
        String executionId = opened.executionId().isBlank()
                ? opened.correlationId() : opened.executionId();
        if (executionId.isBlank()) {
            return "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32000,"
                    + "\"message\":\"Missing execution context: executionId required\"}}";
        }
        EvoConfiguration config = evoIntegrationService.getConfiguration();
        String expectedToken = config != null ? config.getAuthToken() : "";
        String presented = opened.authorization().isBlank()
                ? authorization : opened.authorization();
        if (expectedToken != null && !expectedToken.isBlank()) {
            String bearer = parseBearer(presented);
            if (bearer == null || !TeipCryptoSupport.constantTimeEquals(bearer,
                    expectedToken)) {
                return "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32000,"
                        + "\"message\":\"Authentication failed: invalid or missing"
                        + " bearer token\"}}";
            }
        }
        EvoExecution execution = evoIntegrationService
                .findExecutionByEvoExecutionId(executionId).orElse(null);
        if (execution == null) {
            return "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32000,"
                    + "\"message\":\"Unknown execution: "
                    + TeipCryptoSupport.escape(executionId) + "\"}}";
        }
        EvoExecution.ExecutionStatus executionStatus = execution.getStatus();
        if (executionStatus == EvoExecution.ExecutionStatus.COMPLETED
                || executionStatus == EvoExecution.ExecutionStatus.FAILED
                || executionStatus == EvoExecution.ExecutionStatus.CANCELLED) {
            return "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32000,"
                    + "\"message\":\"Execution is not active\"}}";
        }
        Set<String> scopes = parseScopes(execution.getGrantedScopes());
        String peer = responder.peerId(opened.sessionId());
        return mcpServer.handleJsonRpcRequest(rpcBody, executionId,
                peer == null ? "evo-mcp-client" : peer, "default-proj",
                execution.getTrystTaskId(), scopes);
    }

    private static Set<String> parseScopes(String raw) {
        Set<String> scopes = new HashSet<>();
        if (raw == null || raw.isBlank()) {
            return scopes;
        }
        for (String scope : raw.split("[,\\s]+")) {
            if (!scope.isBlank()) {
                scopes.add(scope.trim());
            }
        }
        return scopes;
    }

    private static String parseBearer(String header) {
        if (header == null) {
            return null;
        }
        String trimmed = header.trim();
        if (trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String token = trimmed.substring(7).trim();
            return token.isBlank() ? null : token;
        }
        return null;
    }

    private static String stripContext(String path) {
        if (path == null) {
            return "/";
        }
        if (path.startsWith("/tryst/teip/")) {
            return path.substring("/tryst".length());
        }
        return path;
    }

    private static String remoteAddress(HttpExchange exchange) {
        try {
            return exchange.getRemoteAddress().getAddress().getHostAddress();
        } catch (Exception e) {
            return null;
        }
    }

    private static int statusFor(String code) {
        switch (code) {
            case TeipSecurityException.SECURITY_UNKNOWN_SESSION:
            case TeipSecurityException.SECURITY_SESSION_EXPIRED:
            case TeipSecurityException.SECURITY_IDENTITY_REVOKED:
            case TeipSecurityException.SECURITY_AUTHENTICATION_FAILED:
                return 401;
            case TeipSecurityException.SECURITY_REPLAY:
            case TeipSecurityException.SECURITY_ENROLLMENT_DENIED:
                return 409;
            case TeipSecurityException.SECURITY_REQUIRED:
                return 403;
            default:
                return 400;
        }
    }

    private static void send(HttpExchange exchange, int status, String body)
            throws IOException {
        byte[] bytes = body == null ? new byte[0]
                : body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type",
                status == 200 && body != null && body.startsWith("{\"protocol\"")
                        ? "application/json" : "text/plain");
        // No wildcard CORS: the secure channel is explicit and origin-agnostic; browsers
        // must use the documented local UI origin if cross-origin access is enabled.
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
