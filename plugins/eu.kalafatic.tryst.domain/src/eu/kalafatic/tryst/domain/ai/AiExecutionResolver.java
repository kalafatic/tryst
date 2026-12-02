package eu.kalafatic.tryst.domain.ai;

import eu.kalafatic.tryst.core.log.TrystLog;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Single authoritative AI execution-configuration resolver.
 *
 * <p>Every inference operation (connectivity tests, task execution, AI-assisted code
 * changes, agent execution, background AI operations, workflow execution) must obtain
 * its harness/provider/endpoint/model through this resolver. No UI component or
 * inference implementation may independently invent a default model.</p>
 *
 * <p>Precedence (TEIP-family configuration contract):</p>
 * <ol>
 *   <li>Explicit user selection — the persisted execution-environment configuration
 *       ({@link ExecutionConfigurationService}, GLOBAL → PROJECT → TASK).</li>
 *   <li>Explicitly configured provider default ({@code AiProviderDescriptor.defaultModel}).</li>
 *   <li>No implicit fallback. When no model is selected, the resolver reports an empty
 *       model identifier with source {@code NONE}; callers must fail with a clear
 *       configuration error. {@code codellama}, {@code llama3.2} or any other hardcoded
 *       model are never substituted.</li>
 * </ol>
 */
public class AiExecutionResolver {

    /** Resolution provenance of the selected model. */
    public static final String SOURCE_NONE = "NONE";
    public static final String SOURCE_PROVIDER_DEFAULT = "PROVIDER_DEFAULT";
    /** Configuration materialised from the task's immutable execution snapshot. */
    public static final String SOURCE_TASK_SNAPSHOT = "TASK_SNAPSHOT";

    /**
     * The fully resolved AI execution configuration.
     *
     * @param harnessId            resolved harness (empty = built-in local agent)
     * @param providerId           resolved provider id (empty = no provider selected)
     * @param providerType         provider type (OLLAMA / ENR / …)
     * @param endpoint             provider endpoint (never contains secrets)
     * @param providerEnabled      whether the resolved provider is enabled
     * @param modelId              the exact model identifier to send to the provider
     * @param agentProfileId       resolved agent profile (empty = none)
     * @param executionParameters  resolved inference parameters
     * @param source               resolution provenance (GLOBAL/PROJECT/TASK/
     *                             PROVIDER_DEFAULT/NONE)
     * @param modelAvailable       whether the model is present in the provider's
     *                             discovered catalog (observability only — the
     *                             resolved identifier is still used verbatim)
     */
    public record ResolvedExecution(
            String harnessId,
            String providerId,
            String providerType,
            String endpoint,
            boolean providerEnabled,
            String modelId,
            String agentProfileId,
            Map<String, String> executionParameters,
            String source,
            boolean modelAvailable
    ) {
        public ResolvedExecution {
            harnessId = harnessId == null ? "" : harnessId;
            providerId = providerId == null ? "" : providerId;
            providerType = providerType == null ? "" : providerType;
            endpoint = endpoint == null ? "" : endpoint;
            modelId = modelId == null ? "" : modelId;
            agentProfileId = agentProfileId == null ? "" : agentProfileId;
            executionParameters = executionParameters == null
                    ? Map.of() : Map.copyOf(executionParameters);
            source = source == null || source.isBlank() ? SOURCE_NONE : source;
        }

        public boolean hasModel() {
            return !modelId.isBlank();
        }
    }

    private final ExecutionConfigurationService executionConfigurationService;
    private final AiProviderRegistry providerRegistry;
    private final AiModelRegistryService modelCatalog;

    public AiExecutionResolver(ExecutionConfigurationService executionConfigurationService,
                               AiProviderRegistry providerRegistry,
                               AiModelRegistryService modelCatalog) {
        this.executionConfigurationService = executionConfigurationService;
        this.providerRegistry = providerRegistry;
        this.modelCatalog = modelCatalog;
    }

    /**
     * Resolves the execution configuration for the given project/task scope. A null
     * project/task resolves the global defaults (used by connectivity tests and UI
     * surfaces).
     */
    public ResolvedExecution resolve(String projectId, String taskId) {
        ExecutionConfiguration configuration;
        try {
            configuration = executionConfigurationService != null
                    ? executionConfigurationService.resolve(projectId, taskId)
                    : ExecutionConfiguration.empty(ExecutionConfiguration.SOURCE_GLOBAL);
        } catch (Exception e) {
            TrystLog.warn(AiExecutionResolver.class,
                    "Execution configuration resolution failed: " + e.getMessage());
            configuration = ExecutionConfiguration.empty(ExecutionConfiguration.SOURCE_GLOBAL);
        }
        if (configuration == null) {
            configuration = ExecutionConfiguration.empty(ExecutionConfiguration.SOURCE_GLOBAL);
        }

        String providerId = configuration.providerId();
        if (providerId == null || providerId.isBlank()) {
            providerId = resolveDefaultProviderId();
        }

        AiProviderDescriptor descriptor = resolveProviderDescriptor(providerId);

        String modelId = configuration.modelId() == null ? "" : configuration.modelId().trim();
        String source = modelId.isBlank() ? SOURCE_NONE : configuration.source();
        if (modelId.isBlank() && descriptor != null && descriptor.defaultModel() != null
                && !descriptor.defaultModel().isBlank()) {
            modelId = descriptor.defaultModel().trim();
            source = SOURCE_PROVIDER_DEFAULT;
        }

        boolean modelAvailable = modelId.isBlank()
                || isModelKnownForProvider(providerId, modelId);

        return new ResolvedExecution(
                configuration.harnessId(),
                providerId,
                descriptor != null ? descriptor.type() : "",
                descriptor != null ? descriptor.endpoint() : "",
                descriptor == null || descriptor.enabled(),
                modelId,
                configuration.agentProfileId(),
                configuration.executionParameters(),
                source,
                modelAvailable
        );
    }

    /**
     * The immutable execution snapshot of the given task, when one has been materialised.
     */
    public java.util.Optional<ExecutionConfigurationSnapshot> taskSnapshot(String taskId) {
        if (taskId == null || taskId.isBlank() || executionConfigurationService == null) {
            return java.util.Optional.empty();
        }
        try {
            return executionConfigurationService.getTaskSnapshot(taskId);
        } catch (Exception e) {
            TrystLog.warn(AiExecutionResolver.class,
                    "Task snapshot resolution failed for " + taskId + ": " + e.getMessage());
            return java.util.Optional.empty();
        }
    }

    /**
     * Resolves the configuration a task <b>must</b> execute with: its immutable snapshot
     * when one exists, otherwise the GLOBAL → PROJECT → TASK resolution.
     *
     * <p>This is the authoritative entry point for execution, retry, recovery, rework and
     * continuation. Once a snapshot exists, later global/project configuration changes can
     * no longer alter the task's provider, endpoint or model.</p>
     */
    public ResolvedExecution resolveForTask(String projectId, String taskId) {
        java.util.Optional<ExecutionConfigurationSnapshot> snapshot = taskSnapshot(taskId);
        if (snapshot.isPresent()) {
            return fromSnapshot(snapshot.get());
        }
        return resolve(projectId, taskId);
    }

    /**
     * Materialises and persists the task's immutable configuration snapshot the first
     * time the task is accepted or claimed, and returns the effective resolution.
     *
     * <p>No snapshot is written when no model can be resolved: an unusable environment
     * must never be pinned to a task — the task fails with an actionable configuration
     * error instead, and a later explicit configuration enables a valid snapshot.</p>
     */
    public ResolvedExecution snapshotTaskConfiguration(String projectId, String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return resolve(projectId, null);
        }
        java.util.Optional<ExecutionConfigurationSnapshot> existing = taskSnapshot(taskId);
        if (existing.isPresent()) {
            return fromSnapshot(existing.get());
        }
        return materializeTaskSnapshot(projectId, taskId, resolve(projectId, taskId));
    }

    /**
     * Explicitly re-materialises the task snapshot from the current scope chain. This is
     * the ONLY way a persisted configuration change may alter an existing task's
     * environment: it must be triggered by an explicit, user-authorized action (for
     * example applying a per-task execution environment override).
     */
    public ResolvedExecution refreshTaskSnapshot(String projectId, String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return resolve(projectId, null);
        }
        return materializeTaskSnapshot(projectId, taskId, resolve(projectId, taskId));
    }

    private ResolvedExecution materializeTaskSnapshot(String projectId, String taskId,
            ResolvedExecution resolved) {
        if (resolved == null || !resolved.hasModel() || executionConfigurationService == null) {
            return resolved;
        }
        ExecutionConfiguration configuration;
        try {
            configuration = executionConfigurationService.resolve(projectId, taskId);
        } catch (Exception e) {
            configuration = ExecutionConfiguration.empty(ExecutionConfiguration.SOURCE_GLOBAL);
        }
        ExecutionConfigurationSnapshot snapshot = ExecutionConfigurationSnapshot.of(
                taskId, resolved, configuration, java.time.Instant.now());
        try {
            executionConfigurationService.saveTaskSnapshot(snapshot);
        } catch (Exception e) {
            TrystLog.error(AiExecutionResolver.class,
                    "Could not persist task configuration snapshot for " + taskId + ": "
                            + e.getMessage(), e);
            return resolved;
        }
        TrystLog.info(AiExecutionResolver.class,
                "Task configuration snapshot persisted: task=" + taskId
                        + " provider=" + snapshot.providerId()
                        + " type=" + snapshot.providerType()
                        + " endpoint=" + snapshot.endpoint()
                        + " model=" + snapshot.modelId()
                        + " version=" + snapshot.configurationVersion()
                        + " source=" + snapshot.source());
        return fromSnapshot(snapshot);
    }

    /**
     * Materialises a resolution from a persisted task snapshot. Provider enablement and
     * current catalog availability are live properties and are therefore re-evaluated;
     * the harness, provider, endpoint and model remain exactly the recorded ones.
     */
    private ResolvedExecution fromSnapshot(ExecutionConfigurationSnapshot snapshot) {
        AiProviderDescriptor descriptor = resolveProviderDescriptor(snapshot.providerId());
        boolean enabled = descriptor == null || descriptor.enabled();
        String providerType = !snapshot.providerType().isBlank()
                ? snapshot.providerType() : (descriptor != null ? descriptor.type() : "");
        String endpoint = !snapshot.endpoint().isBlank()
                ? snapshot.endpoint() : (descriptor != null ? descriptor.endpoint() : "");
        boolean available = snapshot.modelId().isBlank()
                || isModelKnownForProvider(snapshot.providerId(), snapshot.modelId());
        return new ResolvedExecution(
                snapshot.harnessId(),
                snapshot.providerId(),
                providerType,
                endpoint,
                enabled,
                snapshot.modelId(),
                snapshot.agentProfileId(),
                snapshot.executionParameters(),
                SOURCE_TASK_SNAPSHOT,
                available);
    }

    private String resolveDefaultProviderId() {        if (providerRegistry == null) {
            return "";
        }
        try {
            Optional<String> selected = providerRegistry.getDefaultProviderId();
            if (selected.isPresent()) {
                return selected.get();
            }
            // No explicitly selected default: fall back only to the unambiguous case
            // of exactly one enabled provider. Multiple enabled providers without an
            // explicit selection are treated as unconfigured (never a silent choice).
            List<AiProviderDescriptor> enabled = new java.util.ArrayList<>();
            for (AiProviderDescriptor descriptor : providerRegistry.listProviders()) {
                if (descriptor.enabled()) {
                    enabled.add(descriptor);
                }
            }
            return enabled.size() == 1 ? enabled.get(0).id() : "";
        } catch (Exception e) {
            TrystLog.warn(AiExecutionResolver.class,
                    "Default provider resolution failed: " + e.getMessage());
            return "";
        }
    }

    private AiProviderDescriptor resolveProviderDescriptor(String providerId) {
        if (providerRegistry == null || providerId == null || providerId.isBlank()) {
            return null;
        }
        try {
            return providerRegistry.findProvider(providerId).orElse(null);
        } catch (Exception e) {
            TrystLog.warn(AiExecutionResolver.class,
                    "Provider descriptor resolution failed for " + providerId + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * Whether the given model identifier is present in the discovered catalog of the
     * given provider. Exact identifier comparison, plus the provider's own identifier
     * resolution (ENR maps a bare model name to its engine-qualified catalog id) — no
     * normalization beyond what the provider itself declares.
     */
    public boolean isModelKnownForProvider(String providerId, String modelId) {
        if (modelId == null || modelId.isBlank() || modelCatalog == null) {
            return false;
        }
        List<AiModelRegistryService.PublishedModel> models;
        try {
            models = modelCatalog.getAllModels();
        } catch (Exception e) {
            return false;
        }
        if (matchesCatalog(models, providerId, modelId)) {
            return true;
        }
        String resolved = resolveModelIdForProvider(providerId, modelId);
        return !resolved.equals(modelId) && matchesCatalog(models, providerId, resolved);
    }

    /**
     * Resolves the identifier through the provider's own model namespace (for example
     * ENR's {@code ollama:<model>} / {@code evo-native:<file>} ids). Returns the input
     * unchanged when the provider has no adapter or declares no mapping.
     */
    public String resolveModelIdForProvider(String providerId, String modelId) {
        if (modelId == null || modelId.isBlank() || providerRegistry == null) {
            return modelId;
        }
        try {
            return providerRegistry.findAdapter(providerId)
                    .map(adapter -> adapter.resolveModelIdentifier(modelId))
                    .filter(resolved -> resolved != null && !resolved.isBlank())
                    .orElse(modelId);
        } catch (Exception e) {
            return modelId;
        }
    }

    private static boolean matchesCatalog(List<AiModelRegistryService.PublishedModel> models,
            String providerId, String modelId) {
        for (AiModelRegistryService.PublishedModel model : models) {
            if (Objects.equals(model.providerId(), providerId)
                    && model.modelIdentifier() != null
                    && model.modelIdentifier().equals(modelId)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the given provider's own catalog has been discovered at all (it lists at
     * least one model, available or not). When it has not, provider-scoped validation is
     * impossible and callers must not treat a selection as invalid.
     */
    public boolean hasDiscoveredCatalog(String providerId) {
        if (providerId == null || providerId.isBlank() || modelCatalog == null) {
            return false;
        }
        try {
            return !modelCatalog.getModelsForProvider(providerId).isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * The exact identifiers of the given provider's own published and currently
     * available models. This is the authoritative, provider-scoped model selection
     * space: a model of another provider is never part of it.
     */
    public List<String> availableModelsForProvider(String providerId) {
        if (providerId == null || providerId.isBlank() || modelCatalog == null) {
            return List.of();
        }
        List<AiModelRegistryService.PublishedModel> models;
        try {
            models = modelCatalog.getModelsForProvider(providerId);
        } catch (Exception e) {
            return List.of();
        }
        List<String> identifiers = new java.util.ArrayList<>();
        for (AiModelRegistryService.PublishedModel model : models) {
            String identifier = model.modelIdentifier();
            if (model.available() && model.published() && identifier != null
                    && !identifier.isBlank() && !identifiers.contains(identifier)) {
                identifiers.add(identifier);
            }
        }
        return List.copyOf(identifiers);
    }

    /**
     * Whether the identifier is one of the given provider's own currently available
     * models. Provider-scoped comparison that honours the provider's identifier namespace:
     * the same identifier discovered from a different provider does not qualify, while a
     * bare name served under a provider-qualified id (ENR {@code ollama:<model>}) does.
     */
    public boolean isModelAvailableForProvider(String providerId, String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return false;
        }
        List<String> available = availableModelsForProvider(providerId);
        if (available.contains(modelId)) {
            return true;
        }
        String resolved = resolveModelIdForProvider(providerId, modelId);
        return !resolved.equals(modelId) && available.contains(resolved);
    }
}
