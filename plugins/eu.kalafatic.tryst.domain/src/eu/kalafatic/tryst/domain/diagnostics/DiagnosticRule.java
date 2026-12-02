package eu.kalafatic.tryst.domain.diagnostics;

/**
 * Deterministic diagnostic rule. Rules are ordered by priority (highest first); the first
 * rule that {@link #applies(DiagnosticRequest) applies} produces the diagnosis. Rules must
 * be independent of the UI and must never perform side effects.
 */
public interface DiagnosticRule {

    /** Stable identifier of the rule (also used as the diagnostic id). */
    String id();

    /** Evaluation priority; higher wins. */
    int priority();

    /** Whether the rule can diagnose this request. */
    boolean applies(DiagnosticRequest request);

    /** Produces the structured diagnosis for a request the rule applies to. */
    Diagnostic diagnose(DiagnosticRequest request);
}
