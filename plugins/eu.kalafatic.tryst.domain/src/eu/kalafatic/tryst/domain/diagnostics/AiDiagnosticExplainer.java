package eu.kalafatic.tryst.domain.diagnostics;

import eu.kalafatic.tryst.core.log.TrystLog;
import eu.kalafatic.tryst.domain.ai.AIProvider;
import eu.kalafatic.tryst.domain.ai.AiExecutionResolver;
import eu.kalafatic.tryst.domain.ai.AiProviderRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Optional AI explanation layer on top of the deterministic diagnostic engine.
 *
 * <p>The deterministic diagnosis always exists first. The AI layer only interprets it for
 * the user: it explains the implications, correlates the observations and discusses
 * trade-offs. It is strictly forbidden to invent facts or to claim that an operation
 * succeeded — the prompt carries only the recorded evidence and the verification results.</p>
 *
 * <p>When the AI provider is unavailable (the very situation being diagnosed), every
 * method returns {@link Optional#empty()} and the deterministic diagnosis remains fully
 * usable.</p>
 */
public class AiDiagnosticExplainer {

    private static final String SYSTEM_PROMPT = """
            You are TRYST's diagnostic assistant. You explain an already established
            technical diagnosis to a software engineer working in an Eclipse RCP AI
            development environment.
            Rules you must never break:
            - Use ONLY the facts in the diagnosis and evidence provided below. Do not invent
              commands, settings, files or capabilities.
            - Never claim that an operation succeeded or that a problem is fixed; only the
              verification step may prove that.
            - State explicitly when the root cause is not confirmed.
            - Answer in concise plain language, then list the trade-offs of each option.
            """;

    private final AiProviderRegistry providerRegistry;
    private final AiExecutionResolver resolver;

    public AiDiagnosticExplainer(AiProviderRegistry providerRegistry,
            AiExecutionResolver resolver) {
        this.providerRegistry = providerRegistry;
        this.resolver = resolver;
    }

    /** Whether a usable provider/model resolution exists for the explanation layer. */
    public boolean available() {
        try {
            AiExecutionResolver.ResolvedExecution resolved = resolve();
            return resolved != null && resolved.hasModel()
                    && providerRegistry != null
                    && providerRegistry.findAdapter(resolved.providerId()).isPresent();
        } catch (Exception e) {
            return false;
        }
    }

    /** Explains the diagnosis. Empty when no AI provider is usable. */
    public Optional<String> explain(Diagnostic diagnostic) {
        return ask(diagnostic, "Explain what happened, why it matters, and which solution you "
                + "would choose and why.", List.of());
    }

    /**
     * Answers a follow-up question about the diagnosis, preserving the dialogue context.
     *
     * @param diagnostic the deterministic diagnosis (the source of truth)
     * @param question   the user's question
     * @param history    previous question/answer pairs (oldest first); may be empty
     */
    public Optional<String> ask(Diagnostic diagnostic, String question, List<String> history) {
        if (diagnostic == null) {
            return Optional.empty();
        }
        AiExecutionResolver.ResolvedExecution resolved = resolve();
        if (resolved == null || !resolved.hasModel()) {
            return Optional.empty();
        }
        Optional<AIProvider> adapter = providerRegistry == null
                ? Optional.empty() : providerRegistry.findAdapter(resolved.providerId());
        if (adapter.isEmpty()) {
            return Optional.empty();
        }
        try {
            List<AIProvider.ChatMessage> messages = new ArrayList<>();
            messages.add(AIProvider.ChatMessage.system(SYSTEM_PROMPT));
            messages.add(AIProvider.ChatMessage.user(renderContext(diagnostic)));
            if (history != null) {
                for (String entry : history) {
                    if (entry != null && !entry.isBlank()) {
                        messages.add(AIProvider.ChatMessage.assistant(entry));
                    }
                }
            }
            messages.add(AIProvider.ChatMessage.user(
                    question == null || question.isBlank()
                            ? "Explain this diagnosis." : question));
            AIProvider.InferenceResponse response = adapter.get()
                    .generateResponse(new AIProvider.InferenceRequest(resolved.modelId(), messages))
                    .get(120, TimeUnit.SECONDS);
            if (response == null || response.content() == null || response.content().isBlank()) {
                return Optional.empty();
            }
            return Optional.of(response.content().trim());
        } catch (Exception e) {
            TrystLog.warn(AiDiagnosticExplainer.class,
                    "AI explanation unavailable: " + e.getMessage());
            return Optional.empty();
        }
    }

    private AiExecutionResolver.ResolvedExecution resolve() {
        try {
            return resolver == null ? null : resolver.resolve(null, null);
        } catch (Exception e) {
            return null;
        }
    }

    private static String renderContext(Diagnostic diagnostic) {
        StringBuilder sb = new StringBuilder();
        sb.append("DIAGNOSIS\n");
        sb.append("id: ").append(diagnostic.id()).append('\n');
        sb.append("category: ").append(diagnostic.category().name()).append('\n');
        sb.append("severity: ").append(diagnostic.severity().name()).append('\n');
        sb.append("title: ").append(diagnostic.title()).append('\n');
        sb.append("component: ").append(diagnostic.component()).append('\n');
        sb.append("explanation: ").append(diagnostic.explanation()).append('\n');
        sb.append("rootCause: ").append(diagnostic.rootCause()).append('\n');
        sb.append("confidence: ").append(diagnostic.confidence().name()).append('\n');
        sb.append("observed: ").append(diagnostic.observedState()).append('\n');
        sb.append("expected: ").append(diagnostic.expectedState()).append('\n');
        sb.append("\nEVIDENCE\n");
        for (DiagnosticEvidence evidence : diagnostic.evidence()) {
            sb.append("- ").append(evidence.display()).append('\n');
        }
        sb.append("\nPROPOSED SOLUTIONS\n");
        for (ResolutionAction action : diagnostic.actions()) {
            sb.append("- ").append(action.title())
                    .append(" (").append(action.type().name())
                    .append(", risk ").append(action.risk().name()).append("): ")
                    .append(action.description()).append('\n');
        }
        if (!diagnostic.technicalDetails().isBlank()) {
            sb.append("\nTECHNICAL DETAILS\n").append(diagnostic.technicalDetails()).append('\n');
        }
        return sb.toString();
    }
}
