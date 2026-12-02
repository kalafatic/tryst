package eu.kalafatic.tryst.domain.diagnostics;

import java.time.Instant;

/**
 * Persisted diagnostic occurrence and its resolution history. Immutable per update: the
 * service writes a new record when the status or the history changes.
 */
public record DiagnosticRecord(
        String occurrenceId,
        String diagnosticId,
        String taskId,
        String operation,
        DiagnosticCategory category,
        DiagnosticSeverity severity,
        String title,
        String explanation,
        String rootCause,
        RootCauseConfidence confidence,
        DiagnosticStatus status,
        String evidenceText,
        String recommendedAction,
        String historyText,
        Instant createdAt,
        Instant updatedAt
) {
    public DiagnosticRecord {
        occurrenceId = occurrenceId == null ? "" : occurrenceId;
        diagnosticId = diagnosticId == null ? "" : diagnosticId;
        taskId = taskId == null ? "" : taskId;
        operation = operation == null ? "" : operation;
        category = category == null ? DiagnosticCategory.UNKNOWN : category;
        severity = severity == null ? DiagnosticSeverity.ERROR : severity;
        title = title == null ? "" : title;
        explanation = explanation == null ? "" : explanation;
        rootCause = rootCause == null ? "" : rootCause;
        confidence = confidence == null ? RootCauseConfidence.UNKNOWN : confidence;
        status = status == null ? DiagnosticStatus.DETECTED : status;
        evidenceText = evidenceText == null ? "" : evidenceText;
        recommendedAction = recommendedAction == null ? "" : recommendedAction;
        historyText = historyText == null ? "" : historyText;
        createdAt = createdAt == null ? Instant.now() : createdAt;
        updatedAt = updatedAt == null ? createdAt : updatedAt;
    }

    public DiagnosticRecord withStatus(DiagnosticStatus newStatus, String note) {
        String entry = updatedAt + " " + newStatus.name()
                + (note == null || note.isBlank() ? "" : " — " + note);
        String history = historyText.isBlank() ? entry : historyText + "\n" + entry;
        return new DiagnosticRecord(occurrenceId, diagnosticId, taskId, operation, category,
                severity, title, explanation, rootCause, confidence, newStatus, evidenceText,
                recommendedAction, history, createdAt, Instant.now());
    }
}
