package eu.kalafatic.tryst.infrastructure.server;

import com.sun.net.httpserver.HttpExchange;

/**
 * Explicit CORS policy for the TRYST HTTP surfaces.
 *
 * <p>There is no wildcard by default. The browser UI is served same-origin. Cross-origin
 * callers (for example a separately hosted control panel) must be listed in
 * {@code tryst.http.cors.origins}; only an operator-configured literal {@code *} enables a
 * wildcard, and that configuration is intentionally conspicuous.</p>
 */
public final class HttpCors {

    public static final String PROPERTY = "tryst.http.cors.origins";

    private HttpCors() {
    }

    public static void apply(HttpExchange exchange, String allowHeaders) {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (origin == null || origin.isBlank()) {
            return;
        }
        String configured = System.getProperty(PROPERTY, "");
        boolean allowed = false;
        if (configured != null) {
            for (String candidate : configured.split(",")) {
                String value = candidate.trim();
                if (value.isEmpty()) {
                    continue;
                }
                if ("*".equals(value) || value.equals(origin)) {
                    allowed = true;
                    break;
                }
            }
        }
        if (!allowed) {
            return;
        }
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", origin);
        exchange.getResponseHeaders().add("Vary", "Origin");
        exchange.getResponseHeaders().set("Access-Control-Allow-Methods",
                "GET, POST, PUT, DELETE, OPTIONS");
        exchange.getResponseHeaders().set("Access-Control-Allow-Headers",
                allowHeaders == null ? "Content-Type, Authorization"
                        : allowHeaders);
    }
}
