package eu.kalafatic.tryst.domain.ai;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Common AI provider communication abstraction separating transport and protocol
 * details from agent execution, planning, and task orchestration logic.
 */
public interface AIProvider {

    record ChatMessage(String role, String content) {
        public ChatMessage {
            Objects.requireNonNull(role, "role must not be null");
            Objects.requireNonNull(content, "content must not be null");
        }

        public static ChatMessage system(String content) {
            return new ChatMessage("system", content);
        }

        public static ChatMessage user(String content) {
            return new ChatMessage("user", content);
        }

        public static ChatMessage assistant(String content) {
            return new ChatMessage("assistant", content);
        }
    }

    record ProviderModelMetadata(
            String name,
            long sizeBytes,
            String modifiedAt,
            String format,
            String family,
            String parameterSize
    ) {}

    record InferenceRequest(
            String model,
            List<ChatMessage> messages,
            double temperature,
            int maxTokens,
            Map<String, Object> extraParameters
    ) {
        public InferenceRequest(String model, List<ChatMessage> messages) {
            this(model, messages, 0.7, 2048, Map.of());
        }
    }

    record InferenceResponse(
            String content,
            String finishReason,
            long durationMs,
            int promptEvalCount,
            int evalCount
    ) {}

    String getProviderId();

    default String getEndpoint() {
        return "http://localhost:11434";
    }

    /**
     * Applies a configuration update (endpoint, credentials, defaults). Compatible
     * evolution of the provider contract: adapters that support runtime reconfiguration
     * override this; all other implementations keep the no-op default.
     */
    default void updateConfiguration(Map<String, String> configuration) {
    }

    /**
     * Returns the current connection configuration with sensitive values masked.
     */
    default Map<String, String> getConnectionConfiguration() {
        return Map.of();
    }

    CompletableFuture<Boolean> checkConnection();

    CompletableFuture<List<ProviderModelMetadata>> listAvailableModels();

    CompletableFuture<InferenceResponse> generateResponse(InferenceRequest request);

    CompletableFuture<Void> streamResponse(InferenceRequest request, Consumer<String> chunkConsumer);

    /**
     * Loads (pre-warms) a model into the inference backend's memory.
     * Providers that support preloading override this; the default reports the
     * operation as unsupported.
     */
    default CompletableFuture<Boolean> loadModel(String model) {
        return CompletableFuture.completedFuture(false);
    }

    /**
     * Loading state of a model in the provider's inference backend.
     *
     * <p>Providers whose inference surface only serves explicitly loaded models (ENR)
     * report {@link ModelLoadingState#NOT_LOADED} for a model that exists but cannot be
     * served yet. Providers that load on demand (Ollama) report
     * {@link ModelLoadingState#NOT_SUPPORTED} or {@link ModelLoadingState#UNKNOWN}; a task
     * must never be blocked merely because such a provider does not pre-load models.</p>
     */
    default CompletableFuture<ModelLoadingState> modelLoadingState(String model) {
        return CompletableFuture.completedFuture(ModelLoadingState.UNKNOWN);
    }

    /** Loading state of a model in the provider's inference backend. */
    enum ModelLoadingState {
        /** The model is loaded and ready to serve inference. */
        LOADED,
        /** The model exists but is not loaded; inference would be rejected. */
        NOT_LOADED,
        /** The provider loads models on demand; pre-loading is not applicable. */
        NOT_SUPPORTED,
        /** The state could not be determined. */
        UNKNOWN
    }

    /**
     * Whether this provider requires and supports explicit model loading. Used by the
     * diagnostic framework to offer a "load model" resolution only where it is real.
     */
    default boolean supportsExplicitModelLoading() {
        return false;
    }

    /**
     * Resolves a configured/requested model identifier to the exact identifier this
     * provider serves.
     *
     * <p>Providers whose model namespace is qualified resolve a bare identifier to their
     * own canonical form using their discovered catalog (ENR serves {@code ollama:<model>},
     * {@code evo-native:<file>} and {@code llama-cpp:<file>}). The method must never invent
     * an identifier: when no catalog entry matches, the input is returned unchanged.</p>
     */
    default String resolveModelIdentifier(String model) {
        return model;
    }

    /**
     * Unloads a model from the inference backend's memory (releases resources).
     */
    default CompletableFuture<Boolean> unloadModel(String model) {
        return CompletableFuture.completedFuture(false);
    }

    /**
     * Permanently removes a model from the inference backend's local storage.
     */
    default CompletableFuture<Boolean> deleteModel(String model) {
        return CompletableFuture.completedFuture(false);
    }

    /**
     * Returns backend-specific model details (for example the Ollama
     * {@code /api/show} payload) or an empty optional when unsupported.
     */
    default CompletableFuture<Optional<String>> showModel(String model) {
        return CompletableFuture.completedFuture(Optional.empty());
    }
}
