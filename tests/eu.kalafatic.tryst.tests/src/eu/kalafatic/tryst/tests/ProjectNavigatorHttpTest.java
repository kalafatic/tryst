package eu.kalafatic.tryst.tests;

import eu.kalafatic.tryst.application.lifecycle.ApplicationLifecycleCoordinator;
import eu.kalafatic.tryst.core.lifecycle.ApplicationLifecycleStage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Projects navigator control plane: the project context-menu backend actions (rename via
 * PUT, remove via DELETE) and the navigator UI contract (multi-select toolbar, local
 * context menu wiring, expandable project nodes) served by the embedded web client.
 */
class ProjectNavigatorHttpTest {

    private static final String BASE_HEADERS = "Content-Type";

    @Test
    void projectRenameRemoveAndNavigatorUiContract(@TempDir Path tempDir) throws Exception {
        String originalHome = System.getProperty("user.home");
        String originalAdminPassword = System.getProperty("tryst.admin.password");
        ApplicationLifecycleCoordinator coordinator = null;
        try {
            System.setProperty("user.home", tempDir.toAbsolutePath().toString());
            System.setProperty("tryst.admin.password", "admin123");
            coordinator = new ApplicationLifecycleCoordinator();
            coordinator.transitionTo(ApplicationLifecycleStage.PLATFORM_INITIALIZATION);
            coordinator.transitionTo(ApplicationLifecycleStage.CONFIGURATION_INITIALIZATION);
            coordinator.transitionTo(ApplicationLifecycleStage.CORE_SERVICE_INITIALIZATION);
            coordinator.transitionTo(ApplicationLifecycleStage.APPLICATION_READY);

            int port = coordinator.getHttpService().getPort();
            String base = "http://127.0.0.1:" + port;
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(5)).build();

            String token = login(client, base);
            assertNotNull(token, "admin login must succeed");

            // Static navigator UI contract (served to every browser client).
            String html = get(client, base + "/tryst", null);
            // Diagnostic artifact: the served navigator HTML is dumped so the embedded
            // JavaScript can be syntax-checked (node --check) during verification.
            try {
                java.nio.file.Path dump = java.nio.file.Path.of(
                        System.getProperty("java.io.tmpdir"), "tryst-navigator-app.html");
                java.nio.file.Files.writeString(dump, html);
                System.out.println("[NAV-UI] served HTML dumped to " + dump);
            } catch (Exception ignored) {
            }
            assertTrue(html.contains("id=\"projSelectAll\""),
                    "the navigator must expose a select-all checkbox");
            assertTrue(html.contains("expandAllProjects()") && html.contains("collapseAllProjects()"),
                    "the navigator must expose expand/collapse buttons");
            assertTrue(html.contains("window.trystLocalMenuItems"),
                    "the navigator must wire local context-menu actions");
            assertTrue(html.contains("data-ctx-local=\"true\""),
                    "project rows must opt into the local context menu");
            String css = get(client, base + "/tryst/css/app.css", null);
            assertTrue(css.contains(".proj-row") && css.contains(".nav-toolbar"),
                    "the navigator styles must be served");

            // Create -> rename -> remove a project through the real HTTP API.
            String created = post(client, base + "/api/projects", token,
                    "{\"name\": \"NavigatorTest\"}");
            assertTrue(created.contains("\"name\": \"NavigatorTest\""), created);
            String id = extract(created, "id");
            assertNotNull(id);

            String renamed = put(client, base + "/api/projects/" + id, token,
                    "{\"name\": \"NavigatorTestRenamed\"}");
            assertTrue(renamed.contains("\"name\": \"NavigatorTestRenamed\""), renamed);

            HttpResponse<String> delete = client.send(HttpRequest.newBuilder()
                    .uri(URI.create(base + "/api/projects/" + id))
                    .header("Authorization", "Bearer " + token)
                    .DELETE().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, delete.statusCode(), delete.body());
            assertTrue(delete.body().contains("\"success\": true"), delete.body());

            HttpResponse<String> after = client.send(HttpRequest.newBuilder()
                    .uri(URI.create(base + "/api/projects/" + id))
                    .header("Authorization", "Bearer " + token)
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(404, after.statusCode(),
                    "a removed project must no longer be resolvable");
        } finally {
            if (coordinator != null) {
                try {
                    coordinator.transitionTo(ApplicationLifecycleStage.WORKBENCH_RUNNING);
                    coordinator.transitionTo(ApplicationLifecycleStage.APPLICATION_SHUTDOWN);
                    coordinator.transitionTo(ApplicationLifecycleStage.SERVICE_DISPOSAL);
                    coordinator.transitionTo(ApplicationLifecycleStage.APPLICATION_TERMINATED);
                } catch (Exception ignored) {
                }
            }
            if (originalHome != null) {
                System.setProperty("user.home", originalHome);
            } else {
                System.clearProperty("user.home");
            }
            if (originalAdminPassword != null) {
                System.setProperty("tryst.admin.password", originalAdminPassword);
            } else {
                System.clearProperty("tryst.admin.password");
            }
        }
    }

    private String login(HttpClient client, String base) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(base + "/api/auth/login"))
                .header(BASE_HEADERS, "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"username\": \"admin\", \"password\": \"admin123\"}"))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            return null;
        }
        return extract(response.body(), "token");
    }

    private String get(HttpClient client, String url, String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder().uri(URI.create(url)).GET();
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        HttpResponse<String> response = client.send(builder.build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), url + " -> " + response.body());
        return response.body();
    }

    private String post(HttpClient client, String url, String token, String body) throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header(BASE_HEADERS, "application/json")
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(201, response.statusCode(), response.body());
        return response.body();
    }

    private String put(HttpClient client, String url, String token, String body) throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header(BASE_HEADERS, "application/json")
                .header("Authorization", "Bearer " + token)
                .PUT(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return response.body();
    }

    private static String extract(String json, String field) {
        String key = "\"" + field + "\"";
        int idx = json.indexOf(key);
        if (idx < 0) {
            return null;
        }
        int colon = json.indexOf(':', idx + key.length());
        int start = json.indexOf('"', colon + 1);
        int end = start < 0 ? -1 : json.indexOf('"', start + 1);
        return start < 0 || end < 0 ? null : json.substring(start + 1, end);
    }
}
