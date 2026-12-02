package eu.kalafatic.tryst.domain.diagnostics;

import eu.kalafatic.tryst.domain.ai.AIProvider;
import eu.kalafatic.tryst.domain.ai.AiExecutionResolver;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Everything the diagnostic rules may observe about a failed or degraded operation.
 *
 * <p>The request is produced by the caller that performed the operation (connectivity
 * test, model discovery, inference, task execution …). It contains only facts — never a
 * conclusion: rules decide what the facts mean and how confident that conclusion is.</p>
 */
public record DiagnosticRequest(
        String operation,
        DiagnosticCategory category,
        String component,
        String errorMessage,
        String technicalDetails,
        AiExecutionResolver.ResolvedExecution resolved,
        String providerId,
        String providerType,
        String endpoint,
        String modelId,
        boolean providerReachable,
        boolean catalogDiscovered,
        boolean modelAvailable,
        AIProvider.ModelLoadingState loadingState,
        boolean providerSupportsLoading,
        List<AvailableModel> availableModels,
        List<ProviderModelMatch> otherProviderMatches,
        Map<String, String> attributes
) {

    /** A model currently available from an external provider (cross-provider evidence). */
    public record ProviderModelMatch(String providerId, String providerType, String modelId) {
        public ProviderModelMatch {
            providerId = providerId == null ? "" : providerId;
            providerType = providerType == null ? "" : providerType;
            modelId = modelId == null ? "" : modelId;
        }
    }

    /** A model selectable from the resolved provider. */
    public record AvailableModel(String modelId, boolean loaded) {
        public AvailableModel {
            modelId = modelId == null ? "" : modelId;
        }
    }

    public DiagnosticRequest {
        operation = operation == null ? "" : operation;
        category = category == null ? DiagnosticCategory.UNKNOWN : category;
        component = component == null ? "" : component;
        errorMessage = errorMessage == null ? "" : errorMessage;
        technicalDetails = technicalDetails == null ? "" : technicalDetails;
        providerId = providerId == null ? "" : providerId;
        providerType = providerType == null ? "" : providerType;
        endpoint = endpoint == null ? "" : endpoint;
        modelId = modelId == null ? "" : modelId;
        loadingState = loadingState == null ? AIProvider.ModelLoadingState.UNKNOWN : loadingState;
        availableModels = availableModels == null ? List.of() : List.copyOf(availableModels);
        otherProviderMatches = otherProviderMatches == null
                ? List.of() : List.copyOf(otherProviderMatches);
        attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
    }

    public boolean hasResolvedModel() {
        return modelId != null && !modelId.isBlank();
    }

    public String attribute(String key) {
        return attributes.getOrDefault(key, "");
    }

    public static Builder builder(String operation, DiagnosticCategory category) {
        return new Builder(operation, category);
    }

    /** Fluent builder for request creation at the operation boundary. */
    public static final class Builder {
        private final String operation;
        private final DiagnosticCategory category;
        private String component = "";
        private String errorMessage = "";
        private String technicalDetails = "";
        private AiExecutionResolver.ResolvedExecution resolved;
        private String providerId = "";
        private String providerType = "";
        private String endpoint = "";
        private String modelId = "";
        private boolean providerReachable;
        private boolean catalogDiscovered;
        private boolean modelAvailable;
        private AIProvider.ModelLoadingState loadingState = AIProvider.ModelLoadingState.UNKNOWN;
        private boolean providerSupportsLoading;
        private List<AvailableModel> availableModels = List.of();
        private List<ProviderModelMatch> otherProviderMatches = List.of();
        private final Map<String, String> attributes = new LinkedHashMap<>();

        private Builder(String operation, DiagnosticCategory category) {
            this.operation = operation;
            this.category = category;
        }

        public Builder component(String value) {
            this.component = value;
            return this;
        }

        public Builder error(String message) {
            this.errorMessage = message;
            return this;
        }

        public Builder technicalDetails(String value) {
            this.technicalDetails = value;
            return this;
        }

        public Builder resolved(AiExecutionResolver.ResolvedExecution value) {
            this.resolved = value;
            if (value != null) {
                this.providerId = value.providerId();
                this.providerType = value.providerType();
                this.endpoint = value.endpoint();
                this.modelId = value.modelId();
            }
            return this;
        }

        public Builder provider(String id, String type, String endpoint) {
            this.providerId = id == null ? "" : id;
            this.providerType = type == null ? "" : type;
            this.endpoint = endpoint == null ? "" : endpoint;
            return this;
        }

        public Builder model(String value) {
            this.modelId = value == null ? "" : value;
            return this;
        }

        public Builder reachability(boolean providerReachable, boolean catalogDiscovered,
                boolean modelAvailable) {
            this.providerReachable = providerReachable;
            this.catalogDiscovered = catalogDiscovered;
            this.modelAvailable = modelAvailable;
            return this;
        }

        public Builder loading(AIProvider.ModelLoadingState state, boolean supportsLoading) {
            this.loadingState = state;
            this.providerSupportsLoading = supportsLoading;
            return this;
        }

        public Builder availableModels(List<AvailableModel> models) {
            this.availableModels = models == null ? List.of() : new ArrayList<>(models);
            return this;
        }

        public Builder otherProviderMatches(List<ProviderModelMatch> matches) {
            this.otherProviderMatches = matches == null ? List.of() : new ArrayList<>(matches);
            return this;
        }

        public Builder attribute(String key, String value) {
            if (key != null && !key.isBlank()) {
                attributes.put(key, value == null ? "" : value);
            }
            return this;
        }

        public DiagnosticRequest build() {
            return new DiagnosticRequest(operation, category, component, errorMessage,
                    technicalDetails, resolved, providerId, providerType, endpoint, modelId,
                    providerReachable, catalogDiscovered, modelAvailable, loadingState,
                    providerSupportsLoading, availableModels, otherProviderMatches, attributes);
        }
    }
}
