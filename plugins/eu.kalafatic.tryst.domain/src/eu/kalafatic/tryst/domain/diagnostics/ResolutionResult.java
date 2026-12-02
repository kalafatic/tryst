package eu.kalafatic.tryst.domain.diagnostics;

/**
 * Outcome of applying a resolution action.
 *
 * @param success              whether the action itself succeeded
 * @param performed            whether the action performed an automated change (false for
 *                             actions the user must complete manually, e.g. opening a page)
 * @param requiresVerification whether the failed operation should be re-run to prove the fix
 * @param message              user-facing outcome message
 * @param details              technical details (never secrets)
 */
public record ResolutionResult(
        boolean success,
        boolean performed,
        boolean requiresVerification,
        String message,
        String details
) {
    public ResolutionResult {
        message = message == null ? "" : message;
        details = details == null ? "" : details;
    }

    public static ResolutionResult performedSuccess(String message, String details) {
        return new ResolutionResult(true, true, true, message, details);
    }

    public static ResolutionResult manual(String message) {
        return new ResolutionResult(true, false, false, message, "");
    }

    public static ResolutionResult failure(String message, String details) {
        return new ResolutionResult(false, true, false, message, details);
    }
}
