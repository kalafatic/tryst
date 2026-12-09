package eu.kalafatic.tryst.domain.diagnostics;

import eu.kalafatic.tryst.core.log.TrystLog;
import eu.kalafatic.tryst.domain.ai.AIProvider;
import eu.kalafatic.tryst.domain.ai.AiExecutionResolver;
import eu.kalafatic.tryst.domain.ai.AiModelRegistryService;
import eu.kalafatic.tryst.domain.ai.AiProviderRegistry;
import eu.kalafatic.tryst.domain.ai.ExecutionConfiguration;
import eu.kalafatic.tryst.domain.ai.ExecutionConfigurationService;

import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Executor for AI provider/model resolution actions. It reuses the existing provider
 * registry, model catalog and unified execution-configuration service — it introduces no
 * parallel configuration mechanism.
 */
public class AiResolutionActionExecutor implements ResolutionActionExecutor {

    private static final long ACTION_TIMEOUT_SECONDS = 60;
    /** Starting a multi-gigabyte model can legitimately take several minutes. */
    private static final long MODEL_LOAD_TIMEOUT_SECONDS = 600;

    private final AiProviderRegistry providerRegistry;
    private final AiExecutionResolver resolver;
    private final AiModelRegistryService modelCatalog;
    private final ExecutionConfigurationService executionConfigurationService;

    public AiResolutionActionExecutor(AiProviderRegistry providerRegistry,
            AiExecutionResolver resolver,
            AiModelRegistryService modelCatalog,
            ExecutionConfigurationService executionConfigurationService) {
        this.providerRegistry = providerRegistry;
        this.resolver = resolver;
        this.modelCatalog = modelCatalog;
        this.executionConfigurationService = executionConfigurationService;
    }

    @Override
    public boolean supports(ResolutionActionType type) {
        return switch (type) {
            case SELECT_MODEL, SWITCH_PROVIDER, REFRESH_CATALOG, LOAD_MODEL,
                    VERIFY_ENDPOINT, RETRY_OPERATION, OPEN_CONFIGURATION -> true;
            default -> false;
        };
    }

    @Override
    public ResolutionResult execute(ResolutionAction action, ResolutionContext context) {
        if (action == null) {
            return ResolutionResult.failure("No resolution action was supplied.", "");
        }
        try {
            return switch (action.type()) {
                case SELECT_MODEL -> selectModel(action);
                case SWITCH_PROVIDER -> switchProvider(action);
                case REFRESH_CATALOG -> refreshCatalog(action, context);
                case LOAD_MODEL -> loadModel(action);
                case VERIFY_ENDPOINT -> verifyEndpoint(action, context);
                case RETRY_OPERATION -> ResolutionResult.manual(
                        "The operation will be re-run and verified.");
                case OPEN_CONFIGURATION -> ResolutionResult.manual(
                        "Review the AI Environment configuration and apply a valid provider/model.");
                default -> ResolutionResult.failure(
                        "The action type is not supported: " + action.type(), "");
            };
        } catch (Exception e) {
            TrystLog.error(AiResolutionActionExecutor.class,
                    "Resolution action " + action.id() + " failed: " + e.getMessage(), e);
            // Report the provider's own message without wrapping noise: the diagnostic
            // framework re-reads this text to produce the next proposal. The action is
            // executed asynchronously, so unwrap the ExecutionException envelope.
            Throwable cause = unwrap(e);
            String message = cause.getMessage() != null && !cause.getMessage().isBlank()
                    ? cause.getMessage() : cause.getClass().getSimpleName();
            return ResolutionResult.failure(message, cause.toString());
        }
    }

    /**
     * Persists an explicitly approved provider/model selection in the unified global
     * execution configuration. Only called after user confirmation.
     */
    private ResolutionResult applySelection(String providerId, String modelId, String message) {
        if (executionConfigurationService == null) {
            return ResolutionResult.failure(
                    "The execution-configuration service is unavailable; nothing was changed.", "");
        }
        if (providerId == null || providerId.isBlank()) {
            return ResolutionResult.failure("No provider was supplied for the selection.", "");
        }
        ExecutionConfiguration existing = executionConfigurationService.getGlobal()
                .orElseGet(() -> ExecutionConfiguration.empty(ExecutionConfiguration.SOURCE_GLOBAL));
        ExecutionConfiguration updated = new ExecutionConfiguration(
                existing.harnessId(), providerId,
                modelId == null ? "" : modelId.trim(), existing.agentProfileId(),
                existing.executionParameters(), existing.toolPermissions(),
                existing.resourceLimits(), existing.harnessSettings(),
                ExecutionConfiguration.SOURCE_GLOBAL);
        executionConfigurationService.saveGlobal(updated);
        if (modelCatalog != null) {
            modelCatalog.setDefaultModel(updated.modelId());
        }
        if (providerRegistry != null) {
            try {
                providerRegistry.updateDefaultModel(providerId, updated.modelId());
            } catch (Exception ignored) {
                // A provider-default mirror failure must not hide the applied configuration.
            }
        }
        return ResolutionResult.performedSuccess(message,
                "provider=" + providerId + " model=" + updated.modelId());
    }

    private ResolutionResult selectModel(ResolutionAction action) {
        String providerId = firstNonBlank(action.parameter("providerId"), resolvedProviderId());
        String modelId = action.parameter("modelId");
        return applySelection(providerId, modelId,
                "Selected model \"" + modelId + "\" from provider \"" + providerId + "\".");
    }

    private ResolutionResult switchProvider(ResolutionAction action) {
        String providerId = action.parameter("providerId");
        String modelId = action.parameter("modelId");
        return applySelection(providerId, modelId,
                "Switched the execution environment to provider \"" + providerId
                        + "\" with model \"" + modelId + "\".");
    }

    private ResolutionResult refreshCatalog(ResolutionAction action, ResolutionContext context) throws Exception {
        String providerId = firstNonBlank(action.parameter("providerId"), context.providerId(),
                resolvedProviderId());
        if (providerRegistry == null || providerId.isBlank()) {
            return ResolutionResult.failure(
                    "No provider is available for model discovery.", "");
        }
        providerRegistry.discoverModels(providerId).get(ACTION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        int count = modelCatalog == null ? 0
                : modelCatalog.getModelsForProvider(providerId).size();
        return ResolutionResult.performedSuccess(
                "Model discovery completed for provider \"" + providerId + "\".",
                "discoveredModels=" + count);
    }

    private ResolutionResult loadModel(ResolutionAction action) throws Exception {
        String providerId = firstNonBlank(action.parameter("providerId"), resolvedProviderId());
        String modelId = action.parameter("modelId");
        if (providerRegistry == null) {
            return ResolutionResult.failure("The AI provider registry is unavailable.", "");
        }
        Optional<AIProvider> adapter = providerRegistry.findAdapter(providerId);
        if (adapter.isEmpty()) {
            return ResolutionResult.failure(
                    "No adapter is registered for provider \"" + providerId + "\".", "");
        }
        Boolean loaded = adapter.get().loadModel(modelId)
                .get(MODEL_LOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        if (!Boolean.TRUE.equals(loaded)) {
            return ResolutionResult.failure(
                    "Provider \"" + providerId + "\" did not confirm loading model \""
                            + modelId + "\".", "");
        }
        // The loadable model set changed: refresh the shared catalog before verification.
        try {
            providerRegistry.discoverModels(providerId).get(ACTION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (Exception e) {
            TrystLog.warn(AiResolutionActionExecutor.class,
                    "Catalog refresh after load failed: " + e.getMessage());
        }
        return ResolutionResult.performedSuccess(
                "Model \"" + modelId + "\" loaded by provider \"" + providerId + "\".",
                "provider=" + providerId + " model=" + modelId);
    }

    private ResolutionResult verifyEndpoint(ResolutionAction action, ResolutionContext context) {
        String providerId = firstNonBlank(action.parameter("providerId"), context.providerId(),
                resolvedProviderId());
        if (providerRegistry == null || providerId.isBlank()) {
            return ResolutionResult.failure("No provider endpoint is configured.", "");
        }
        AiProviderRegistry.ConnectionStatus status = providerRegistry.testConnection(providerId);
        return status != null && status.success()
                ? ResolutionResult.performedSuccess(
                        "Provider \"" + providerId + "\" is reachable: " + status.message(),
                        "provider=" + providerId)
                : ResolutionResult.failure(
                        "Provider \"" + providerId + "\" is still unreachable"
                                + (status == null ? "." : ": " + status.message()), "");
    }

    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while ((current instanceof java.util.concurrent.ExecutionException
                || current instanceof java.util.concurrent.CompletionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private String resolvedProviderId() {
        try {
            return resolver == null ? "" : resolver.resolve(null, null).providerId();
        } catch (Exception e) {
            return "";
        }
    }

    private static String firstNonBlank(String... values) {
        if (values == null) {
            return "";
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }
}
