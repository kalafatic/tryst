package eu.kalafatic.tryst.domain.diagnostics;

/**
 * Types of resolution actions the framework can propose and (when authorized) execute.
 * Diagnosis stays independent of execution: rules only reference these types; the actual
 * effect is performed by a registered {@link ResolutionActionExecutor}.
 */
public enum ResolutionActionType {
    /** Select one of the resolved provider's available models. */
    SELECT_MODEL,
    /** Switch the execution environment to another provider (with a compatible model). */
    SWITCH_PROVIDER,
    /** Re-discover the provider's model catalog. */
    REFRESH_CATALOG,
    /** Load a model into a provider that requires explicit loading (ENR). */
    LOAD_MODEL,
    /** Probe the provider endpoint without changing any configuration. */
    VERIFY_ENDPOINT,
    /** Re-run the failed operation after the environment or configuration changed. */
    RETRY_OPERATION,
    /** Open the relevant configuration surface for manual correction. */
    OPEN_CONFIGURATION,
    /** No automated action is available; the user must act manually. */
    MANUAL_ACTION
}
