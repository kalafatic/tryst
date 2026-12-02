package eu.kalafatic.tryst.domain.diagnostics;

/**
 * Lifecycle of one diagnostic occurrence from detection to verified resolution.
 * The UI must render the actual state — never a fabricated success.
 */
public enum DiagnosticStatus {
    /** Problem detected, waiting for the operator to review the proposed solutions. */
    DETECTED,
    /** A solution requires explicit approval and is waiting for it. */
    AWAITING_APPROVAL,
    /** A solution is being applied. */
    APPLYING,
    /** The solution was applied and the operation is being re-verified. */
    VERIFYING,
    /** Re-verification proved the problem is resolved. */
    RESOLVED,
    /** The solution was applied but verification failed, or the action failed. */
    UNRESOLVED,
    /** The problem disappeared on its own (verified without an action). */
    NO_LONGER_PRESENT
}
