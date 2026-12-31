package io.github.zero.jvmdiag.bundle;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public final class BundleBudgetPruner {
    private BundleBudgetPruner() {}

    static int length(ObjectMapper mapper, JsonNode root) throws IOException {
        return mapper.writeValueAsString(root).getBytes(StandardCharsets.UTF_8).length;
    }

    // A report and the links that depend on it are atomic. Never silently select
    // a subset of the requested incident or edit a child analyzer's findings.
    static void fit(ObjectMapper mapper, ObjectNode root, int cap) throws IOException {
        if (length(mapper, root) <= cap) return;
        root.put("budget_exceeded", true);
        root.putArray("reports");
        root.putArray("signals");
        BundleAnalyzer.refusal((ArrayNode) root.get("refusals"), "BUDGET_EXCEEDED");
        var summary = root.putObject("truncation_summary").put("max_bytes", cap).put("actual_bytes", 0);
        summary.putArray("pruned_sections").add("reports").add("signals");
        for (int i = 0; i < 8; i++) {
            int measured = length(mapper, root);
            if (measured > cap) throw new BudgetTooSmallException();
            if (measured == summary.get("actual_bytes").asInt()) return;
            summary.put("actual_bytes", measured);
        }
        throw new IllegalStateException("Bundle byte count did not converge");
    }

    public static final class BudgetTooSmallException extends IllegalArgumentException {
        BudgetTooSmallException() { super("--max-bytes cannot hold the minimal bundle refusal"); }
    }
}
