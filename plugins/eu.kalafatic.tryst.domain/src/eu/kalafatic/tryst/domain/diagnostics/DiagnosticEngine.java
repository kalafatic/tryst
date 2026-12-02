package eu.kalafatic.tryst.domain.diagnostics;

import eu.kalafatic.tryst.core.log.TrystLog;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Deterministic diagnostic engine: chooses the highest-priority applicable rule and
 * produces its structured diagnosis. When no rule matches, an explicit
 * {@link RootCauseConfidence#UNKNOWN} diagnosis is returned — the engine never invents a
 * cause.
 */
public final class DiagnosticEngine {

    private final List<DiagnosticRule> rules;

    public DiagnosticEngine(List<DiagnosticRule> rules) {
        this.rules = rules == null ? List.of() : rules.stream()
                .sorted(Comparator.comparingInt(DiagnosticRule::priority).reversed())
                .toList();
    }

    public List<DiagnosticRule> rules() {
        return rules;
    }

    public Diagnostic diagnose(DiagnosticRequest request) {
        if (request == null) {
            return unknownDiagnostic(null, "No diagnostic request was supplied.");
        }
        for (DiagnosticRule rule : rules) {
            boolean applies;
            try {
                applies = rule.applies(request);
            } catch (Exception e) {
                TrystLog.warn(DiagnosticEngine.class,
                        "Diagnostic rule " + rule.id() + " failed while matching: " + e.getMessage());
                continue;
            }
            if (!applies) {
                continue;
            }
            try {
                Diagnostic diagnostic = rule.diagnose(request);
                if (diagnostic != null) {
                    return diagnostic;
                }
            } catch (Exception e) {
                TrystLog.error(DiagnosticEngine.class,
                        "Diagnostic rule " + rule.id() + " failed: " + e.getMessage(), e);
            }
        }
        return unknownDiagnostic(request, request.errorMessage());
    }

    /** Stable rule ids, useful for tests and documentation. */
    public Optional<DiagnosticRule> rule(String id) {
        return rules.stream().filter(r -> r.id().equals(id)).findFirst();
    }

    private static Diagnostic unknownDiagnostic(DiagnosticRequest request, String error) {
        return new Diagnostic(
                "DIAGNOSTIC_UNKNOWN",
                null,
                request != null ? request.category() : DiagnosticCategory.UNKNOWN,
                DiagnosticSeverity.ERROR,
                "The operation failed and the root cause could not be determined",
                "TRYST could not establish the cause of this failure from the available "
                        + "evidence. The technical details are preserved so the cause can be "
                        + "investigated without guessing.",
                error == null ? "" : error,
                request != null ? request.component() : "",
                error == null || error.isBlank() ? "Operation failed" : error,
                "The operation should succeed with a valid configuration",
                "Root cause not established",
                RootCauseConfidence.UNKNOWN,
                List.of(),
                "",
                List.of(),
                false,
                java.time.Instant.now());
    }
}
