package eu.kalafatic.tryst.domain.diagnostics;

/**
 * Subsystem family a diagnostic belongs to. Categories group diagnostics across TRYST so
 * the same framework can serve AI connectivity, providers, models, inference, the
 * execution environment, harnesses, repositories, Git, sandboxes, task execution and
 * recovery, resources and build operations.
 */
public enum DiagnosticCategory {
    AI_PROVIDER,
    AI_MODEL,
    AI_INFERENCE,
    EXECUTION_ENVIRONMENT,
    HARNESS,
    REPOSITORY,
    GIT,
    SANDBOX,
    TASK_EXECUTION,
    TASK_RECOVERY,
    RESOURCES,
    BUILD,
    CONFIGURATION,
    UNKNOWN
}
