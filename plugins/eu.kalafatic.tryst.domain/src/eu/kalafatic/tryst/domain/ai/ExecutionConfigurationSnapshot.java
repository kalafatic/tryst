package eu.kalafatic.tryst.domain.ai;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable, fully resolved execution configuration of one accepted TRYST task.
 *
 * <p>Unlike {@link ExecutionConfiguration} (the mutable, scope-based selection chain
 * GLOBAL → PROJECT → TASK), a snapshot is written once, before the task executes, and is
 * never recomputed. It therefore records everything that is required to reproduce the
 * exact execution environment of the task:</p>
 *
 * <ul>
 *   <li>harness id;</li>
 *   <li>provider id <b>and</b> provider type (OLLAMA / ENR / …);</li>
 *   <li>model id (the exact identifier, never normalized or substituted);</li>
 *   <li>the resolved provider endpoint at resolution time;</li>
 *   <li>agent profile and the relevant inference parameters / permissions / limits;</li>
 *   <li>provenance: the configuration source (GLOBAL/PROJECT/TASK) and the snapshot
 *       schema {@code configurationVersion}.</li>
 * </ul>
 *
 * <p>A global configuration change never alters an existing snapshot; only an explicit,
 * user-authorized re-resolution (a new snapshot) may do so.</p>
 */
public record ExecutionConfigurationSnapshot(
        String taskId,
        int configurationVersion,
        String harnessId,
        String providerId,
        String providerType,
        String modelId,
        String endpoint,
        String agentProfileId,
        Map<String, String> executionParameters,
        List<String> toolPermissions,
        Map<String, String> resourceLimits,
        Map<String, String> harnessSettings,
        String source,
        Instant resolvedAt
) {

    /** Current snapshot schema version. Increment when the persisted shape changes. */
    public static final int CURRENT_VERSION = 1;

    /** Source marker stored for a configuration that was materialised from a snapshot. */
    public static final String SOURCE_SNAPSHOT = "TASK_SNAPSHOT";

    public ExecutionConfigurationSnapshot {
        taskId = taskId == null ? "" : taskId;
        harnessId = harnessId == null ? "" : harnessId;
        providerId = providerId == null ? "" : providerId;
        providerType = providerType == null ? "" : providerType;
        modelId = modelId == null ? "" : modelId;
        endpoint = endpoint == null ? "" : endpoint;
        agentProfileId = agentProfileId == null ? "" : agentProfileId;
        executionParameters = executionParameters == null
                ? Map.of() : Map.copyOf(executionParameters);
        toolPermissions = toolPermissions == null ? List.of() : List.copyOf(toolPermissions);
        resourceLimits = resourceLimits == null ? Map.of() : Map.copyOf(resourceLimits);
        harnessSettings = harnessSettings == null ? Map.of() : Map.copyOf(harnessSettings);
        source = source == null || source.isBlank() ? ExecutionConfiguration.SOURCE_EXECUTION : source;
        resolvedAt = resolvedAt == null ? Instant.now() : resolvedAt;
        if (configurationVersion <= 0) {
            configurationVersion = CURRENT_VERSION;
        }
    }

    /**
     * Materialises a snapshot from the authoritative resolver result and the resolved
     * configuration it originated from. The provider type and endpoint are captured at
     * resolution time and never recomputed afterwards.
     */
    public static ExecutionConfigurationSnapshot of(String taskId,
            AiExecutionResolver.ResolvedExecution resolved,
            ExecutionConfiguration configuration,
            Instant resolvedAt) {
        Objects.requireNonNull(resolved, "resolved execution must not be null");
        ExecutionConfiguration source = configuration == null
                ? ExecutionConfiguration.empty(ExecutionConfiguration.SOURCE_EXECUTION)
                : configuration;
        return new ExecutionConfigurationSnapshot(
                taskId,
                CURRENT_VERSION,
                firstNonBlank(resolved.harnessId(), source.harnessId()),
                firstNonBlank(resolved.providerId(), source.providerId()),
                resolved.providerType(),
                firstNonBlank(resolved.modelId(), source.modelId()),
                resolved.endpoint(),
                firstNonBlank(resolved.agentProfileId(), source.agentProfileId()),
                source.executionParameters(),
                source.toolPermissions(),
                source.resourceLimits(),
                source.harnessSettings(),
                firstNonBlank(resolved.source(), source.source()),
                resolvedAt);
    }

    /** The snapshot expressed as a plain execution configuration (for compatibility). */
    public ExecutionConfiguration toConfiguration() {
        return toConfiguration(ExecutionConfiguration.SOURCE_EXECUTION);
    }

    public ExecutionConfiguration toConfiguration(String sourceOverride) {
        return new ExecutionConfiguration(harnessId, providerId, modelId, agentProfileId,
                executionParameters, toolPermissions, resourceLimits, harnessSettings,
                sourceOverride == null || sourceOverride.isBlank() ? source : sourceOverride);
    }

    /** Whether the snapshot carries a concrete model selection that can be executed. */
    public boolean hasModel() {
        return modelId != null && !modelId.isBlank();
    }

    private static String firstNonBlank(String preferred, String fallback) {
        return preferred != null && !preferred.isBlank() ? preferred : (fallback == null ? "" : fallback);
    }
}
