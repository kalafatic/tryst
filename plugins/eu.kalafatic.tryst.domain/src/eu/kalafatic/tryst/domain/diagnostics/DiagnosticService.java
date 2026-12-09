package eu.kalafatic.tryst.domain.diagnostics;

import eu.kalafatic.tryst.core.log.TrystLog;
import eu.kalafatic.tryst.domain.repository.DiagnosticRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Unified diagnostic and resolution service.
 *
 * <p>Responsibilities, in order:</p>
 * <ol>
 *   <li>run the deterministic diagnostic engine over the observed facts;</li>
 *   <li>persist the diagnosis and its lifecycle (detected → awaiting approval → applying →
 *       verifying → resolved/unresolved) when a repository is wired;</li>
 *   <li>execute a user-approved resolution action through the registered executors —
 *       never implicitly, never silently.</li>
 * </ol>
 *
 * <p>The service is intentionally independent of the UI and of the availability of an AI
 * provider: deterministic diagnostics must work even when the service being diagnosed is
 * down.</p>
 */
public class DiagnosticService {

    private final DiagnosticEngine engine;
    private final DiagnosticRepository repository;
    private final List<ResolutionActionExecutor> executors;

    public DiagnosticService(DiagnosticEngine engine, DiagnosticRepository repository,
            List<ResolutionActionExecutor> executors) {
        this.engine = engine == null ? new DiagnosticEngine(List.of()) : engine;
        this.repository = repository;
        this.executors = executors == null ? List.of() : List.copyOf(executors);
    }

    public DiagnosticEngine engine() {
        return engine;
    }

    /** Diagnoses a request without persisting anything. */
    public Diagnostic diagnose(DiagnosticRequest request) {
        return engine.diagnose(request);
    }

    /** Diagnoses a request and records the occurrence when persistence is available. */
    public Diagnostic diagnoseAndRecord(DiagnosticRequest request, String taskId) {
        Diagnostic diagnostic = diagnose(request);
        record(diagnostic, taskId, request != null ? request.operation() : "",
                DiagnosticStatus.DETECTED);
        return diagnostic;
    }

    /** Persists a diagnostic occurrence. Best-effort: persistence never breaks diagnosis. */
    public Optional<DiagnosticRecord> record(Diagnostic diagnostic, String taskId,
            String operation, DiagnosticStatus status) {
        if (diagnostic == null) {
            return Optional.empty();
        }
        DiagnosticRecord record = new DiagnosticRecord(
                diagnostic.occurrenceId(),
                diagnostic.id(),
                taskId,
                operation,
                diagnostic.category(),
                diagnostic.severity(),
                diagnostic.title(),
                diagnostic.explanation(),
                diagnostic.rootCause(),
                diagnostic.confidence(),
                status == null ? DiagnosticStatus.DETECTED : status,
                evidenceText(diagnostic),
                diagnostic.recommendedActionId(),
                "",
                diagnostic.createdAt(),
                Instant.now());
        if (repository != null) {
            try {
                repository.save(record);
            } catch (Exception e) {
                TrystLog.warn(DiagnosticService.class,
                        "Could not persist diagnostic " + diagnostic.id() + ": " + e.getMessage());
            }
        }
        return Optional.of(record);
    }

    /** Updates the lifecycle status and appends the transition to the action history. */
    public void updateStatus(String occurrenceId, DiagnosticStatus status, String note) {
        if (repository == null || occurrenceId == null || occurrenceId.isBlank()) {
            return;
        }
        try {
            repository.updateStatus(occurrenceId, status, note, Instant.now());
        } catch (Exception e) {
            TrystLog.warn(DiagnosticService.class,
                    "Could not update diagnostic status " + occurrenceId + ": " + e.getMessage());
        }
    }

    public Optional<DiagnosticRecord> find(String occurrenceId) {
        if (repository == null || occurrenceId == null || occurrenceId.isBlank()) {
            return Optional.empty();
        }
        try {
            return repository.find(occurrenceId);
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public List<DiagnosticRecord> recent(int limit) {
        if (repository == null) {
            return List.of();
        }
        try {
            return repository.recent(limit);
        } catch (Exception e) {
            return List.of();
        }
    }

    public List<DiagnosticRecord> historyForTask(String taskId, int limit) {
        if (repository == null || taskId == null || taskId.isBlank()) {
            return List.of();
        }
        try {
            return repository.findByTaskId(taskId, limit);
        } catch (Exception e) {
            return List.of();
        }
    }

    /** Executes a user-approved resolution action through the registered executors. */
    public ResolutionResult execute(ResolutionAction action, ResolutionContext context) {
        if (action == null) {
            return ResolutionResult.failure("No resolution action was supplied.", "");
        }
        Optional<ResolutionActionExecutor> executor = executors.stream()
                .filter(e -> e.supports(action.type()))
                .findFirst();
        if (executor.isEmpty()) {
            return ResolutionResult.failure(
                    "No executor is registered for action type " + action.type() + ".", "");
        }
        try {
            ResolutionResult result = executor.get().execute(action, context);
            return result == null
                    ? ResolutionResult.failure("The executor returned no result.", "")
                    : result;
        } catch (Exception e) {
            TrystLog.error(DiagnosticService.class,
                    "Resolution executor failed for action " + action.id() + ": " + e.getMessage(), e);
            Throwable cause = e;
            while ((cause instanceof java.util.concurrent.ExecutionException
                    || cause instanceof java.util.concurrent.CompletionException)
                    && cause.getCause() != null) {
                cause = cause.getCause();
            }
            String message = cause.getMessage() != null && !cause.getMessage().isBlank()
                    ? cause.getMessage() : cause.getClass().getSimpleName();
            return ResolutionResult.failure(message, cause.toString());
        }
    }

    /** Whether a resolution action requires explicit user approval before execution. */
    public static boolean requiresApproval(ResolutionAction action) {
        return action != null && (action.requiresConfirmation()
                || action.risk() == ResolutionRisk.HIGH);
    }

    private static String evidenceText(Diagnostic diagnostic) {
        StringBuilder sb = new StringBuilder();
        for (DiagnosticEvidence evidence : diagnostic.evidence()) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(evidence.display());
        }
        return sb.toString();
    }
}
