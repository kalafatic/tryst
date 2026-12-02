package eu.kalafatic.tryst.domain.diagnostics;

/**
 * Performs a {@link ResolutionAction}. Executors are separate from the diagnostic rules:
 * rules only describe what may be done, executors perform it, and the caller verifies the
 * outcome by re-running the failed operation. No executor may silently change global
 * configuration: state-changing actions are declared with
 * {@link ResolutionAction#requiresConfirmation()} and must be approved by the user first.
 */
public interface ResolutionActionExecutor {

    boolean supports(ResolutionActionType type);

    ResolutionResult execute(ResolutionAction action, ResolutionContext context);
}
