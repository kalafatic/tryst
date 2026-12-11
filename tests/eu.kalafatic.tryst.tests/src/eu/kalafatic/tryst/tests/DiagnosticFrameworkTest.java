package eu.kalafatic.tryst.tests;

import eu.kalafatic.tryst.domain.ai.AIProvider;
import eu.kalafatic.tryst.domain.ai.AiExecutionResolver;
import eu.kalafatic.tryst.domain.ai.AiModelRegistryService;
import eu.kalafatic.tryst.domain.ai.AiProviderDescriptor;
import eu.kalafatic.tryst.domain.ai.AiProviderRegistry;
import eu.kalafatic.tryst.domain.ai.DefaultExecutionConfigurationService;
import eu.kalafatic.tryst.domain.ai.ExecutionConfiguration;
import eu.kalafatic.tryst.domain.diagnostics.AiDiagnosticExplainer;
import eu.kalafatic.tryst.domain.diagnostics.AiDiagnosticRules;
import eu.kalafatic.tryst.domain.diagnostics.AiResolutionActionExecutor;
import eu.kalafatic.tryst.domain.diagnostics.Diagnostic;
import eu.kalafatic.tryst.domain.diagnostics.DiagnosticCategory;
import eu.kalafatic.tryst.domain.diagnostics.DiagnosticEngine;
import eu.kalafatic.tryst.domain.diagnostics.DiagnosticRecord;
import eu.kalafatic.tryst.domain.diagnostics.DiagnosticRequest;
import eu.kalafatic.tryst.domain.diagnostics.DiagnosticRule;
import eu.kalafatic.tryst.domain.diagnostics.DiagnosticService;
import eu.kalafatic.tryst.domain.diagnostics.DiagnosticSeverity;
import eu.kalafatic.tryst.domain.diagnostics.DiagnosticStatus;
import eu.kalafatic.tryst.domain.diagnostics.GeneralDiagnosticRules;
import eu.kalafatic.tryst.domain.diagnostics.ModelNameMatcher;
import eu.kalafatic.tryst.domain.diagnostics.ResolutionAction;
import eu.kalafatic.tryst.domain.diagnostics.ResolutionActionType;
import eu.kalafatic.tryst.domain.diagnostics.ResolutionContext;
import eu.kalafatic.tryst.domain.diagnostics.ResolutionResult;
import eu.kalafatic.tryst.domain.diagnostics.RootCauseConfidence;
import eu.kalafatic.tryst.infrastructure.persistence.SchemaMigrationService;
import eu.kalafatic.tryst.infrastructure.persistence.SqliteDatabaseManager;
import eu.kalafatic.tryst.infrastructure.persistence.repository.SqliteDiagnosticRepository;
import eu.kalafatic.tryst.infrastructure.persistence.repository.SqliteExecutionConfigurationRepository;
import eu.kalafatic.tryst.infrastructure.persistence.repository.SqliteAiProviderRepository;
import eu.kalafatic.tryst.infrastructure.persistence.SecretCodec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unified AI-assisted diagnostics & resolution framework tests: accurate root-cause
 * identification for the reported ENR/Ollama mismatch, unknown/ambiguous errors, multiple
 * and incorrect solutions, approval requirements, successful/failed resolution,
 * post-action verification contract, AI explanation unavailability and persistence.
 */
class DiagnosticFrameworkTest {

    private static final String QWEN = "hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M";

    private DiagnosticEngine engine;

    @BeforeEach
    void setUp() {
        engine = new DiagnosticEngine(AiDiagnosticRules.all());
    }

    private DiagnosticRequest crossProviderRequest() {
        return DiagnosticRequest.builder("ai_connectivity_test", DiagnosticCategory.AI_MODEL)
                .component("AI Connectivity Test")
                .provider("enr-default", "ENR", "http://localhost:28780")
                .model(QWEN)
                .error("ENR chat failed with HTTP 400: Model not loaded: " + QWEN)
                .reachability(true, true, false)
                .loading(AIProvider.ModelLoadingState.NOT_LOADED, true)
                .availableModels(List.of(
                        new DiagnosticRequest.AvailableModel("evo", true),
                        new DiagnosticRequest.AvailableModel("tiny-evo", true)))
                .otherProviderMatches(List.of(new DiagnosticRequest.ProviderModelMatch(
                        "ollama-default", "OLLAMA", QWEN)))
                .build();
    }

    @Test
    void identifiesTheCrossProviderRootCauseWithConfirmedEvidence() {
        Diagnostic diagnostic = engine.diagnose(crossProviderRequest());

        assertEquals("AI_MODEL_BELONGS_TO_ANOTHER_PROVIDER", diagnostic.id());
        assertEquals(DiagnosticCategory.AI_MODEL, diagnostic.category());
        assertEquals(DiagnosticSeverity.ERROR, diagnostic.severity());
        assertEquals(RootCauseConfidence.CONFIRMED, diagnostic.confidence(),
                "the provider catalogs prove the model belongs to another provider");
        assertTrue(diagnostic.explanation().contains("enr-default"));
        assertTrue(diagnostic.explanation().contains("ollama-default"));
        assertTrue(diagnostic.observedState().contains("modelAvailableFromProvider=no"));
        assertFalse(diagnostic.recommendedActionId().isBlank());
        assertTrue(diagnostic.recommendedAction().isPresent());
        assertEquals(ResolutionActionType.SELECT_MODEL,
                diagnostic.recommendedAction().get().type(),
                "selecting a model the resolved provider serves is the recommended fix");
        assertTrue(diagnostic.actions().stream()
                        .anyMatch(a -> a.type() == ResolutionActionType.SWITCH_PROVIDER),
                "switching to the provider that owns the model must be offered");
        assertTrue(diagnostic.actions().stream()
                        .anyMatch(a -> a.type() == ResolutionActionType.LOAD_MODEL),
                "loading is offered only for providers that support explicit loading");
        assertTrue(diagnostic.evidence().stream()
                        .anyMatch(e -> e.value().contains("ollama-default")),
                "the cross-provider evidence must be visible");
        assertTrue(diagnostic.requiresUserConfirmation());
        assertTrue(diagnostic.actions().stream()
                .filter(a -> a.type() == ResolutionActionType.SELECT_MODEL
                        || a.type() == ResolutionActionType.SWITCH_PROVIDER)
                .allMatch(ResolutionAction::requiresConfirmation),
                "configuration changes always require explicit approval");
    }

    @Test
    void unknownErrorIsReportedWithoutInventingACause() {
        DiagnosticRequest request = DiagnosticRequest.builder("ai_inference",
                        DiagnosticCategory.AI_INFERENCE)
                .component("AI Inference")
                .provider("ollama-default", "OLLAMA", "http://localhost:11434")
                .model("some-model")
                .error("unexpected transport failure #42")
                .reachability(true, true, true)
                .build();

        Diagnostic diagnostic = engine.diagnose(request);
        assertEquals(RootCauseConfidence.UNKNOWN, diagnostic.confidence(),
                "an unrecognised error must never be presented as a confirmed cause");
        assertEquals("AI_INFERENCE_REJECTED", diagnostic.id());
        assertTrue(diagnostic.actions().stream()
                        .noneMatch(a -> a.type() == ResolutionActionType.SELECT_MODEL
                                || a.type() == ResolutionActionType.SWITCH_PROVIDER),
                "no model switch may be recommended for an unrelated failure");
    }

    @Test
    void noRuleMatchProducesAnExplicitUnknownDiagnosis() {
        DiagnosticRequest request = DiagnosticRequest.builder("git_fetch", DiagnosticCategory.GIT)
                .component("Repository")
                .error("")
                .build();
        Diagnostic diagnostic = engine.diagnose(request);
        assertEquals("DIAGNOSTIC_UNKNOWN", diagnostic.id());
        assertEquals(RootCauseConfidence.UNKNOWN, diagnostic.confidence());
        assertTrue(diagnostic.actions().isEmpty());
    }

    @Test
    void notLoadedModelRecommendsLoading() {
        DiagnosticRequest request = DiagnosticRequest.builder("ai_connectivity_test",
                        DiagnosticCategory.AI_MODEL)
                .component("AI Connectivity Test")
                .provider("enr-default", "ENR", "http://localhost:28780")
                .model("evo")
                .reachability(true, true, true)
                .loading(AIProvider.ModelLoadingState.NOT_LOADED, true)
                .availableModels(List.of(new DiagnosticRequest.AvailableModel("evo", false)))
                .build();

        Diagnostic diagnostic = engine.diagnose(request);
        assertEquals("AI_MODEL_NOT_LOADED", diagnostic.id());
        assertEquals(RootCauseConfidence.CONFIRMED, diagnostic.confidence());
        assertEquals(ResolutionActionType.LOAD_MODEL,
                diagnostic.recommendedAction().orElseThrow().type());
        assertFalse(diagnostic.recommendedAction().orElseThrow().requiresConfirmation(),
                "loading a model does not change the selection");
    }

    @Test
    void catalogNotDiscoveredRecommendsRefreshOnly() {
        DiagnosticRequest request = DiagnosticRequest.builder("model_discovery",
                        DiagnosticCategory.AI_MODEL)
                .provider("enr-default", "ENR", "http://localhost:28780")
                .model("evo")
                .reachability(true, false, false)
                .build();
        Diagnostic diagnostic = engine.diagnose(request);
        assertEquals("AI_CATALOG_NOT_DISCOVERED", diagnostic.id());
        assertEquals(ResolutionActionType.REFRESH_CATALOG,
                diagnostic.recommendedAction().orElseThrow().type());
        assertFalse(diagnostic.recommendedAction().orElseThrow().requiresConfirmation());
    }

    @Test
    void unreachableProviderIsNotReportedAsAModelProblem() {
        DiagnosticRequest request = DiagnosticRequest.builder("ai_connectivity_test",
                        DiagnosticCategory.AI_PROVIDER)
                .provider("enr-default", "ENR", "http://localhost:28780")
                .model(QWEN)
                .error("Connection refused")
                .reachability(false, false, false)
                .build();
        Diagnostic diagnostic = engine.diagnose(request);
        assertEquals("AI_PROVIDER_UNAVAILABLE", diagnostic.id());
        assertEquals(RootCauseConfidence.CONFIRMED, diagnostic.confidence());
        assertTrue(diagnostic.actions().stream()
                .noneMatch(a -> a.type() == ResolutionActionType.LOAD_MODEL),
                "loading a model cannot fix an unreachable provider");
    }

    @Test
    void conservativeModelNameMatchingForProviderSwitches() {
        assertTrue(ModelNameMatcher.isSameModel("Qwen-Qwen3-14B-GGUF:Q4_K_M",
                        "hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M"),
                "ENR's normalized name and Ollama's name denote the same model");
        assertTrue(ModelNameMatcher.isSameModel("hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M",
                "hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M"));
        assertFalse(ModelNameMatcher.isSameModel("Qwen-Qwen3-14B-GGUF:Q4_K_M",
                        "Qwen-Qwen3-14B-GGUF:Q8_0"),
                "a different tag is a different model artifact");
        assertFalse(ModelNameMatcher.isSameModel("Qwen-Qwen3-14B-GGUF:Q4_K_M",
                "llama3.2:3b"));
        assertFalse(ModelNameMatcher.isSameModel("evo:latest", "evo2:latest"));
        assertFalse(ModelNameMatcher.isSameModel("", "evo:latest"));
    }

    @Test
    void providerTimeoutIsDiagnosedWithProbableCauseAndAlternatives() {
        DiagnosticRequest request = DiagnosticRequest.builder("ai_connectivity_test",
                        DiagnosticCategory.AI_INFERENCE)
                .component("AI Connectivity Test")
                .provider("enr-default", "ENR", "http://localhost:28780")
                .model(QWEN)
                .error("ENR chat failed: request timed out")
                .reachability(true, true, true)
                .otherProviderMatches(List.of(new DiagnosticRequest.ProviderModelMatch(
                        "ollama-default", "OLLAMA", "hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M")))
                .build();

        Diagnostic diagnostic = engine.diagnose(request);
        assertEquals("AI_PROVIDER_TIMEOUT", diagnostic.id());
        assertEquals(RootCauseConfidence.PROBABLE, diagnostic.confidence(),
                "a timeout is ambiguous and must never be presented as a confirmed cause");
        assertEquals(ResolutionActionType.SWITCH_PROVIDER,
                diagnostic.recommendedAction().orElseThrow().type());
        assertTrue(diagnostic.actions().stream()
                .anyMatch(a -> a.type() == ResolutionActionType.VERIFY_ENDPOINT));
        assertTrue(diagnostic.actions().stream()
                .anyMatch(a -> a.type() == ResolutionActionType.RETRY_OPERATION));
    }

    @Test
    void providerTimeoutWithoutAlternativeRecommendsEndpointVerification() {
        DiagnosticRequest request = DiagnosticRequest.builder("ai_connectivity_test",
                        DiagnosticCategory.AI_INFERENCE)
                .provider("enr-default", "ENR", "http://localhost:28780")
                .model(QWEN)
                .error("request timed out")
                .reachability(true, true, true)
                .build();
        Diagnostic diagnostic = engine.diagnose(request);
        assertEquals("AI_PROVIDER_TIMEOUT", diagnostic.id());
        assertEquals(ResolutionActionType.VERIFY_ENDPOINT,
                diagnostic.recommendedAction().orElseThrow().type());
    }

    @Test
    void providerLoadLimitationRecommendsAProviderThatCanServeTheModel() {
        // The exact failure from ENR: its native loader only supports llama, so an
        // Ollama-sourced qwen3 model cannot be started by the resolved provider.
        DiagnosticRequest request = DiagnosticRequest.builder("ai_connectivity_test",
                        DiagnosticCategory.AI_MODEL)
                .component("AI Connectivity Test")
                .provider("enr-default", "ENR", "http://localhost:28780")
                .model("Qwen-Qwen3-14B-GGUF:Q4_K_M")
                .error("ENR could not load model 'Qwen-Qwen3-14B-GGUF:Q4_K_M' (HTTP 422). "
                        + "ENR error: START_FAILED — Unsupported GGUF architecture family: "
                        + "'qwen3' (supported: llama)")
                .reachability(true, true, true)
                .loading(AIProvider.ModelLoadingState.NOT_LOADED, true)
                .otherProviderMatches(List.of(new DiagnosticRequest.ProviderModelMatch(
                        "ollama-default", "OLLAMA", "hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M")))
                .build();

        Diagnostic diagnostic = engine.diagnose(request);
        assertEquals("AI_MODEL_LOAD_UNSUPPORTED", diagnostic.id());
        assertEquals(RootCauseConfidence.CONFIRMED, diagnostic.confidence(),
                "the provider's own error proves the limitation");
        ResolutionAction recommended = diagnostic.recommendedAction().orElseThrow();
        assertEquals(ResolutionActionType.SWITCH_PROVIDER, recommended.type());
        assertEquals("ollama-default", recommended.parameter("providerId"));
        assertEquals("hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M", recommended.parameter("modelId"));
        assertTrue(recommended.requiresConfirmation());
        assertTrue(diagnostic.explanation().contains("ollama-default"));
    }

    @Test
    void notLoadedModelOffersSwitchingToAProviderThatServesIt() {
        DiagnosticRequest request = DiagnosticRequest.builder("ai_connectivity_test",
                        DiagnosticCategory.AI_MODEL)
                .component("AI Connectivity Test")
                .provider("enr-default", "ENR", "http://localhost:28780")
                .model("Qwen-Qwen3-14B-GGUF:Q4_K_M")
                .reachability(true, true, true)
                .loading(AIProvider.ModelLoadingState.NOT_LOADED, true)
                .otherProviderMatches(List.of(new DiagnosticRequest.ProviderModelMatch(
                        "ollama-default", "OLLAMA", "hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M")))
                .build();

        Diagnostic diagnostic = engine.diagnose(request);
        assertEquals("AI_MODEL_NOT_LOADED", diagnostic.id());
        assertEquals(ResolutionActionType.LOAD_MODEL,
                diagnostic.recommendedAction().orElseThrow().type());
        assertTrue(diagnostic.actions().stream()
                        .anyMatch(a -> a.type() == ResolutionActionType.SWITCH_PROVIDER
                                && "ollama-default".equals(a.parameter("providerId"))),
                "switching to the provider that serves the model must be offered");
    }

    @Test
    void suggestsTheMostRelevantAvailableModel() {
        DiagnosticRequest request = DiagnosticRequest.builder("ai_connectivity_test",
                        DiagnosticCategory.AI_MODEL)
                .component("AI Connectivity Test")
                .provider("enr-default", "ENR", "http://localhost:28780")
                .model(QWEN)
                .reachability(true, true, false)
                .availableModels(List.of(
                        new DiagnosticRequest.AvailableModel("tiny-evo", false),
                        new DiagnosticRequest.AvailableModel("evo", false),
                        new DiagnosticRequest.AvailableModel(
                                "Qwen-Qwen3-14B-GGUF:Q4_K_M", false)))
                .build();

        Diagnostic diagnostic = engine.diagnose(request);
        assertEquals("AI_MODEL_NOT_AVAILABLE", diagnostic.id());
        ResolutionAction recommended = diagnostic.recommendedAction().orElseThrow();
        assertEquals(ResolutionActionType.SELECT_MODEL, recommended.type());
        assertEquals("Qwen-Qwen3-14B-GGUF:Q4_K_M", recommended.parameter("modelId"),
                "the closest name match must be recommended before unrelated catalog models");
    }

    @Test
    void genericRulesServeOtherSubsystemsWithoutAiRulesInterfering() {
        DiagnosticEngine general = new DiagnosticEngine(GeneralDiagnosticRules.all());

        Diagnostic repository = general.diagnose(DiagnosticRequest
                .builder("git_clone", DiagnosticCategory.REPOSITORY)
                .component("Repository")
                .error("connection refused while contacting origin")
                .build());
        assertEquals("CONNECTION_FAILURE", repository.id(),
                "a repository connection failure must not be diagnosed as an AI problem");
        assertEquals(RootCauseConfidence.PROBABLE, repository.confidence());

        Diagnostic build = general.diagnose(DiagnosticRequest
                .builder("maven_build", DiagnosticCategory.BUILD)
                .component("Build")
                .error("compilation failure: incompatible types")
                .build());
        assertEquals("BUILD_FAILURE", build.id());

        Diagnostic resources = general.diagnose(DiagnosticRequest
                .builder("inference", DiagnosticCategory.RESOURCES)
                .component("GPU")
                .error("CUDA out of memory: insufficient VRAM")
                .build());
        assertEquals("RESOURCE_EXHAUSTION", resources.id());
        assertTrue(resources.actions().stream()
                        .noneMatch(a -> a.type() == ResolutionActionType.SELECT_MODEL),
                "a resource problem must never recommend changing the model silently");
    }

    @Test
    void aiExplanationIsOptionalAndFailsSafelyWhenNoProviderIsUsable() {
        AiDiagnosticExplainer explainer = new AiDiagnosticExplainer(null, null);
        assertFalse(explainer.available());
        assertTrue(explainer.explain(engine.diagnose(crossProviderRequest())).isEmpty());
        assertTrue(explainer.ask(engine.diagnose(crossProviderRequest()), "Why?", List.of()).isEmpty());
    }

    // ------------------------------------------------------------------
    // Persistence + resolution execution
    // ------------------------------------------------------------------

    private SqliteDatabaseManager databaseManager;
    private Path tempDir;

    private SqliteDatabaseManager database(Path dir) {
        SqliteDatabaseManager db = new SqliteDatabaseManager(dir.resolve("diagnostics.db"));
        db.initialize();
        new SchemaMigrationService(db).migrate();
        return db;
    }

    @Test
    void diagnosticsArePersistedWithTheirResolutionHistory(@TempDir Path dir) {
        databaseManager = database(dir);
        try {
            DiagnosticService service = new DiagnosticService(engine,
                    new SqliteDiagnosticRepository(databaseManager), List.of());
            Diagnostic diagnostic = service.diagnoseAndRecord(crossProviderRequest(), "task-1");
            assertNotNull(diagnostic.occurrenceId());

            Optional<DiagnosticRecord> stored = service.find(diagnostic.occurrenceId());
            assertTrue(stored.isPresent(), "the diagnostic occurrence must be persisted");
            assertEquals(diagnostic.id(), stored.get().diagnosticId());
            assertEquals("task-1", stored.get().taskId());
            assertEquals(DiagnosticStatus.DETECTED, stored.get().status());
            assertTrue(stored.get().evidenceText().contains("ollama-default"));

            service.updateStatus(diagnostic.occurrenceId(), DiagnosticStatus.APPLYING, "applying");
            service.updateStatus(diagnostic.occurrenceId(), DiagnosticStatus.RESOLVED, "verified");
            DiagnosticRecord updated = service.find(diagnostic.occurrenceId()).orElseThrow();
            assertEquals(DiagnosticStatus.RESOLVED, updated.status());
            assertTrue(updated.historyText().contains("APPLYING"));
            assertTrue(updated.historyText().contains("RESOLVED"));
            assertEquals(1, service.historyForTask("task-1", 10).size());
        } finally {
            databaseManager.close();
        }
    }

    @Test
    void approvedSelectionIsPersistedAndRequiresVerification(@TempDir Path dir) {
        SqliteDatabaseManager db = database(dir);
        try {
            DefaultExecutionConfigurationService config = new DefaultExecutionConfigurationService(
                    new SqliteExecutionConfigurationRepository(db));
            AiModelRegistryService catalog = new AiModelRegistryService("");
            catalog.publishModel(new AiModelRegistryService.PublishedModel(
                    "enr-default:evo", "enr-default", "evo", "evo", 4096, true, true,
                    eu.kalafatic.tryst.domain.model.UserRole.USER, Instant.now()));
            AiProviderRegistry providers = new FakeProviderRegistry();
            AiExecutionResolver resolver = new AiExecutionResolver(config, providers, catalog);
            config.saveGlobal(new ExecutionConfiguration("", "enr-default", QWEN, "",
                    Map.of(), List.of(), Map.of(), Map.of(), ExecutionConfiguration.SOURCE_GLOBAL));

            DiagnosticService service = new DiagnosticService(engine, null, List.of(
                    new AiResolutionActionExecutor(providers, resolver, catalog, config)));
            Diagnostic diagnostic = engine.diagnose(crossProviderRequest());
            ResolutionAction select = diagnostic.recommendedAction().orElseThrow();
            assertEquals(ResolutionActionType.SELECT_MODEL, select.type());

            ResolutionResult result = service.execute(select,
                    ResolutionContext.of("ai_connectivity_test"));
            assertTrue(result.success(), result.message());
            assertTrue(result.performed());
            assertTrue(result.requiresVerification(),
                    "the failed operation must be re-run after a configuration change");
            assertEquals("evo", config.getGlobal().orElseThrow().modelId(),
                    "the approved model must be persisted in the unified configuration");
            assertEquals("enr-default", config.getGlobal().orElseThrow().providerId());
        } finally {
            db.close();
        }
    }

    @Test
    void failedResolutionIsReportedHonestly(@TempDir Path dir) {
        SqliteDatabaseManager db = database(dir);
        try {
            DiagnosticService service = new DiagnosticService(engine, null, List.of(
                    new eu.kalafatic.tryst.domain.diagnostics.ResolutionActionExecutor() {
                        @Override
                        public boolean supports(ResolutionActionType type) {
                            return true;
                        }

                        @Override
                        public ResolutionResult execute(ResolutionAction action,
                                ResolutionContext context) {
                            throw new IllegalStateException("provider refused the operation");
                        }
                    }));
            ResolutionResult result = service.execute(
                    ResolutionAction.of("x", ResolutionActionType.LOAD_MODEL, "Load", "d", "e",
                            eu.kalafatic.tryst.domain.diagnostics.ResolutionRisk.MEDIUM, false),
                    ResolutionContext.of("test"));
            assertFalse(result.success(), "a failed action must never be reported as success");
            assertTrue(result.message().contains("provider refused"));
        } finally {
            db.close();
        }
    }

    @Test
    void ruleFailureDoesNotBreakDiagnosis() {
        DiagnosticRule broken = new DiagnosticRule() {
            @Override
            public String id() {
                return "BROKEN";
            }

            @Override
            public int priority() {
                return 1000;
            }

            @Override
            public boolean applies(DiagnosticRequest request) {
                throw new IllegalStateException("rule exploded");
            }

            @Override
            public Diagnostic diagnose(DiagnosticRequest request) {
                return null;
            }
        };
        List<DiagnosticRule> rules = new java.util.ArrayList<>(AiDiagnosticRules.all());
        rules.add(broken);
        Diagnostic diagnostic = new DiagnosticEngine(rules).diagnose(crossProviderRequest());
        assertEquals("AI_MODEL_BELONGS_TO_ANOTHER_PROVIDER", diagnostic.id(),
                "a failing high-priority rule must not break the deterministic diagnosis");
    }

    /** Minimal provider registry with one descriptor (no adapters). */
    private static final class FakeProviderRegistry implements AiProviderRegistry {
        private final AtomicInteger discoveries = new AtomicInteger();
        private final AiProviderDescriptor enr = new AiProviderDescriptor("enr-default", "ENR", "ENR",
                "http://localhost:28780", true, "", Map.of(), Instant.now(), Instant.now());

        @Override
        public void registerProvider(String id, String name, String type, String endpoint,
                boolean enabled, AIProvider adapter) {
        }

        @Override
        public void unregisterProvider(String id) {
        }

        @Override
        public List<AiProviderDescriptor> listProviders() {
            return List.of(enr);
        }

        @Override
        public Optional<AiProviderDescriptor> findProvider(String id) {
            return enr.id().equals(id) ? Optional.of(enr) : Optional.empty();
        }

        @Override
        public Optional<AIProvider> findAdapter(String id) {
            return Optional.empty();
        }

        @Override
        public void setProviderEnabled(String id, boolean enabled) {
        }

        @Override
        public void selectDefaultProvider(String id) {
        }

        @Override
        public void updateDefaultModel(String id, String modelId) {
        }

        @Override
        public Optional<String> getDefaultProviderId() {
            return Optional.of(enr.id());
        }

        @Override
        public Optional<AIProvider> getDefaultAdapter() {
            return Optional.empty();
        }

        @Override
        public void updateConfiguration(String id, Map<String, String> configuration) {
        }

        @Override
        public Map<String, String> getConfiguration(String id) {
            return Map.of();
        }

        @Override
        public ConnectionStatus testConnection(String id) {
            return ConnectionStatus.ok("connected");
        }

        @Override
        public CompletableFuture<Void> discoverModels(String id) {
            discoveries.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> ensureInitialized() {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> refreshAll() {
            return CompletableFuture.completedFuture(null);
        }
    }
}
