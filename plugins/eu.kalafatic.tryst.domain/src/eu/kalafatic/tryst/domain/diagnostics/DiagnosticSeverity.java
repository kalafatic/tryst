package eu.kalafatic.tryst.domain.diagnostics;

/** Impact of a diagnosed condition on TRYST operation. */
public enum DiagnosticSeverity {
    /** Informational observation; the operation can continue. */
    INFO,
    /** The operation is degraded but may still work partially. */
    WARNING,
    /** The operation failed; the user must act. */
    ERROR,
    /** A required capability of the platform is unavailable. */
    CRITICAL
}
