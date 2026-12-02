package eu.kalafatic.tryst.domain.diagnostics;

import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * Generic deterministic rules that make the framework reusable outside the AI subsystem:
 * repository/Git/harness/sandbox connectivity, build failures and resource exhaustion.
 *
 * <p>These rules deliberately avoid automated state changes: they explain the failure,
 * preserve the evidence and point the operator at the safe next step. Additional
 * subsystem-specific rules can be registered in the same {@link DiagnosticEngine}.</p>
 */
public final class GeneralDiagnosticRules {

    private GeneralDiagnosticRules() {
    }

    public static List<DiagnosticRule> all() {
        return List.of(new ConnectionFailureRule(), new BuildFailureRule(),
                new ResourceExhaustionRule());
    }

    /** Repository, Git, harness or sandbox connectivity failure. */
    static final class ConnectionFailureRule implements DiagnosticRule {

        private static final List<DiagnosticCategory> CATEGORIES = List.of(
                DiagnosticCategory.REPOSITORY, DiagnosticCategory.GIT,
                DiagnosticCategory.HARNESS, DiagnosticCategory.SANDBOX,
                DiagnosticCategory.TASK_EXECUTION, DiagnosticCategory.TASK_RECOVERY);

        @Override
        public String id() {
            return "CONNECTION_FAILURE";
        }

        @Override
        public int priority() {
            return 40;
        }

        @Override
        public boolean applies(DiagnosticRequest request) {
            if (!CATEGORIES.contains(request.category())) {
                return false;
            }
            String error = request.errorMessage().toLowerCase(Locale.ROOT);
            return error.contains("refused") || error.contains("unreachable")
                    || error.contains("timeout") || error.contains("timed out")
                    || error.contains("connection") || error.contains("not reachable")
                    || error.contains("network");
        }

        @Override
        public Diagnostic diagnose(DiagnosticRequest request) {
            List<DiagnosticEvidence> evidence = List.of(
                    DiagnosticEvidence.of("Component", request.component(), "request"),
                    DiagnosticEvidence.of("Operation", request.operation(), "request"),
                    DiagnosticEvidence.of("Reported error", request.errorMessage(), "operation"));
            List<ResolutionAction> actions = List.of(
                    ResolutionAction.of("retry", ResolutionActionType.RETRY_OPERATION,
                            "Retry the operation",
                            "Repeat the failed operation after the environment was checked.",
                            "The operation is attempted again.",
                            ResolutionRisk.LOW, false, java.util.Map.of()),
                    ResolutionAction.of("open-configuration",
                            ResolutionActionType.OPEN_CONFIGURATION,
                            "Review the component configuration",
                            "Check the endpoint, credentials and network access of "
                                    + request.component() + ".",
                            "The configuration problem can be corrected.",
                            ResolutionRisk.LOW, false, java.util.Map.of()));
            return new Diagnostic("CONNECTION_FAILURE", null, request.category(),
                    DiagnosticSeverity.ERROR,
                    "A required component could not be reached",
                    "The operation failed because " + request.component()
                            + " could not be reached (" + request.operation()
                            + "). The external service, network or credentials must be "
                            + "checked before retrying.",
                    request.technicalDetails(),
                    request.component(),
                    "error=" + request.errorMessage(),
                    "The component is reachable and the operation succeeds",
                    "A connection-level failure occurred while contacting the component",
                    RootCauseConfidence.PROBABLE,
                    evidence, "open-configuration", actions, false, Instant.now());
        }
    }

    /** Build or compilation failure. */
    static final class BuildFailureRule implements DiagnosticRule {

        @Override
        public String id() {
            return "BUILD_FAILURE";
        }

        @Override
        public int priority() {
            return 30;
        }

        @Override
        public boolean applies(DiagnosticRequest request) {
            return request.category() == DiagnosticCategory.BUILD
                    && !request.errorMessage().isBlank();
        }

        @Override
        public Diagnostic diagnose(DiagnosticRequest request) {
            List<DiagnosticEvidence> evidence = List.of(
                    DiagnosticEvidence.of("Component", request.component(), "request"),
                    DiagnosticEvidence.of("Build output", request.errorMessage(), "build"));
            List<ResolutionAction> actions = List.of(
                    ResolutionAction.of("retry", ResolutionActionType.RETRY_OPERATION,
                            "Re-run the build",
                            "Run the build again after the reported problem was corrected.",
                            "The build is re-executed.",
                            ResolutionRisk.LOW, false, java.util.Map.of()),
                    ResolutionAction.of("open-configuration",
                            ResolutionActionType.OPEN_CONFIGURATION,
                            "Review the build configuration",
                            "Inspect the build command and the reported compilation problem.",
                            "The build configuration can be corrected.",
                            ResolutionRisk.LOW, false, java.util.Map.of()));
            return new Diagnostic("BUILD_FAILURE", null, DiagnosticCategory.BUILD,
                    DiagnosticSeverity.ERROR,
                    "The build failed",
                    "TRYST could not complete the build step. The build output is preserved "
                            + "below; the failure must be corrected before continuing.",
                    request.technicalDetails() + "\n" + request.errorMessage(),
                    request.component(),
                    "build failed",
                    "build succeeds",
                    "Compilation or build tooling reported an error",
                    RootCauseConfidence.PROBABLE,
                    evidence, "retry", actions, false, Instant.now());
        }
    }

    /** CPU/RAM/GPU/VRAM exhaustion. */
    static final class ResourceExhaustionRule implements DiagnosticRule {

        @Override
        public String id() {
            return "RESOURCE_EXHAUSTION";
        }

        @Override
        public int priority() {
            return 35;
        }

        @Override
        public boolean applies(DiagnosticRequest request) {
            String error = request.errorMessage().toLowerCase(Locale.ROOT);
            return request.category() == DiagnosticCategory.RESOURCES
                    || error.contains("out of memory") || error.contains("vram")
                    || error.contains("gpu") || error.contains("insufficient memory");
        }

        @Override
        public Diagnostic diagnose(DiagnosticRequest request) {
            List<DiagnosticEvidence> evidence = List.of(
                    DiagnosticEvidence.of("Component", request.component(), "request"),
                    DiagnosticEvidence.of("Reported error", request.errorMessage(), "operation"));
            List<ResolutionAction> actions = List.of(
                    ResolutionAction.of("retry", ResolutionActionType.RETRY_OPERATION,
                            "Retry after releasing resources",
                            "Unload unused inference models or stop other workloads, then retry.",
                            "The operation is retried with more available memory.",
                            ResolutionRisk.LOW, false, java.util.Map.of()),
                    ResolutionAction.of("open-configuration",
                            ResolutionActionType.OPEN_CONFIGURATION,
                            "Reduce the resource footprint",
                            "Lower the context size, batch size or model size in the AI "
                                    + "Environment, or switch to a smaller model.",
                            "The operation fits available memory.",
                            ResolutionRisk.MEDIUM, false, java.util.Map.of()));
            return new Diagnostic("RESOURCE_EXHAUSTION", null, DiagnosticCategory.RESOURCES,
                    DiagnosticSeverity.ERROR,
                    "The system ran out of resources",
                    "The operation failed because the available CPU/RAM/GPU memory was "
                            + "insufficient. No automated resource action is applied: "
                            + "releasing memory or reducing the workload is a deliberate "
                            + "operator decision.",
                    request.technicalDetails(),
                    request.component(),
                    "error=" + request.errorMessage(),
                    "Sufficient memory and compute resources for the operation",
                    "A resource exhaustion condition was reported",
                    RootCauseConfidence.PROBABLE,
                    evidence, "retry", actions, false, Instant.now());
        }
    }
}
