package eu.kalafatic.tryst.domain.diagnostics;

/**
 * One observable fact supporting (or contradicting) a diagnosis. The evidence is what the
 * user sees in the "Evidence" section and what the AI explanation layer may reason about.
 *
 * @param label human-readable name of the observation
 * @param value the observed value (never a secret)
 * @param source where the observation came from (provider, catalog, resolver, monitor …)
 */
public record DiagnosticEvidence(String label, String value, String source) {

    public DiagnosticEvidence {
        label = label == null ? "" : label;
        value = value == null ? "" : value;
        source = source == null ? "" : source;
    }

    public static DiagnosticEvidence of(String label, String value, String source) {
        return new DiagnosticEvidence(label, value, source);
    }

    /** One display line, e.g. {@code Provider reachable: yes (ENR endpoint)}. */
    public String display() {
        return label + ": " + value + (source.isBlank() ? "" : " (" + source + ")");
    }
}
