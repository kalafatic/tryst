package eu.kalafatic.tryst.domain.diagnostics;

/**
 * Strength of the evidence behind a diagnosed root cause. An assumption must never be
 * presented as an established fact: rules that only observe a symptom report
 * {@link #PROBABLE} or {@link #UNKNOWN}.
 */
public enum RootCauseConfidence {
    /** Proven by direct, positive evidence (for example the provider's own error code). */
    CONFIRMED,
    /** Strongly indicated by the evidence but not directly proven. */
    PROBABLE,
    /** No reliable cause could be established; the evidence is insufficient. */
    UNKNOWN
}
