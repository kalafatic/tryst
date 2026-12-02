package eu.kalafatic.tryst.tests;

import eu.kalafatic.tryst.application.lifecycle.ApplicationLifecycleCoordinator;
import eu.kalafatic.tryst.core.lifecycle.ApplicationLifecycleStage;
import eu.kalafatic.tryst.domain.ai.AiModelRegistryService;
import eu.kalafatic.tryst.domain.ai.ExecutionConfiguration;
import eu.kalafatic.tryst.domain.env.ExecutionEnvironmentMonitor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Health API consistency: /api/health must report the actual resolved provider, model and
 * endpoint, provider-scoped model availability, and the same readiness state as the
 * authoritative ExecutionEnvironmentMonitor — never the previous provider-agnostic
 * "some provider has this model" check.
 *
 * <p>The probe model is deliberately synthetic: it exists only in the Ollama provider's
 * catalog, so the legacy provider-agnostic check would report it as available while the
 * provider-scoped check (and therefore the runtime) must not.</p>
 */
class AiHealthApiConsistencyTest {

    private static final String CROSS_PROVIDER_MODEL =
            "tryst-health-probe-not-registered-in-enr:latest";

    @Test
    void healthReportsResolvedProviderScopedModelAvailability(@TempDir Path tempDir)
            throws Exception {
        String originalHome = System.getProperty("user.home");
        ApplicationLifecycleCoordinator coordinator = null;
        try {
            System.setProperty("user.home", tempDir.toAbsolutePath().toString());
            coordinator = new ApplicationLifecycleCoordinator();
            coordinator.transitionTo(ApplicationLifecycleStage.PLATFORM_INITIALIZATION);
            coordinator.transitionTo(ApplicationLifecycleStage.CONFIGURATION_INITIALIZATION);
            coordinator.transitionTo(ApplicationLifecycleStage.CORE_SERVICE_INITIALIZATION);
            coordinator.transitionTo(ApplicationLifecycleStage.APPLICATION_READY);

            // Persist exactly the reported configuration state: ENR resolved, Ollama model.
            coordinator.getExecutionConfigurationService().saveGlobal(
                    new ExecutionConfiguration("dcode", "enr-default", CROSS_PROVIDER_MODEL, "",
                            Map.of(), List.of(), Map.of(), Map.of(),
                            ExecutionConfiguration.SOURCE_GLOBAL));
            // Simulate the Ollama catalog containing that model: a provider-agnostic check
            // would wrongly report the model as available.
            coordinator.getAiModelRegistryService().publishModel(
                    new AiModelRegistryService.PublishedModel(
                            "ollama-default:" + CROSS_PROVIDER_MODEL, "ollama-default",
                            CROSS_PROVIDER_MODEL, CROSS_PROVIDER_MODEL, 4096, true, true,
                            eu.kalafatic.tryst.domain.model.UserRole.USER, Instant.now()));

            coordinator.getAiProviderRegistry().discoverModels("enr-default")
                    .get(30, TimeUnit.SECONDS);
            coordinator.getAiProviderRegistry().ensureInitialized()
                    .get(30, TimeUnit.SECONDS);
            if (coordinator.getExecutionEnvironmentMonitor() != null) {
                coordinator.getExecutionEnvironmentMonitor().refreshNow();
            }

            int port = coordinator.getHttpService().getPort();
            String body = getHealth(port);
            assertNotNull(body);

            assertTrue(body.contains("\"providerId\": \"enr-default\""),
                    "health must report the resolved provider: " + body);
            assertTrue(body.contains("\"modelConfigured\": \"" + CROSS_PROVIDER_MODEL + "\""),
                    "health must report the resolved model: " + body);
            assertTrue(body.contains("\"endpoint\": \"http://localhost:28780\""),
                    "health must report the resolved provider endpoint: " + body);
            assertTrue(body.contains("\"modelAvailable\": false"),
                    "a model published only by another provider must never be reported as "
                            + "available from ENR: " + body);
            assertFalse(body.contains("\"health\": \"OK\""),
                    "a non-ready AI environment must degrade health: " + body);
            int providerModelCount = (int) coordinator.getAiModelRegistryService()
                    .getModelsForProvider("enr-default").stream()
                    .filter(AiModelRegistryService.PublishedModel::available)
                    .count();
            assertTrue(body.contains("\"availableModelCount\": " + providerModelCount),
                    "the resolved provider's own discovered model count must be reported ("
                            + providerModelCount + "): " + body);

            var monitor = coordinator.getExecutionEnvironmentMonitor();
            if (monitor != null && monitor.getSnapshot().aiEnvironment() != null) {
                String readiness = monitor.getSnapshot().aiEnvironment().readiness().name();
                assertTrue(body.contains("\"modelReadiness\": \"" + readiness + "\""),
                        "health must agree with the monitor readiness " + readiness + ": " + body);
                assertNotEquals(ExecutionEnvironmentMonitor.ModelReadiness.READY.name(), readiness,
                        "the resolved provider cannot serve the selected model");
            }
        } finally {
            if (coordinator != null) {
                try {
                    coordinator.transitionTo(ApplicationLifecycleStage.WORKBENCH_RUNNING);
                    coordinator.transitionTo(ApplicationLifecycleStage.APPLICATION_SHUTDOWN);
                    coordinator.transitionTo(ApplicationLifecycleStage.SERVICE_DISPOSAL);
                    coordinator.transitionTo(ApplicationLifecycleStage.APPLICATION_TERMINATED);
                } catch (Exception ignored) {
                    // best-effort shutdown
                }
            }
            if (originalHome != null) {
                System.setProperty("user.home", originalHome);
            } else {
                System.clearProperty("user.home");
            }
        }
    }

    private static String getHealth(int port) throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5)).build();
        Exception last = null;
        for (int attempt = 0; attempt < 50; attempt++) {
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create("http://127.0.0.1:" + port + "/api/health"))
                        .timeout(Duration.ofSeconds(10)).GET().build();
                HttpResponse<String> response = client.send(request,
                        HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200 || response.statusCode() == 503) {
                    return response.body();
                }
                last = new IllegalStateException("HTTP " + response.statusCode());
            } catch (Exception e) {
                last = e;
            }
            Thread.sleep(200);
        }
        fail("The health endpoint did not respond: "
                + (last == null ? "unknown" : last.getMessage()));
        return null;
    }
}
