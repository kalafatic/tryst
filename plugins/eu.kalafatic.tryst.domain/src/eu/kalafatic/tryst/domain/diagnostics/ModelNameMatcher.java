package eu.kalafatic.tryst.domain.diagnostics;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Conservative model-name equivalence used only to propose a <em>cross-provider switch</em>
 * for the same model, never to substitute a model automatically.
 *
 * <p>Providers expose the same model under different identifiers (Ollama keeps
 * {@code hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M}, ENR normalizes it to
 * {@code Qwen-Qwen3-14B-GGUF:Q4_K_M}). A match requires an identical tag and at least two
 * significant shared name tokens, one of which is long enough to be distinctive. The
 * caller must still ask the user before changing the provider.</p>
 */
public final class ModelNameMatcher {

    private ModelNameMatcher() {
    }

    public static boolean isSameModel(String requested, String candidate) {
        if (requested == null || candidate == null
                || requested.isBlank() || candidate.isBlank()) {
            return false;
        }
        String left = requested.trim();
        String right = candidate.trim();
        if (left.equalsIgnoreCase(right)) {
            return true;
        }
        String leftTag = tag(left);
        String rightTag = tag(right);
        if (leftTag.isBlank() || !leftTag.equalsIgnoreCase(rightTag)) {
            return false;
        }
        Set<String> leftTokens = tokens(base(left));
        Set<String> rightTokens = tokens(base(right));
        int shared = 0;
        int longest = 0;
        for (String token : leftTokens) {
            if (token.length() >= 3 && rightTokens.contains(token)) {
                shared++;
                longest = Math.max(longest, token.length());
            }
        }
        return shared >= 2 && longest >= 5;
    }

    /** Model name before the version/tag separator. */
    private static String base(String identifier) {
        int colon = identifier.lastIndexOf(':');
        return colon > 0 ? identifier.substring(0, colon) : identifier;
    }

    /** Tag after the version separator (empty when the identifier has no tag). */
    private static String tag(String identifier) {
        int colon = identifier.lastIndexOf(':');
        return colon > 0 && colon < identifier.length() - 1
                ? identifier.substring(colon + 1) : "";
    }

    private static Set<String> tokens(String value) {
        Set<String> tokens = new LinkedHashSet<>();
        for (String token : value.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (!token.isBlank()) {
                tokens.add(token);
            }
        }
        return tokens;
    }
}
