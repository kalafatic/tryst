package eu.kalafatic.tryst.tests;

import eu.kalafatic.tryst.core.event.EventBus;
import eu.kalafatic.tryst.domain.ai.AiExecutionResolver;
import eu.kalafatic.tryst.domain.ai.AiInferenceService;
import eu.kalafatic.tryst.domain.ai.AiModelRegistryService;
import eu.kalafatic.tryst.domain.ai.DefaultAiProviderRegistry;
import eu.kalafatic.tryst.domain.ai.DefaultExecutionConfigurationService;
import eu.kalafatic.tryst.domain.ai.ExecutionConfiguration;
import eu.kalafatic.tryst.domain.ai.ExecutionConfigurationSnapshot;
import eu.kalafatic.tryst.domain.model.Task;
import eu.kalafatic.tryst.domain.model.TaskPriority;
import eu.kalafatic.tryst.domain.model.TaskStatus;
import eu.kalafatic.tryst.domain.service.TaskLifecycleManager;
import eu.kalafatic.tryst.domain.service.TaskOrchestrator;
import eu.kalafatic.tryst.domain.service.TaskQueue;
import eu.kalafatic.tryst.infrastructure.persistence.SchemaMigrationService;
import eu.kalafatic.tryst.infrastructure.persistence.SecretCodec;
import eu.kalafatic.tryst.infrastructure.persistence.SqliteDatabaseManager;
import eu.kalafatic.tryst.infrastructure.persistence.repository.SqliteAiProviderRepository;
import eu.kalafatic.tryst.infrastructure.persistence.repository.SqliteExecutionConfigurationRepository;
import eu.kalafatic.tryst.infrastructure.persistence.repository.SqliteProjectRepository;
import eu.kalafatic.tryst.infrastructure.persistence.repository.SqliteTaskRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Task-level execution-configuration snapshot verification:
 * <ul>
 *   <li>every accepted task retains an immutable snapshot (provider, type, model, endpoint,
 *       harness, parameters, version);</li>
 *   <li>a later global configuration change never alters an existing task;</li>
 *   <li>execution uses the snapshot, not the current global configuration;</li>
 *   <li>restart, retry and rework keep the original configuration;</li>
 *   <li>a missing provider/model is never snapshotted and fails with an actionable error.</li>
 * </ul>
 */
class TaskConfigurationSnapshotTest {

    private static final String MODEL_A = "model-a:latest";
    private static final String MODEL_B = "model-b:latest";
    private static final String PROVIDER = "ollama-default";
    private static final String ENDPOINT = "http://localhost:11434";

    /** Capturing inference service: records every model identifier actually requested. */
    static final class CapturingAi implements AiInferenceService {
        final List<String> requestedModels = new CopyOnWriteArrayList<>();

        @Override
        public CompletableFuture<Boolean> checkConnection() {
            return CompletableFuture.completedFuture(true);
        }

        @Override
        public CompletableFuture<List<ModelMetadata>> listModels() {
            return CompletableFuture.completedFuture(List.of());
        }

        @Override
        public CompletableFuture<InferenceResponse> generateResponse(InferenceRequest request) {
            requestedModels.add(request.model());
            return CompletableFuture.completedFuture(
                    new InferenceResponse(TestAiFakes.FAKE_FILE_DIRECTIVE, "stop", 5, 1, 1));
        }

        @Override
        public CompletableFuture<Void> streamResponse(InferenceRequest request,
                java.util.function.Consumer<String> chunkConsumer) {
            requestedModels.add(request.model());
            if (chunkConsumer != null) {
                chunkConsumer.accept(TestAiFakes.FAKE_FILE_DIRECTIVE);
            }
            return CompletableFuture.completedFuture(null);
        }
    }

    private SqliteDatabaseManager open(Path dir) {
        SqliteDatabaseManager db = new SqliteDatabaseManager(dir.resolve("snapshot.db"));
        db.initialize();
        new SchemaMigrationService(db).migrate();
        return db;
    }

    private DefaultExecutionConfigurationService configService(SqliteDatabaseManager db) {
        return new DefaultExecutionConfigurationService(
                new SqliteExecutionConfigurationRepository(db));
    }

    private DefaultAiProviderRegistry providerRegistry(SqliteDatabaseManager db, Path dir,
            AiModelRegistryService catalog) {
        return new DefaultAiProviderRegistry(
                new SqliteAiProviderRepository(db, new SecretCodec(dir)), catalog);
    }

    private void publish(AiModelRegistryService catalog, String model) {
        catalog.publishModel(new AiModelRegistryService.PublishedModel(
                PROVIDER + ":" + model, PROVIDER, model, model, 4096, true, true,
                eu.kalafatic.tryst.domain.model.UserRole.USER, Instant.now()));
    }

    private TaskOrchestrator orchestrator(SqliteDatabaseManager db, EventBus bus,
            DefaultExecutionConfigurationService config, DefaultAiProviderRegistry providers,
            AiModelRegistryService catalog, AiExecutionResolver resolver, AiInferenceService ai) {
        SqliteTaskRepository taskRepository = new SqliteTaskRepository(db);
        TaskLifecycleManager lifecycle = new TaskLifecycleManager(taskRepository, bus);
        TaskQueue queue = new TaskQueue(taskRepository, lifecycle);
        TaskOrchestrator orchestrator = new TaskOrchestrator(queue, taskRepository, lifecycle,
                null, new SqliteProjectRepository(db), null, null, ai, null, null, null, null,
                null, 1);
        orchestrator.setExecutionConfigurationService(config);
        orchestrator.setAiProviderRegistry(providers);
        orchestrator.setModelRegistry(catalog);
        orchestrator.setAiExecutionResolver(resolver);
        orchestrator.setEventBus(bus);
        return orchestrator;
    }

    private Task awaitTerminal(TaskOrchestrator orchestrator, String taskId, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Task current = orchestrator.getTask(taskId).orElse(null);
            if (current != null && (current.getStatus().isTerminal()
                    || current.getStatus() == TaskStatus.WAITING_FOR_REVIEW)) {
                return current;
            }
            Thread.sleep(50);
        }
        return orchestrator.getTask(taskId).orElse(null);
    }

    @Test
    void taskRetainsAnImmutableSnapshotAcrossGlobalChangesAndRestart(@TempDir Path dir)
            throws Exception {
        SqliteDatabaseManager db = open(dir);
        TaskOrchestrator orchestrator = null;
        try {
            AiModelRegistryService catalog = new AiModelRegistryService("");
            publish(catalog, MODEL_A);
            DefaultAiProviderRegistry providers = providerRegistry(db, dir, catalog);
            providers.registerProvider(PROVIDER, "Default Ollama Endpoint", "OLLAMA", ENDPOINT,
                    true, null);
            DefaultExecutionConfigurationService config = configService(db);
            config.saveGlobal(new ExecutionConfiguration("dcode", PROVIDER, MODEL_A, "agent-1",
                    Map.of("temperature", "0.2"), List.of("read:workspace"), Map.of(),
                    Map.of(), ExecutionConfiguration.SOURCE_GLOBAL));
            AiExecutionResolver resolver = new AiExecutionResolver(config, providers, catalog);

            CapturingAi ai = new CapturingAi();
            orchestrator = orchestrator(db, new EventBus(), config, providers, catalog,
                    resolver, ai);

            Task task = orchestrator.submitTask(null, null, "Snapshot Task", "Verify snapshot",
                    TaskPriority.NORMAL, "dev-user", null);
            assertNotNull(task);

            Optional<ExecutionConfigurationSnapshot> snapshot = config.getTaskSnapshot(task.getId());
            assertTrue(snapshot.isPresent(), "acceptance must persist an immutable snapshot");
            ExecutionConfigurationSnapshot captured = snapshot.get();
            assertEquals(PROVIDER, captured.providerId());
            assertEquals("OLLAMA", captured.providerType());
            assertEquals(MODEL_A, captured.modelId());
            assertEquals(ENDPOINT, captured.endpoint());
            assertEquals("dcode", captured.harnessId());
            assertEquals("agent-1", captured.agentProfileId());
            assertEquals("0.2", captured.executionParameters().get("temperature"));
            assertEquals(ExecutionConfigurationSnapshot.CURRENT_VERSION,
                    captured.configurationVersion());
            assertNotNull(captured.resolvedAt());

            // Global configuration changes after acceptance must not alter the task.
            publish(catalog, MODEL_B);
            config.saveGlobal(new ExecutionConfiguration("opencode", PROVIDER, MODEL_B, "",
                    Map.of(), List.of(), Map.of(), Map.of(),
                    ExecutionConfiguration.SOURCE_GLOBAL));
            providers.registerProvider(PROVIDER, "Renamed Endpoint", "OLLAMA",
                    "http://changed-endpoint:9999", true, null);

            AiExecutionResolver.ResolvedExecution effective =
                    resolver.resolveForTask(null, task.getId());
            assertEquals(MODEL_A, effective.modelId(),
                    "the task must keep the model captured at acceptance");
            assertEquals(ENDPOINT, effective.endpoint(),
                    "the task must keep the endpoint captured at acceptance");
            assertEquals("dcode", effective.harnessId(),
                    "the task must keep the harness captured at acceptance");
            assertEquals(AiExecutionResolver.SOURCE_TASK_SNAPSHOT, effective.source());

            // Execution uses exactly the snapshot model (the global now says MODEL_B).
            orchestrator.start();
            Task terminal = awaitTerminal(orchestrator, task.getId(), 15_000);
            assertNotNull(terminal);
            assertFalse(ai.requestedModels.isEmpty(), "the task must issue inference requests");
            assertEquals(List.of(MODEL_A), ai.requestedModels.stream().distinct().toList(),
                    "every inference request must use the snapshot model, never the new global one");

            // Simulated restart: a fresh resolver over the same database keeps the snapshot.
            orchestrator.shutdown();
            orchestrator = null;
            db.close();
            SqliteDatabaseManager reopened = open(dir);
            try {
                AiModelRegistryService restartedCatalog = new AiModelRegistryService("");
                DefaultAiProviderRegistry restartedProviders =
                        providerRegistry(reopened, dir, restartedCatalog);
                restartedProviders.registerProvider(PROVIDER, "Default Ollama Endpoint",
                        "OLLAMA", ENDPOINT, true, null);
                DefaultExecutionConfigurationService restartedConfig = configService(reopened);
                AiExecutionResolver restartedResolver = new AiExecutionResolver(
                        restartedConfig, restartedProviders, restartedCatalog);
                AiExecutionResolver.ResolvedExecution restored =
                        restartedResolver.resolveForTask(null, task.getId());
                assertEquals(MODEL_A, restored.modelId(),
                        "recovery after restart must restore the original task configuration");
                assertEquals(ENDPOINT, restored.endpoint());
                assertEquals(ExecutionConfigurationSnapshot.CURRENT_VERSION,
                        restartedConfig.getTaskSnapshot(task.getId()).orElseThrow()
                                .configurationVersion());

                // Rework/retry: the snapshot survives and still wins over the global model.
                restartedConfig.saveGlobal(new ExecutionConfiguration("", PROVIDER, MODEL_B, "",
                        Map.of(), List.of(), Map.of(), Map.of(),
                        ExecutionConfiguration.SOURCE_GLOBAL));
                assertEquals(MODEL_A, restartedResolver.resolveForTask(null, task.getId()).modelId(),
                        "rework and retry must reuse the original task configuration");
            } finally {
                reopened.close();
            }
        } finally {
            if (orchestrator != null) {
                orchestrator.shutdown();
            }
            if (db != null) {
                try {
                    db.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    @Test
    void onlyAnExplicitAuthorizedChangeRefreshesTheSnapshot(@TempDir Path dir) throws Exception {
        SqliteDatabaseManager db = open(dir);
        try {
            AiModelRegistryService catalog = new AiModelRegistryService("");
            publish(catalog, MODEL_A);
            publish(catalog, MODEL_B);
            DefaultAiProviderRegistry providers = providerRegistry(db, dir, catalog);
            providers.registerProvider(PROVIDER, "Default Ollama Endpoint", "OLLAMA", ENDPOINT,
                    true, null);
            DefaultExecutionConfigurationService config = configService(db);
            config.saveGlobal(new ExecutionConfiguration("dcode", PROVIDER, MODEL_A, "",
                    Map.of(), List.of(), Map.of(), Map.of(),
                    ExecutionConfiguration.SOURCE_GLOBAL));
            AiExecutionResolver resolver = new AiExecutionResolver(config, providers, catalog);
            TaskOrchestrator orchestrator = orchestrator(db, new EventBus(), config, providers,
                    catalog, resolver, new CapturingAi());
            try {
                Task task = orchestrator.submitTask(null, null, "Explicit change", "desc",
                        TaskPriority.NORMAL, "dev-user", null);
                assertEquals(MODEL_A,
                        config.getTaskSnapshot(task.getId()).orElseThrow().modelId());

                // A persisted per-task override alone does NOT alter an existing task.
                config.saveTaskOverride(task.getId(), new ExecutionConfiguration("", "",
                        MODEL_B, "", Map.of(), List.of(), Map.of(), Map.of(),
                        ExecutionConfiguration.SOURCE_TASK));
                assertEquals(MODEL_A, resolver.resolveForTask(null, task.getId()).modelId(),
                        "an override must not silently alter the accepted task");

                // Only the explicit, user-authorized refresh applies the change.
                AiExecutionResolver.ResolvedExecution refreshed =
                        resolver.refreshTaskSnapshot(null, task.getId());
                assertEquals(MODEL_B, refreshed.modelId());
                assertEquals(MODEL_B,
                        config.getTaskSnapshot(task.getId()).orElseThrow().modelId(),
                        "the authorized change must be persisted in the new snapshot");
                assertEquals(ExecutionConfiguration.SOURCE_TASK,
                        config.getTaskSnapshot(task.getId()).orElseThrow().source());
            } finally {
                orchestrator.shutdown();
            }
        } finally {
            db.close();
        }
    }

    @Test
    void missingProviderOrModelIsNeverSnapshotted(@TempDir Path dir) throws Exception {
        SqliteDatabaseManager db = open(dir);
        TaskOrchestrator orchestrator = null;
        try {
            AiModelRegistryService catalog = new AiModelRegistryService("");
            DefaultAiProviderRegistry providers = providerRegistry(db, dir, catalog);
            providers.registerProvider(PROVIDER, "Default Ollama Endpoint", "OLLAMA", ENDPOINT,
                    true, null);
            DefaultExecutionConfigurationService config = configService(db);
            // Deliberately no model configured.
            config.saveGlobal(new ExecutionConfiguration("", PROVIDER, "", "",
                    Map.of(), List.of(), Map.of(), Map.of(), ExecutionConfiguration.SOURCE_GLOBAL));
            AiExecutionResolver resolver = new AiExecutionResolver(config, providers, catalog);
            CapturingAi ai = new CapturingAi();
            orchestrator = orchestrator(db, new EventBus(), config, providers, catalog,
                    resolver, ai);

            Task task = orchestrator.submitTask(null, null, "No Model", "Must fail cleanly",
                    TaskPriority.NORMAL, "dev-user", null);
            assertNotNull(task);
            assertTrue(config.getTaskSnapshot(task.getId()).isEmpty(),
                    "an unusable environment must never be pinned to a task");

            orchestrator.start();
            Task terminal = awaitTerminal(orchestrator, task.getId(), 15_000);
            assertNotNull(terminal);
            assertEquals(TaskStatus.FAILED, terminal.getStatus());
            assertNotNull(terminal.getFailureReason());
            assertTrue(terminal.getFailureReason().toLowerCase().contains("no ai model"),
                    "the failure must be an actionable configuration diagnostic: "
                            + terminal.getFailureReason());
            assertTrue(ai.requestedModels.isEmpty(),
                    "no inference may be attempted without a resolved model");
        } finally {
            if (orchestrator != null) {
                orchestrator.shutdown();
            }
            db.close();
        }
    }
}
