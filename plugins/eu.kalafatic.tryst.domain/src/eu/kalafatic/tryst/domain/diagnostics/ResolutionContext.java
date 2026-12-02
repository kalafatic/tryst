package eu.kalafatic.tryst.domain.diagnostics;

/** Context passed to a {@link ResolutionActionExecutor}. */
public record ResolutionContext(
        String operation,
        String taskId,
        String providerId,
        String modelId
) {
    public ResolutionContext {
        operation = operation == null ? "" : operation;
        taskId = taskId == null ? "" : taskId;
        providerId = providerId == null ? "" : providerId;
        modelId = modelId == null ? "" : modelId;
    }

    public static ResolutionContext of(String operation) {
        return new ResolutionContext(operation, "", "", "");
    }
}
