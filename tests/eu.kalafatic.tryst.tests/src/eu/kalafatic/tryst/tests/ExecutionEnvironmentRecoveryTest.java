package eu.kalafatic.tryst.tests;

import eu.kalafatic.tryst.application.lifecycle.ApplicationLifecycleCoordinator;
import eu.kalafatic.tryst.core.lifecycle.ApplicationLifecycleStage;
import eu.kalafatic.tryst.domain.ai.AiModelRegistryService;
import eu.kalafatic.tryst.domain.ai.ExecutionConfiguration;
import eu.kalafatic.tryst.domain.model.Task;
import eu.kalafatic.tryst.domain.model.TaskPriority;
import eu.kalafatic.tryst.domain.model.TaskStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Execution-environment recovery settings: TRYST boots with the built-in local agent (no
 * external harness is forced), and the explicit "Use Built-in Local Agent" recovery clears
 * the persisted harness selection, the global harness override and the acceptance snapshots
 * of never-started blocked tasks.
 */
class ExecutionEnvironmentRecoveryTest {

    @Test
    void builtInLocalAgentIsTheDefaultAndRecoveryClearsTheHarness(@TempDir Path tempDir)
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

            assertTrue(coordinator.getConnectedApplicationRegistry()
                            .getSelectedApplicationId().isEmpty(),
                    "no external coding harness may be forced at startup");

            // An explicit external harness and a never-started blocked task pinned to it.
            coordinator.getAiModelRegistryService().publishModel(
                    new AiModelRegistryService.PublishedModel("ollama-default:recovery-model",
                            "ollama-default", "recovery-model", "recovery-model", 4096, true, true,
                            eu.kalafatic.tryst.domain.model.UserRole.USER, Instant.now()));
            coordinator.getExecutionConfigurationService().saveGlobal(
                    new ExecutionConfiguration("dcode", "ollama-default", "recovery-model", "",
                            Map.of(), List.of(), Map.of(), Map.of(),
                            ExecutionConfiguration.SOURCE_GLOBAL));
            coordinator.getConnectedApplicationRegistry().selectApplication("dcode");

            Task blocked = new Task("recovery-task", null, null, "Recovery", "blocked task",
                    TaskStatus.BLOCKED, TaskPriority.NORMAL, null, null, null, null, 0, null,
                    Instant.now(), null);
            coordinator.getTaskRepository().saveTask(blocked);
            coordinator.getAiExecutionResolver().snapshotTaskConfiguration(null, blocked.getId());
            assertEquals("dcode", coordinator.getExecutionConfigurationService()
                            .getTaskSnapshot(blocked.getId()).orElseThrow().harnessId(),
                    "the acceptance snapshot captured the configured harness");

            coordinator.useBuiltInLocalAgent();

            assertTrue(coordinator.getConnectedApplicationRegistry()
                            .getSelectedApplicationId().isEmpty(),
                    "the external harness selection must be cleared");
            assertEquals("", coordinator.getExecutionConfigurationService().getGlobal()
                            .orElseThrow().harnessId(),
                    "the global harness override must be cleared");
            var refreshed = coordinator.getExecutionConfigurationService()
                    .getTaskSnapshot(blocked.getId()).orElseThrow();
            assertEquals("", refreshed.harnessId(),
                    "a never-started blocked task may be re-pinned by the explicit recovery");
            assertEquals("recovery-model", refreshed.modelId(),
                    "the AI model selection is preserved by the recovery");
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
        }
    }
}
