package eu.kalafatic.tryst.tests;

import eu.kalafatic.tryst.core.config.ConfigurationService;
import eu.kalafatic.tryst.domain.security.AuthenticationService;
import eu.kalafatic.tryst.domain.security.PermissionManager;
import eu.kalafatic.tryst.infrastructure.persistence.SchemaMigrationService;
import eu.kalafatic.tryst.infrastructure.persistence.SqliteDatabaseManager;
import eu.kalafatic.tryst.infrastructure.persistence.repository.SqliteUserRepository;
import eu.kalafatic.tryst.infrastructure.persistence.repository.SqliteUserSessionRepository;
import eu.kalafatic.tryst.infrastructure.server.TrystHttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies mandatory TRYST integration into the canonical EVO Family UI design
 * system (evo-ui/css/evo.css) and the shared EVO workbench interaction layer.
 */
public class EvoFamilyUiIntegrationTest {

    /** SHA-256 of the canonical EVO-Code stylesheet (evo-ui/css/evo.css). */
    private static final String CANONICAL_EVO_CSS_SHA256 =
            "29badc3873f0bc8b07893253f1b5a3fcbcf5fc0c9f6f93ee03156963518dd4a6";

    @TempDir
    Path tempDir;

    private SqliteDatabaseManager databaseManager;
    private TrystHttpServer httpServer;
    private HttpClient httpClient;

    @BeforeEach
    void setUp() {
        httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build();
        Path dbPath = tempDir.resolve("tryst-ui-test.db");
        databaseManager = new SqliteDatabaseManager(dbPath);
        databaseManager.initialize();
        new SchemaMigrationService(databaseManager).migrate();
    }

    @AfterEach
    void tearDown() {
        if (httpServer != null) {
            httpServer.stop();
        }
        if (databaseManager != null) {
            databaseManager.close();
        }
    }

    private void startServer() {
        SqliteUserRepository userRepository = new SqliteUserRepository(databaseManager);
        SqliteUserSessionRepository sessionRepository = new SqliteUserSessionRepository(databaseManager);
        AuthenticationService authenticationService =
                new AuthenticationService(userRepository, sessionRepository, new PermissionManager());
        authenticationService.bootstrapAdmin("admin", "AdminPass123!");
        ConfigurationService configurationService = new ConfigurationService(tempDir);

        httpServer = new TrystHttpServer("127.0.0.1", 0, null);
        httpServer.setPhase4Dependencies(
                authenticationService, userRepository, sessionRepository,
                null, null, null, null, null, null, null, null, null,
                configurationService, databaseManager, null, null
        );
        httpServer.start();
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + httpServer.getPort() + path))
                .GET().build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static String sha256(String body) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(digest.digest(body.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void trystClientLoadsCanonicalEvoDesignSystemAndWorkbenchShell() throws Exception {
        startServer();

        HttpResponse<String> index = get("/tryst");
        assertEquals(200, index.statusCode());
        String html = index.body();

        int evoLink = html.indexOf("evo-ui/css/evo.css");
        int appLink = html.indexOf("css/app.css");
        assertTrue(evoLink > 0, "TRYST must link the canonical evo-ui/css/evo.css");
        assertTrue(appLink > evoLink, "canonical EVO CSS must be loaded before the TRYST product stylesheet");

        assertTrue(html.contains("data-theme=\"light\""), "TRYST must expose the canonical theme attribute");
        assertTrue(html.contains("data-density=\"standard\""), "TRYST must expose the canonical density attribute");
        assertTrue(html.contains("class=\"app-header"), "header must use the canonical EVO app-header component");
        assertTrue(html.contains("class=\"app-nav"), "navigation must use the canonical EVO app-nav component");
        assertTrue(html.contains("brand-mark"), "brand must use the canonical EVO brand components");
        assertTrue(html.contains("evo-icon"), "shared components/diagnostics must use canonical EVO SVG icons");
        assertTrue(html.contains("id=\"trystInspector\""), "workbench must expose the context inspector");
        assertTrue(html.contains("id=\"trystSidebarBtn\""), "workbench must expose collapsible navigation");
        assertTrue(html.contains("id=\"trystDensityBtn\""), "workbench must expose density switching");
        assertTrue(html.contains("id=\"trystQuickFilter\""), "workbench must expose quick search/filter");
        assertTrue(html.contains("applyQuickFilter(this.value)"), "quick filter must be wired to the workbench script");
        assertTrue(html.contains("js/tryst-workbench.js"), "workbench interaction layer must be delivered");
        assertTrue(html.contains("TRYST Production Platform"), "TRYST identity must remain in the served client");

        // Existing TRYST-specific workflows and bridges are preserved.
        assertTrue(html.contains("id=\"studioTab\""), "Studio workflow must remain");
        assertTrue(html.contains("id=\"projectsTab\""), "Projects workflow must remain");
        assertTrue(html.contains("id=\"queueTab\""), "Task queue workflow must remain");
        assertTrue(html.contains("id=\"reviewsTab\""), "Review/approval workflow must remain");
        assertTrue(html.contains("id=\"adminTab\""), "Administration workflow must remain");
        assertTrue(html.contains("id=\"diffContainer\""), "diff viewer must remain");
        assertTrue(html.contains("id=\"studioEditorBody\""), "studio editor must remain");
        assertTrue(html.contains("id=\"studioInstructionPanel\""),
                "studio AI input panel must remain addressable");
        assertTrue(html.contains("id=\"studioAiInputSplitter\""),
                "studio AI output/input resize sash must be present");
        assertTrue(html.contains("studio-ai-input") && html.contains("studio-ai-feed"),
                "studio AI output/input panels must use the unified panel styles");
        assertTrue(html.contains("clean.startsWith(base + '/')"), "context-path apiUrl bridge must remain");
    }

    @Test
    void canonicalEvoStylesheetIsServedVerbatim() throws Exception {
        startServer();

        HttpResponse<String> css = get("/tryst/evo-ui/css/evo.css");
        assertEquals(200, css.statusCode());
        assertTrue(css.headers().firstValue("Content-Type").orElse("").startsWith("text/css"),
                "canonical stylesheet must be served as text/css");
        assertTrue(css.headers().firstValue("Cache-Control").orElse("").contains("no-cache"),
                "embedded SWT Browser must revalidate design-system assets");
        String body = css.body();
        assertTrue(body.contains("EVO FAMILY — GLOBAL UI DESIGN SYSTEM"),
                "served file must be the canonical EVO Family stylesheet");
        assertEquals(CANONICAL_EVO_CSS_SHA256, sha256(body),
                "served evo.css must be the exact canonical EVO-Code stylesheet");
        assertTrue(body.contains(".app-header"));
        assertTrue(body.contains(".data-table"));
        assertTrue(body.contains("[data-density=\"compact\"]"));
        assertTrue(body.contains("--accent: #2f6bd8"));

        // The root fallback path must deliver the same canonical resource for callers
        // resolving relative URLs from /tryst.
        HttpResponse<String> rootCss = get("/evo-ui/css/evo.css");
        assertEquals(200, rootCss.statusCode());
        assertEquals(CANONICAL_EVO_CSS_SHA256, sha256(rootCss.body()));
    }

    @Test
    void productStylesheetDoesNotRedefineCanonicalTokensOrSharedComponents() throws Exception {
        startServer();

        HttpResponse<String> css = get("/tryst/css/app.css");
        assertEquals(200, css.statusCode());
        assertTrue(css.headers().firstValue("Content-Type").orElse("").startsWith("text/css"));
        String body = css.body();

        // TRYST-specific classes stay in the product layer.
        assertTrue(body.contains(".proj-row"), "projects navigator styles must be served");
        assertTrue(body.contains(".nav-toolbar"), "projects navigator toolbar styles must be served");
        assertTrue(body.contains(".wf-node"), "workflow designer styles must be served");
        assertTrue(body.contains(".tryst-inspector"), "context inspector layout styles must be served");
        assertTrue(body.contains(".tryst-splitter"), "resizable panel splitter styles must be served");
        assertTrue(body.contains(".studio-ai-input")
                        && body.contains(".studio-ai-feed")
                        && body.contains(".studio-bottom-panel"),
                "studio input/output panel styles must be served");
        assertTrue(body.contains(".tryst-splitter-row::before"),
                "resize sash must render a visible grip");

        // The canonical palette/theme tokens and shared components must not be redefined.
        assertFalse(body.contains("--bg:"), "product CSS must not redefine canonical --bg token");
        assertFalse(body.contains("--panel:"), "product CSS must not redefine canonical --panel token");
        assertFalse(body.contains("--text:"), "product CSS must not redefine canonical --text token");
        assertFalse(body.contains("--accent:"), "product CSS must not redefine canonical --accent token");
        assertFalse(body.contains("[data-theme=\"light\"]"), "product CSS must not maintain an independent theme");
        assertFalse(body.contains(".app-header {"), "product CSS must not redefine the shared app-header");
        for (String line : body.split("\\n")) {
            String trimmed = line.trim();
            assertFalse(trimmed.startsWith(".btn {"), "product CSS must not redefine shared buttons");
            assertFalse(trimmed.startsWith("table {"), "product CSS must not redefine shared tables");
            assertFalse(trimmed.startsWith(".badge {"), "product CSS must not redefine shared badges");
        }
    }

    @Test
    void workbenchScriptAndHelpPageUseSharedDesignSystem() throws Exception {
        startServer();

        HttpResponse<String> js = get("/tryst/js/tryst-workbench.js");
        assertEquals(200, js.statusCode());
        assertTrue(js.headers().firstValue("Content-Type").orElse("").contains("javascript"));
        String script = js.body();
        assertTrue(script.contains("cycleTrystDensity"));
        assertTrue(script.contains("toggleTrystSidebar"));
        assertTrue(script.contains("toggleTrystInspector"));
        assertTrue(script.contains("localStorage"));
        assertTrue(script.contains("MutationObserver"));
        assertTrue(script.contains("tryst:section-changed"));
        assertTrue(script.contains("layout.studioAiInput"),
                "studio AI input panel height must be persisted through the resize sash");

        HttpResponse<String> help = get("/tryst/help.html");
        assertEquals(200, help.statusCode());
        String helpHtml = help.body();
        int evoLink = helpHtml.indexOf("evo-ui/css/evo.css");
        int appLink = helpHtml.indexOf("css/app.css");
        assertTrue(evoLink > 0 && appLink > evoLink,
                "help page must load the canonical EVO stylesheet before the product stylesheet");
        assertTrue(helpHtml.contains("data-density=\"standard\""));
        assertTrue(helpHtml.contains("class=\"app-header"));
    }
}
