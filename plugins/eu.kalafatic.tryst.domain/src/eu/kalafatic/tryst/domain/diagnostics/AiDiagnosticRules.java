package eu.kalafatic.tryst.domain.diagnostics;

import eu.kalafatic.tryst.domain.ai.AIProvider;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Deterministic diagnostic rules for AI provider/model/inference failures.
 *
 * <p>These rules are the first implemented use case of the unified diagnostic framework
 * (AI Connectivity Test) but they are UI-independent and reusable by the execution
 * environment monitor, task execution, recovery and the HTTP API.</p>
 */
public final class AiDiagnosticRules {

    private AiDiagnosticRules() {
    }

    /** All AI rules, ready to be registered in a {@link DiagnosticEngine}. */
    public static List<DiagnosticRule> all() {
        return List.of(
                new ProviderNotConfiguredRule(),
                new ProviderUnavailableRule(),
                new ProviderTimeoutRule(),
                new CatalogNotDiscoveredRule(),
                new CrossProviderModelRule(),
                new ModelNotAvailableRule(),
                new ModelLoadUnsupportedRule(),
                new ModelNotLoadedRule(),
                new InferenceRejectedRule());
    }

    // ------------------------------------------------------------------
    // Rules
    // ------------------------------------------------------------------

    /** No inference provider could be resolved at all. */
    static final class ProviderNotConfiguredRule implements DiagnosticRule {

        @Override
        public String id() {
            return "AI_PROVIDER_NOT_CONFIGURED";
        }

        @Override
        public int priority() {
            return 110;
        }

        @Override
        public boolean applies(DiagnosticRequest request) {
            return isAiCategory(request) && request.providerId().isBlank();
        }

        @Override
        public Diagnostic diagnose(DiagnosticRequest request) {
            List<DiagnosticEvidence> evidence = List.of(
                    DiagnosticEvidence.of("Resolved provider", "(none)", "AiExecutionResolver"),
                    DiagnosticEvidence.of("Selected model", display(request.modelId()),
                            "execution configuration"),
                    DiagnosticEvidence.of("Operation", request.operation(), "request"));
            List<ResolutionAction> actions = List.of(
                    action("open-configuration", ResolutionActionType.OPEN_CONFIGURATION,
                            "Open the AI Environment configuration",
                            "Select an inference provider and a model that belongs to it.",
                            "A provider/model pair is configured and can be tested.",
                            ResolutionRisk.LOW, false),
                    action("retry", ResolutionActionType.RETRY_OPERATION,
                            "Retry the connectivity test",
                            "Repeat the operation after the configuration was corrected.",
                            "The connectivity test runs against the configured provider.",
                            ResolutionRisk.LOW, false));
            return new Diagnostic("AI_PROVIDER_NOT_CONFIGURED", null,
                    DiagnosticCategory.AI_PROVIDER, DiagnosticSeverity.ERROR,
                    "No inference provider is configured",
                    "TRYST could not determine which inference provider should serve this "
                            + "operation. No provider is selected explicitly, and there is no "
                            + "unambiguous single enabled provider.",
                    request.technicalDetails(),
                    "AI Environment",
                    "Resolved provider: (none); model: " + display(request.modelId()),
                    "Exactly one enabled provider (or an explicit provider selection)",
                    "No inference provider is resolved for execution",
                    RootCauseConfidence.CONFIRMED,
                    evidence, "open-configuration", actions, false, Instant.now());
        }
    }

    /** The resolved provider exists but cannot be reached. */
    static final class ProviderUnavailableRule implements DiagnosticRule {

        @Override
        public String id() {
            return "AI_PROVIDER_UNAVAILABLE";
        }

        @Override
        public int priority() {
            return 100;
        }

        @Override
        public boolean applies(DiagnosticRequest request) {
            return isAiCategory(request) && !request.providerId().isBlank()
                    && !request.providerReachable();
        }

        @Override
        public Diagnostic diagnose(DiagnosticRequest request) {
            boolean refused = request.errorMessage().toLowerCase(Locale.ROOT)
                    .contains("refused")
                    || request.errorMessage().toLowerCase(Locale.ROOT).contains("connect");
            List<DiagnosticEvidence> evidence = new ArrayList<>();
            evidence.add(DiagnosticEvidence.of("Provider", request.providerId()
                    + (request.providerType().isBlank() ? "" : " (" + request.providerType() + ")"),
                    "AiExecutionResolver"));
            evidence.add(DiagnosticEvidence.of("Endpoint", display(request.endpoint()),
                    "provider descriptor"));
            evidence.add(DiagnosticEvidence.of("Provider reachable", "no", "provider connection test"));
            if (!request.errorMessage().isBlank()) {
                evidence.add(DiagnosticEvidence.of("Reported error", request.errorMessage(), "operation"));
            }
            List<ResolutionAction> actions = List.of(
                    action("verify-endpoint", ResolutionActionType.VERIFY_ENDPOINT,
                            "Verify the provider endpoint",
                            "Probe the configured endpoint again without changing any configuration.",
                            "Confirms whether the provider is reachable now.",
                            ResolutionRisk.LOW, false),
                    action("refresh-catalog", ResolutionActionType.REFRESH_CATALOG,
                            "Retry provider model discovery",
                            "Ask the provider for its models again; a successful discovery also "
                                    + "verifies connectivity.",
                            "The provider health and model catalog are refreshed.",
                            ResolutionRisk.LOW, false),
                    action("open-configuration", ResolutionActionType.OPEN_CONFIGURATION,
                            "Review the provider configuration",
                            "Check the provider endpoint and enablement in the AI Environment.",
                            "The endpoint of the resolved provider can be corrected.",
                            ResolutionRisk.LOW, false),
                    action("retry", ResolutionActionType.RETRY_OPERATION,
                            "Retry the operation",
                            "Repeat the operation after the provider was restored.",
                            "The operation is attempted again.",
                            ResolutionRisk.LOW, false));
            return new Diagnostic("AI_PROVIDER_UNAVAILABLE", null,
                    DiagnosticCategory.AI_PROVIDER, DiagnosticSeverity.ERROR,
                    "The inference provider is unreachable",
                    "The inference provider \"" + request.providerId() + "\" at "
                            + display(request.endpoint()) + " could not be reached. Inference "
                            + "cannot be performed until the provider responds.",
                    request.technicalDetails(),
                    "Inference Provider",
                    "provider=" + request.providerId() + " endpoint=" + display(request.endpoint())
                            + " reachable=no",
                    "provider reachable=yes at " + display(request.endpoint()),
                    refused
                            ? "The provider endpoint refused or failed the connection"
                            : "The resolved provider did not respond to the connection test",
                    refused ? RootCauseConfidence.CONFIRMED : RootCauseConfidence.PROBABLE,
                    evidence, "verify-endpoint", actions, false, Instant.now());
        }
    }

    /**
     * The provider accepted the connection but did not answer the inference request within
     * the configured timeout. This is ambiguous: the provider may still be loading a large
     * model, may be busy, or the endpoint may be unresponsive.
     */
    static final class ProviderTimeoutRule implements DiagnosticRule {

        @Override
        public String id() {
            return "AI_PROVIDER_TIMEOUT";
        }

        @Override
        public int priority() {
            return 82;
        }

        @Override
        public boolean applies(DiagnosticRequest request) {
            if (!isAiCategory(request)) {
                return false;
            }
            String error = request.errorMessage().toLowerCase(Locale.ROOT);
            return error.contains("timed out") || error.contains("timeout")
                    || error.contains("time out");
        }

        @Override
        public Diagnostic diagnose(DiagnosticRequest request) {
            List<ResolutionAction> actions = new ArrayList<>();
            String recommended = "";
            for (DiagnosticRequest.ProviderModelMatch match : request.otherProviderMatches()) {
                String id = "switch-provider:" + match.providerId() + ":" + match.modelId();
                actions.add(new ResolutionAction(id, ResolutionActionType.SWITCH_PROVIDER,
                        "Switch to " + match.providerId()
                                + (match.providerType().isBlank() ? "" : " (" + match.providerType() + ")"),
                        "Use provider \"" + match.providerId() + "\" with model \""
                                + match.modelId() + "\", which serves the same model.",
                        "The execution environment resolves to a provider that serves the model.",
                        ResolutionRisk.HIGH, "", true,
                        java.util.Map.of("providerId", match.providerId(),
                                "modelId", match.modelId())));
                if (recommended.isBlank()) {
                    recommended = id;
                }
            }
            String verify = "verify-endpoint";
            actions.add(action(verify, ResolutionActionType.VERIFY_ENDPOINT,
                    "Verify the provider endpoint",
                    "Probe the provider endpoint without changing any configuration.",
                    "Confirms whether the provider responds at all.",
                    ResolutionRisk.LOW, false));
            actions.add(action("retry", ResolutionActionType.RETRY_OPERATION,
                    "Retry the operation",
                    "A large model may still be loading; retry after the provider settles.",
                    "The operation is attempted again and re-verified.",
                    ResolutionRisk.LOW, false));
            actions.add(action("refresh-catalog", ResolutionActionType.REFRESH_CATALOG,
                    "Refresh the provider's model catalog",
                    "Re-discover the provider's models to detect configuration drift.",
                    "The model catalog reflects the provider's current state.",
                    ResolutionRisk.LOW, false));
            if (recommended.isBlank()) {
                recommended = verify;
            }

            List<DiagnosticEvidence> evidence = new ArrayList<>();
            evidence.add(DiagnosticEvidence.of("Resolved provider", request.providerId()
                    + (request.providerType().isBlank() ? "" : " (" + request.providerType() + ")"),
                    "AiExecutionResolver"));
            evidence.add(DiagnosticEvidence.of("Endpoint", display(request.endpoint()),
                    "provider descriptor"));
            evidence.add(DiagnosticEvidence.of("Selected model", display(request.modelId()),
                    "execution configuration"));
            evidence.add(DiagnosticEvidence.of("Reported error", request.errorMessage(),
                    "inference request"));
            String alternate = request.otherProviderMatches().isEmpty() ? ""
                    : " The same model is served by "
                            + request.otherProviderMatches().stream()
                                    .map(DiagnosticRequest.ProviderModelMatch::providerId)
                                    .distinct().reduce((a, b) -> a + ", " + b).orElse("")
                            + ".";
            return new Diagnostic("AI_PROVIDER_TIMEOUT", null,
                    DiagnosticCategory.AI_INFERENCE, DiagnosticSeverity.ERROR,
                    "The inference provider did not respond in time",
                    "The provider \"" + request.providerId() + "\" accepted the connection but "
                            + "did not answer the inference request within the configured timeout. "
                            + "This is not proof that the model is unavailable: a large model may "
                            + "still be loading, the runtime may be busy, or the endpoint may be "
                            + "unresponsive." + alternate,
                    request.technicalDetails(),
                    "AI Inference",
                    "error=" + request.errorMessage(),
                    "The provider answers the inference request within the timeout",
                    "A timeout occurred while waiting for the provider response",
                    RootCauseConfidence.PROBABLE,
                    evidence, recommended, actions, !recommended.startsWith("switch-provider:"),
                    Instant.now());
        }
    }

    /** The provider is reachable but its model catalog has not been discovered. */
    static final class CatalogNotDiscoveredRule implements DiagnosticRule {

        @Override
        public String id() {
            return "AI_CATALOG_NOT_DISCOVERED";
        }

        @Override
        public int priority() {
            return 90;
        }

        @Override
        public boolean applies(DiagnosticRequest request) {
            return isAiCategory(request) && !request.providerId().isBlank()
                    && request.providerReachable() && !request.catalogDiscovered()
                    && request.hasResolvedModel();
        }

        @Override
        public Diagnostic diagnose(DiagnosticRequest request) {
            List<DiagnosticEvidence> evidence = List.of(
                    DiagnosticEvidence.of("Provider", request.providerId(), "AiExecutionResolver"),
                    DiagnosticEvidence.of("Provider reachable", "yes", "provider connection test"),
                    DiagnosticEvidence.of("Model catalog", "empty / not discovered", "model catalog"),
                    DiagnosticEvidence.of("Selected model", request.modelId(), "execution configuration"));
            List<ResolutionAction> actions = List.of(
                    action("refresh-catalog", ResolutionActionType.REFRESH_CATALOG,
                            "Discover the provider's models",
                            "Ask \"" + request.providerId() + "\" for its model list and publish it "
                                    + "in the shared catalog.",
                            "The selected model can be verified against the provider's catalog.",
                            ResolutionRisk.LOW, false),
                    action("retry", ResolutionActionType.RETRY_OPERATION,
                            "Retry the operation",
                            "Repeat the operation after discovery completed.",
                            "The operation is verified against the discovered catalog.",
                            ResolutionRisk.LOW, false));
            return new Diagnostic("AI_CATALOG_NOT_DISCOVERED", null,
                    DiagnosticCategory.AI_MODEL, DiagnosticSeverity.WARNING,
                    "The provider model catalog has not been discovered",
                    "The provider \"" + request.providerId() + "\" is reachable, but TRYST has "
                            + "not discovered its models yet, so the selected model cannot be "
                            + "verified. This is a catalog refresh problem, not a provider outage.",
                    request.technicalDetails(),
                    "Model Catalog",
                    "provider=" + request.providerId() + " reachable=yes catalogDiscovered=no",
                    "catalogDiscovered=yes and the selected model verifiable",
                    "The provider's model list has not been discovered yet",
                    RootCauseConfidence.CONFIRMED,
                    evidence, "refresh-catalog", actions, false, Instant.now());
        }
    }

    /**
     * The selected model is not available from the resolved provider but is available from
     * another registered provider — the reported ENR/Ollama configuration mismatch.
     */
    static final class CrossProviderModelRule implements DiagnosticRule {

        @Override
        public String id() {
            return "AI_MODEL_BELONGS_TO_ANOTHER_PROVIDER";
        }

        @Override
        public int priority() {
            return 85;
        }

        @Override
        public boolean applies(DiagnosticRequest request) {
            return isAiCategory(request) && request.providerReachable()
                    && request.catalogDiscovered() && !request.modelAvailable()
                    && !request.otherProviderMatches().isEmpty()
                    && !request.modelId().isBlank();
        }

        @Override
        public Diagnostic diagnose(DiagnosticRequest request) {
            List<DiagnosticRequest.ProviderModelMatch> matches = request.otherProviderMatches();
            String otherProviders = matches.stream()
                    .map(m -> m.providerId() + (m.providerType().isBlank() ? "" : " (" + m.providerType() + ")"))
                    .distinct()
                    .reduce((a, b) -> a + ", " + b)
                    .orElse("");
            List<DiagnosticEvidence> evidence = new ArrayList<>();
            evidence.add(DiagnosticEvidence.of("Resolved provider", request.providerId()
                    + (request.providerType().isBlank() ? "" : " (" + request.providerType() + ")"),
                    "AiExecutionResolver"));
            evidence.add(DiagnosticEvidence.of("Endpoint", display(request.endpoint()),
                    "provider descriptor"));
            evidence.add(DiagnosticEvidence.of("Provider reachable", "yes", "provider connection test"));
            evidence.add(DiagnosticEvidence.of("Selected model", request.modelId(),
                    "execution configuration"));
            evidence.add(DiagnosticEvidence.of("Model available from " + request.providerId(),
                    "no", "provider model catalog"));
            evidence.add(DiagnosticEvidence.of("Model discovered from", otherProviders,
                    "other provider catalogs"));
            evidence.add(DiagnosticEvidence.of("Models available from " + request.providerId(),
                    describeModels(request.availableModels()), "provider model catalog"));
            if (!request.errorMessage().isBlank()) {
                evidence.add(DiagnosticEvidence.of("Provider response", request.errorMessage(),
                        "inference request"));
            }

            List<ResolutionAction> actions = new ArrayList<>();
            String recommended = "";
            int index = 0;
            for (DiagnosticRequest.AvailableModel available : suggestedModels(request)) {
                if (index++ >= 5) {
                    break;
                }
                String id = "select-model:" + available.modelId();
                actions.add(new ResolutionAction(id, ResolutionActionType.SELECT_MODEL,
                        "Use \"" + available.modelId() + "\" from " + request.providerId(),
                        "Select an available model of the resolved provider; the requested model "
                                + "is not served by it.",
                        "The execution environment uses a model that the provider can serve.",
                        ResolutionRisk.MEDIUM, "", true,
                        java.util.Map.of("providerId", request.providerId(),
                                "modelId", available.modelId())));
                if (recommended.isBlank()) {
                    recommended = id;
                }
            }
            for (DiagnosticRequest.ProviderModelMatch match : matches) {
                String id = "switch-provider:" + match.providerId() + ":" + match.modelId();
                actions.add(new ResolutionAction(id, ResolutionActionType.SWITCH_PROVIDER,
                        "Switch to " + match.providerId()
                                + (match.providerType().isBlank() ? "" : " (" + match.providerType() + ")"),
                        "Use provider \"" + match.providerId() + "\" with the requested model \""
                                + match.modelId() + "\", which it discovered.",
                        "The execution environment resolves to a provider that serves the model.",
                        ResolutionRisk.HIGH, "", true,
                        java.util.Map.of("providerId", match.providerId(),
                                "modelId", match.modelId())));
            }
            if (request.providerSupportsLoading()) {
                actions.add(new ResolutionAction("load-model:" + request.modelId(),
                        ResolutionActionType.LOAD_MODEL,
                        "Load the model into " + request.providerId(),
                        "Ask the provider to load the requested model. This is only possible when "
                                + "the provider already has the model available for loading.",
                        "The model becomes loadable/served by the provider.",
                        ResolutionRisk.MEDIUM, "", false,
                        java.util.Map.of("providerId", request.providerId(),
                                "modelId", request.modelId())));
            }
            actions.add(action("refresh-catalog", ResolutionActionType.REFRESH_CATALOG,
                    "Refresh the model catalog",
                    "Re-discover the provider's models in case the catalog is stale.",
                    "The provider's current model list is published.",
                    ResolutionRisk.LOW, false));
            if (recommended.isBlank()) {
                recommended = "refresh-catalog";
            }

            return new Diagnostic("AI_MODEL_BELONGS_TO_ANOTHER_PROVIDER", null,
                    DiagnosticCategory.AI_MODEL, DiagnosticSeverity.ERROR,
                    "The selected model is not available from this provider",
                    "The " + request.providerId() + " service is reachable, but the selected "
                            + "model \"" + request.modelId() + "\" is not available from this "
                            + "provider. The model was discovered from " + otherProviders
                            + ", not from " + request.providerId() + ".",
                    request.technicalDetails(),
                    "AI Model / Provider",
                    "provider=" + request.providerId()
                            + " reachable=yes catalogDiscovered=yes"
                            + " modelAvailableFromProvider=no"
                            + " modelDiscoveredFrom=" + otherProviders,
                    "The selected model is available from the resolved provider",
                    "Provider/model mismatch: model \"" + request.modelId()
                            + "\" belongs to " + otherProviders
                            + " while the resolved provider is " + request.providerId(),
                    RootCauseConfidence.CONFIRMED,
                    evidence, recommended, actions, true, Instant.now());
        }
    }

    /** The selected model is not available from the resolved provider (no other source). */
    static final class ModelNotAvailableRule implements DiagnosticRule {

        @Override
        public String id() {
            return "AI_MODEL_NOT_AVAILABLE";
        }

        @Override
        public int priority() {
            return 80;
        }

        @Override
        public boolean applies(DiagnosticRequest request) {
            return isAiCategory(request) && request.providerReachable()
                    && request.catalogDiscovered() && !request.modelAvailable()
                    && !request.modelId().isBlank();
        }

        @Override
        public Diagnostic diagnose(DiagnosticRequest request) {
            List<DiagnosticEvidence> evidence = List.of(
                    DiagnosticEvidence.of("Resolved provider", request.providerId(),
                            "AiExecutionResolver"),
                    DiagnosticEvidence.of("Selected model", request.modelId(),
                            "execution configuration"),
                    DiagnosticEvidence.of("Model available from " + request.providerId(),
                            "no", "provider model catalog"),
                    DiagnosticEvidence.of("Models available", describeModels(request.availableModels()),
                            "provider model catalog"));
            List<ResolutionAction> actions = new ArrayList<>();
            String recommended = "";
            int index = 0;
            for (DiagnosticRequest.AvailableModel available : suggestedModels(request)) {
                if (index++ >= 5) {
                    break;
                }
                String id = "select-model:" + available.modelId();
                actions.add(new ResolutionAction(id, ResolutionActionType.SELECT_MODEL,
                        "Use \"" + available.modelId() + "\"",
                        "Select a model that the resolved provider currently serves.",
                        "The execution environment uses an available model.",
                        ResolutionRisk.MEDIUM, "", true,
                        java.util.Map.of("providerId", request.providerId(),
                                "modelId", available.modelId())));
                if (recommended.isBlank()) {
                    recommended = id;
                }
            }
            actions.add(action("refresh-catalog", ResolutionActionType.REFRESH_CATALOG,
                    "Refresh the model catalog",
                    "Re-discover the provider's models in case the catalog is stale.",
                    "The provider's current model list is published.",
                    ResolutionRisk.LOW, false));
            if (recommended.isBlank()) {
                recommended = "refresh-catalog";
            }
            return new Diagnostic("AI_MODEL_NOT_AVAILABLE", null,
                    DiagnosticCategory.AI_MODEL, DiagnosticSeverity.ERROR,
                    "The selected model is not available",
                    "The provider \"" + request.providerId() + "\" is reachable, but the selected "
                            + "model \"" + request.modelId() + "\" is not part of its discovered "
                            + "model catalog. TRYST never substitutes another model automatically.",
                    request.technicalDetails(),
                    "AI Model",
                    "provider=" + request.providerId() + " model=" + request.modelId()
                            + " available=no",
                    "The selected model is available from the resolved provider",
                    "The selected model is not present in the provider's model catalog",
                    RootCauseConfidence.CONFIRMED,
                    evidence, recommended, actions, true, Instant.now());
        }
    }

    /**
     * The provider rejected loading/starting the model. This is an engine compatibility or
     * model-artifact limitation of the resolved provider, not a connectivity problem. The
     * reliable resolution is to use a provider that can actually serve the model.
     */
    static final class ModelLoadUnsupportedRule implements DiagnosticRule {

        @Override
        public String id() {
            return "AI_MODEL_LOAD_UNSUPPORTED";
        }

        @Override
        public int priority() {
            return 78;
        }

        @Override
        public boolean applies(DiagnosticRequest request) {
            if (!isAiCategory(request)) {
                return false;
            }
            String error = request.errorMessage().toLowerCase(Locale.ROOT);
            return error.contains("unsupported gguf architecture")
                    || error.contains("failed to load")
                    || error.contains("start_failed")
                    || error.contains("load_failed")
                    || error.contains("could not load model");
        }

        @Override
        public Diagnostic diagnose(DiagnosticRequest request) {
            List<ResolutionAction> actions = new ArrayList<>();
            String recommended = "";
            for (DiagnosticRequest.ProviderModelMatch match : request.otherProviderMatches()) {
                String id = "switch-provider:" + match.providerId() + ":" + match.modelId();
                actions.add(new ResolutionAction(id, ResolutionActionType.SWITCH_PROVIDER,
                        "Switch to " + match.providerId()
                                + (match.providerType().isBlank() ? "" : " (" + match.providerType() + ")"),
                        "Use provider \"" + match.providerId() + "\" with the model \""
                                + match.modelId() + "\", which serves it directly.",
                        "The execution environment resolves to a provider that can run the model.",
                        ResolutionRisk.HIGH, "", true,
                        java.util.Map.of("providerId", match.providerId(),
                                "modelId", match.modelId())));
                if (recommended.isBlank()) {
                    recommended = id;
                }
            }
            int index = 0;
            for (DiagnosticRequest.AvailableModel available : suggestedModels(request)) {
                if (available.modelId().equals(request.modelId()) || index++ >= 3) {
                    continue;
                }
                String id = "select-model:" + available.modelId();
                actions.add(new ResolutionAction(id, ResolutionActionType.SELECT_MODEL,
                        "Use \"" + available.modelId() + "\" instead",
                        "Select a different model of the resolved provider.",
                        "The execution environment uses a model the provider can serve.",
                        ResolutionRisk.MEDIUM, "", true,
                        java.util.Map.of("providerId", request.providerId(),
                                "modelId", available.modelId())));
                if (recommended.isBlank()) {
                    recommended = id;
                }
            }
            String refresh = "refresh-catalog";
            actions.add(action(refresh, ResolutionActionType.REFRESH_CATALOG,
                    "Refresh the model catalog",
                    "Re-discover the provider's models in case the catalog entry is stale.",
                    "The provider's current model list is published.",
                    ResolutionRisk.LOW, false));
            if (recommended.isBlank()) {
                recommended = refresh;
            }

            List<DiagnosticEvidence> evidence = new ArrayList<>();
            evidence.add(DiagnosticEvidence.of("Resolved provider", request.providerId()
                    + (request.providerType().isBlank() ? "" : " (" + request.providerType() + ")"),
                    "AiExecutionResolver"));
            evidence.add(DiagnosticEvidence.of("Selected model", request.modelId(),
                    "execution configuration"));
            if (!request.otherProviderMatches().isEmpty()) {
                String providers = request.otherProviderMatches().stream()
                        .map(m -> m.providerId() + " (" + m.modelId() + ")")
                        .reduce((a, b) -> a + ", " + b).orElse("");
                evidence.add(DiagnosticEvidence.of("Model available from", providers,
                        "other provider catalogs"));
            }
            evidence.add(DiagnosticEvidence.of("Provider error", request.errorMessage(), "load action"));

            String alternate = request.otherProviderMatches().isEmpty() ? ""
                    : " The model is available from "
                            + request.otherProviderMatches().stream()
                                    .map(DiagnosticRequest.ProviderModelMatch::providerId)
                                    .distinct().reduce((a, b) -> a + ", " + b).orElse("")
                            + ", which can serve it directly.";
            return new Diagnostic("AI_MODEL_LOAD_UNSUPPORTED", null,
                    DiagnosticCategory.AI_MODEL, DiagnosticSeverity.ERROR,
                    "The provider cannot load the selected model",
                    "The provider \"" + request.providerId() + "\" rejected starting the "
                            + "model \"" + request.modelId() + "\". The provider reported: "
                            + request.errorMessage() + alternate,
                    request.technicalDetails(),
                    "AI Model",
                    "loadFailed=true error=" + request.errorMessage(),
                    "The provider can load and serve the model",
                    "The resolved provider's inference engine cannot load this model",
                    RootCauseConfidence.CONFIRMED,
                    evidence, recommended, actions, true, Instant.now());
        }
    }

    /** The model exists but a provider that requires explicit loading has not loaded it. */
    static final class ModelNotLoadedRule implements DiagnosticRule {

        @Override
        public String id() {
            return "AI_MODEL_NOT_LOADED";
        }

        @Override
        public int priority() {
            return 75;
        }

        @Override
        public boolean applies(DiagnosticRequest request) {
            return isAiCategory(request) && request.providerReachable()
                    && request.catalogDiscovered() && request.modelAvailable()
                    && request.loadingState() == AIProvider.ModelLoadingState.NOT_LOADED;
        }

        @Override
        public Diagnostic diagnose(DiagnosticRequest request) {
            List<DiagnosticEvidence> evidence = List.of(
                    DiagnosticEvidence.of("Resolved provider", request.providerId(),
                            "AiExecutionResolver"),
                    DiagnosticEvidence.of("Selected model", request.modelId(),
                            "execution configuration"),
                    DiagnosticEvidence.of("Model available from provider", "yes", "model catalog"),
                    DiagnosticEvidence.of("Model loading state", "NOT_LOADED",
                            "provider model state"));
            List<ResolutionAction> actions = new ArrayList<>();
            actions.add(new ResolutionAction("load-model:" + request.modelId(),
                    ResolutionActionType.LOAD_MODEL,
                    "Load \"" + request.modelId() + "\" into " + request.providerId(),
                    "Ask the provider to load the model into inference memory.",
                    "The model becomes loaded and can serve inference.",
                    ResolutionRisk.MEDIUM, "", false,
                    java.util.Map.of("providerId", request.providerId(),
                            "modelId", request.modelId())));
            int index = 0;
            for (DiagnosticRequest.AvailableModel available : suggestedModels(request)) {
                if (available.modelId().equals(request.modelId()) || index++ >= 5) {
                    continue;
                }
                actions.add(new ResolutionAction("select-model:" + available.modelId(),
                        ResolutionActionType.SELECT_MODEL,
                        "Use \"" + available.modelId() + "\" instead",
                        "Select another model that the provider has already loaded.",
                        "The execution environment uses a loaded model.",
                        ResolutionRisk.MEDIUM, "", true,
                        java.util.Map.of("providerId", request.providerId(),
                                "modelId", available.modelId())));
            }
            // A provider that cannot serve the model may be replaced by one that does.
            for (DiagnosticRequest.ProviderModelMatch match : request.otherProviderMatches()) {
                actions.add(new ResolutionAction(
                        "switch-provider:" + match.providerId() + ":" + match.modelId(),
                        ResolutionActionType.SWITCH_PROVIDER,
                        "Switch to " + match.providerId()
                                + (match.providerType().isBlank() ? "" : " (" + match.providerType() + ")"),
                        "Use provider \"" + match.providerId() + "\" with model \""
                                + match.modelId() + "\", which can serve it without explicit loading.",
                        "The execution environment resolves to a provider that serves the model.",
                        ResolutionRisk.HIGH, "", true,
                        java.util.Map.of("providerId", match.providerId(),
                                "modelId", match.modelId())));
            }
            // A load can succeed while the catalog/loading state seen by the provider is
            // stale (ENR registers a manager-started catalog model under its artifact
            // file name). Offer an explicit refresh as a distinct recovery proposal.
            actions.add(new ResolutionAction("refresh-catalog:" + request.providerId(),
                    ResolutionActionType.REFRESH_CATALOG,
                    "Refresh the provider's model catalog",
                    "Re-discover the provider's models and their current loading state.",
                    "The proposal list and loading state reflect the provider's current state.",
                    ResolutionRisk.LOW, "", false,
                    java.util.Map.of("providerId", request.providerId())));
            return new Diagnostic("AI_MODEL_NOT_LOADED", null,
                    DiagnosticCategory.AI_MODEL, DiagnosticSeverity.ERROR,
                    "The selected model is not loaded",
                    "The provider \"" + request.providerId() + "\" knows the model \""
                            + request.modelId() + "\" but has not loaded it. This provider only "
                            + "serves models that are explicitly loaded.",
                    request.technicalDetails(),
                    "AI Model",
                    "provider=" + request.providerId() + " model=" + request.modelId()
                            + " loadingState=NOT_LOADED",
                    "The model is loaded by the provider and able to serve inference",
                    "The model has not been loaded by the provider",
                    RootCauseConfidence.CONFIRMED,
                    evidence, "load-model:" + request.modelId(), actions, false, Instant.now());
        }
    }

    /** A generic inference rejection for which no more specific rule applies. */
    static final class InferenceRejectedRule implements DiagnosticRule {

        @Override
        public String id() {
            return "AI_INFERENCE_REJECTED";
        }

        @Override
        public int priority() {
            return 50;
        }

        @Override
        public boolean applies(DiagnosticRequest request) {
            return !request.errorMessage().isBlank()
                    && (request.category() == DiagnosticCategory.AI_INFERENCE
                            || request.category() == DiagnosticCategory.AI_MODEL
                            || request.category() == DiagnosticCategory.AI_PROVIDER);
        }

        @Override
        public Diagnostic diagnose(DiagnosticRequest request) {
            List<DiagnosticEvidence> evidence = List.of(
                    DiagnosticEvidence.of("Operation", request.operation(), "request"),
                    DiagnosticEvidence.of("Provider", display(request.providerId()), "resolver"),
                    DiagnosticEvidence.of("Model", display(request.modelId()), "resolver"),
                    DiagnosticEvidence.of("Reported error", request.errorMessage(), "operation"));
            List<ResolutionAction> actions = List.of(
                    action("retry", ResolutionActionType.RETRY_OPERATION,
                            "Retry the operation",
                            "Repeat the failed inference operation.",
                            "The operation is attempted again and re-verified.",
                            ResolutionRisk.LOW, false),
                    action("refresh-catalog", ResolutionActionType.REFRESH_CATALOG,
                            "Refresh the provider's model catalog",
                            "Re-discover the provider's models to detect configuration drift.",
                            "The model catalog reflects the provider's current state.",
                            ResolutionRisk.LOW, false),
                    action("verify-endpoint", ResolutionActionType.VERIFY_ENDPOINT,
                            "Verify the provider endpoint",
                            "Probe the provider endpoint without changing configuration.",
                            "Confirms whether the provider is reachable.",
                            ResolutionRisk.LOW, false));
            return new Diagnostic("AI_INFERENCE_REJECTED", null,
                    DiagnosticCategory.AI_INFERENCE, DiagnosticSeverity.ERROR,
                    "The inference request was rejected",
                    "The provider rejected the inference request. The technical response is "
                            + "preserved below; no more specific cause could be established from "
                            + "the available evidence.",
                    request.technicalDetails(),
                    "AI Inference",
                    "error=" + request.errorMessage(),
                    "The inference request is accepted by the provider",
                    "The provider rejected the request",
                    RootCauseConfidence.UNKNOWN,
                    evidence, "retry", actions, false, Instant.now());
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /**
     * Orders the provider's available models by relevance to the requested identifier so
     * the most plausible replacement is offered first:
     * <ol>
     *   <li>models served by the same engine family (an Ollama-style name prefers
     *       {@code ollama:} entries, {@code .gguf} prefers llama-cpp, {@code .evo}
     *       prefers evo-native);</li>
     *   <li>models whose name shares significant tokens with the requested model
     *       (for example {@code Qwen-Qwen3-14B-GGUF:Q4_K_M} for
     *       {@code hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M});</li>
     *   <li>the provider's catalog order for equally relevant models.</li>
     * </ol>
     */
    private static List<DiagnosticRequest.AvailableModel> suggestedModels(
            DiagnosticRequest request) {
        List<DiagnosticRequest.AvailableModel> models = request.availableModels();
        if (models.isEmpty()) {
            return models;
        }
        String requested = request.modelId();
        String preferred = preferredEngine(requested);
        List<DiagnosticRequest.AvailableModel> ordered = new ArrayList<>(models);
        ordered.sort((a, b) -> Integer.compare(
                relevance(requested, b.modelId(), preferred),
                relevance(requested, a.modelId(), preferred)));
        return ordered;
    }

    private static int relevance(String requested, String candidate, String preferredEngine) {
        int score = 0;
        if (preferredEngine != null && !preferredEngine.isBlank()
                && candidate.startsWith(preferredEngine + ":")) {
            score += 40;
        }
        String normalizedCandidate = candidate == null ? "" : candidate.toLowerCase(Locale.ROOT);
        String normalizedRequested = requested == null ? "" : requested.toLowerCase(Locale.ROOT);
        for (String token : normalizedRequested.split("[^a-z0-9]+")) {
            if (token.length() >= 3 && normalizedCandidate.contains(token)) {
                score += token.length();
            }
        }
        return score;
    }

    private static String preferredEngine(String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return "";
        }
        String lower = modelId.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".evo")) {
            return "evo-native";
        }
        if (lower.endsWith(".gguf")) {
            return "llama-cpp";
        }
        if (modelId.contains("/") || modelId.contains(":")) {
            return "ollama";
        }
        return "";
    }

    /** AI rules only diagnose AI categories; other subsystems have their own rules. */
    private static boolean isAiCategory(DiagnosticRequest request) {
        if (request == null) {
            return false;
        }
        return switch (request.category()) {
            case AI_PROVIDER, AI_MODEL, AI_INFERENCE -> true;
            default -> false;
        };
    }

    private static ResolutionAction action(String id, ResolutionActionType type, String title,
            String description, String expectedEffect, ResolutionRisk risk,
            boolean requiresConfirmation) {
        return ResolutionAction.of(id, type, title, description, expectedEffect, risk,
                requiresConfirmation);
    }

    private static String display(String value) {
        return value == null || value.isBlank() ? "(none)" : value;
    }

    private static String describeModels(List<DiagnosticRequest.AvailableModel> models) {
        if (models == null || models.isEmpty()) {
            return "(none)";
        }
        return models.stream().limit(10).map(DiagnosticRequest.AvailableModel::modelId)
                .reduce((a, b) -> a + ", " + b).orElse("(none)");
    }
}
