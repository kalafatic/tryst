package eu.kalafatic.tryst.domain.diagnostics;

import java.util.Map;
import java.util.Objects;

/**
 * A proposed resolution for a diagnostic. Actions are declarative: the diagnostic rules
 * describe WHAT can be done, the {@link ResolutionActionExecutor} performs it, and the
 * caller verifies the outcome.
 *
 * @param id                 stable identifier within the diagnostic
 * @param type               executable action type
 * @param title              short user-facing label
 * @param description        what the action does
 * @param expectedEffect     what the user should observe afterwards
 * @param risk               risk classification
 * @param requiredPermission permission required to apply the action (empty = none)
 * @param requiresConfirmation whether explicit user approval is mandatory
 * @param parameters         action parameters (provider id, model id, …)
 */
public record ResolutionAction(
        String id,
        ResolutionActionType type,
        String title,
        String description,
        String expectedEffect,
        ResolutionRisk risk,
        String requiredPermission,
        boolean requiresConfirmation,
        Map<String, String> parameters
) {
    public ResolutionAction {
        Objects.requireNonNull(id, "action id must not be null");
        Objects.requireNonNull(type, "action type must not be null");
        title = title == null ? "" : title;
        description = description == null ? "" : description;
        expectedEffect = expectedEffect == null ? "" : expectedEffect;
        risk = risk == null ? ResolutionRisk.LOW : risk;
        requiredPermission = requiredPermission == null ? "" : requiredPermission;
        parameters = parameters == null ? Map.of() : Map.copyOf(parameters);
    }

    public static ResolutionAction of(String id, ResolutionActionType type, String title,
            String description, String expectedEffect, ResolutionRisk risk,
            boolean requiresConfirmation) {
        return new ResolutionAction(id, type, title, description, expectedEffect, risk,
                "", requiresConfirmation, Map.of());
    }

    public static ResolutionAction of(String id, ResolutionActionType type, String title,
            String description, String expectedEffect, ResolutionRisk risk,
            boolean requiresConfirmation, Map<String, String> parameters) {
        return new ResolutionAction(id, type, title, description, expectedEffect, risk,
                "", requiresConfirmation, parameters);
    }

    public String parameter(String key) {
        return parameters.getOrDefault(key, "");
    }
}
