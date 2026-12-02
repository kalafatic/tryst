package eu.kalafatic.tryst.domain.diagnostics;

/** Risk of applying a proposed resolution. */
public enum ResolutionRisk {
    /** Read-only or trivially reversible; no user configuration is changed. */
    LOW,
    /** Reconverges caches/resources or changes a reversible selection. */
    MEDIUM,
    /** Changes persisted configuration or releases shared resources. */
    HIGH
}
