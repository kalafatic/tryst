package eu.kalafatic.tryst.domain.diagnostics;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * A structured, human-readable diagnosis of a failed or degraded TRYST operation.
 *
 * <p>A diagnostic never merely repeats a technical error. It states what happened, which
 * component was affected, the observed versus expected state, the most likely root cause
 * with an explicit confidence level, the supporting evidence, and the available
 * resolutions with a recommended one.</p>
 *
 * <p>{@code id} is the stable identifier of the diagnostic rule that produced the
 * diagnosis (usable for documentation and regression tests); {@code occurrenceId} is the
 * unique identifier of this occurrence (used for persistence and the action history).</p>
 */
public record Diagnostic(
        String id,
        String occurrenceId,
        DiagnosticCategory category,
        DiagnosticSeverity severity,
        String title,
        String explanation,
        String technicalDetails,
        String component,
        String observedState,
        String expectedState,
        String rootCause,
        RootCauseConfidence confidence,
        List<DiagnosticEvidence> evidence,
        String recommendedActionId,
        List<ResolutionAction> actions,
        boolean requiresUserConfirmation,
        Instant createdAt
) {

    public Diagnostic {
        Objects.requireNonNull(id, "diagnostic id must not be null");
        occurrenceId = occurrenceId == null || occurrenceId.isBlank()
                ? UUID.randomUUID().toString() : occurrenceId;
        category = category == null ? DiagnosticCategory.UNKNOWN : category;
        severity = severity == null ? DiagnosticSeverity.ERROR : severity;
        title = title == null ? "" : title;
        explanation = explanation == null ? "" : explanation;
        technicalDetails = technicalDetails == null ? "" : technicalDetails;
        component = component == null ? "" : component;
        observedState = observedState == null ? "" : observedState;
        expectedState = expectedState == null ? "" : expectedState;
        rootCause = rootCause == null ? "" : rootCause;
        confidence = confidence == null ? RootCauseConfidence.UNKNOWN : confidence;
        evidence = evidence == null ? List.of() : List.copyOf(evidence);
        actions = actions == null ? List.of() : List.copyOf(actions);
        recommendedActionId = recommendedActionId == null ? "" : recommendedActionId;
        createdAt = createdAt == null ? Instant.now() : createdAt;
    }

    /** The recommended action, when the diagnostic offers one. */
    public Optional<ResolutionAction> recommendedAction() {
        if (recommendedActionId.isBlank()) {
            return Optional.empty();
        }
        return actions.stream().filter(a -> a.id().equals(recommendedActionId)).findFirst();
    }

    /** Alternative actions (everything except the recommended one). */
    public List<ResolutionAction> alternativeActions() {
        return actions.stream().filter(a -> !a.id().equals(recommendedActionId)).toList();
    }

    /** Whether the root cause is established by direct evidence. */
    public boolean rootCauseConfirmed() {
        return confidence == RootCauseConfidence.CONFIRMED;
    }
}
