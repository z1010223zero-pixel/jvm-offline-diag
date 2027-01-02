package io.github.zero.jvmdiag.bundle;

import com.fasterxml.jackson.databind.*;
import java.io.IOException;
import java.util.*;

public final class BundleSemanticValidator {
    private BundleSemanticValidator() {}

    private static void require(boolean ok) {
        if (!ok) throw new IllegalStateException("Invalid bundle report");
    }

    private static boolean exactInt(JsonNode value, int expected) {
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() == expected;
    }

    public static void validate(ObjectMapper mapper, JsonNode root, int cap) throws IOException {
        int bytes = BundleBudgetPruner.length(mapper, root);
        require(bytes <= cap && root.path("confirmed_facts").isArray() && root.get("confirmed_facts").isEmpty()
                && root.path("leak_confirmed").isBoolean() && !root.get("leak_confirmed").asBoolean());
        require(root.path("budget_exceeded").isBoolean() && root.path("redacted").isBoolean()
                && root.path("reports").isArray() && root.path("signals").isArray()
                && root.path("refusals").isArray());
        var codes = new HashSet<String>();
        for (var refusal : root.path("refusals")) {
            String code = refusal.path("code").asText();
            require(Set.of("CROSS_ARTIFACT_INCOMPARABLE", "BUDGET_EXCEEDED", "INSUFFICIENT_EVIDENCE").contains(code)
                    && refusal.path("evidence_ids").isArray() && refusal.get("evidence_ids").isEmpty() && codes.add(code));
        }
        String status = root.at("/comparability/status").asText();
        boolean blocked = status.equals("INCOMPARABLE");
        boolean linkable = status.equals("COMPARABLE") || status.equals("UNVERIFIED");
        require(blocked || linkable || status.equals("SINGLE_TYPE"));
        require(linkable || !codes.contains("INSUFFICIENT_EVIDENCE"));
        boolean compact = root.path("budget_exceeded").asBoolean();
        require(blocked == codes.contains("CROSS_ARTIFACT_INCOMPARABLE"));
        require(compact == codes.contains("BUDGET_EXCEEDED") && compact == root.path("reports").isEmpty());
        if (compact) {
            var summary = root.path("truncation_summary");
            require(root.get("signals").isEmpty()
                    && exactInt(summary.path("max_bytes"), cap)
                    && exactInt(summary.path("actual_bytes"), bytes)
                    && summary.path("pruned_sections").equals(mapper.createArrayNode().add("reports").add("signals")));
            return;
        }
        require(root.path("truncation_summary").isNull());
        var sources = new HashSet<String>();
        var kinds = new HashSet<String>();
        var eligible = new HashSet<String>();
        var owners = new HashMap<String, String>();
        var ownerReports = new HashMap<String, JsonNode>();
        for (var report : root.path("reports")) {
            String kind = report.path("source_type").asText();
            kinds.add(kind);
            require(root.path("redacted").equals(report.path("redacted")));
            require(blocked || status.equals("SINGLE_TYPE")
                    || !report.at("/comparability/status").asText().equals("INCOMPARABLE"));
            String prefix = switch (kind) {
                case "jstack" -> "d";
                case "gc" -> "g";
                case "histo" -> "h";
                case "flame" -> "f";
                default -> throw new IllegalStateException("Invalid artifact type");
            };
            var lines = new HashMap<String, Integer>();
            for (var input : report.path("inputs")) {
                String source = input.path("source_file_id").asText();
                require(source.matches(prefix + "[0-9]+") && sources.add(source));
                lines.put(source, input.path("line_count").asInt());
            }
            var index = report.path("evidence");
            require(index.isObject());
            index.fields().forEachRemaining(entry -> {
                var item = entry.getValue();
                String id = entry.getKey(), source = item.path("source_file_id").asText();
                require(id.equals(item.path("evidence_id").asText()) && id.startsWith("ev-" + source + "-")
                        && owners.putIfAbsent(id, kind) == null);
                ownerReports.put(id, report);
                var range = item.path("raw_line_range");
                require(range.size() == 2 && range.path(0).asInt() > 0
                        && range.path(1).asInt() >= range.path(0).asInt()
                        && range.path(1).asInt() <= lines.getOrDefault(source, -1));
            });
            checkReferences(report, index);
            if (BundleAnalyzer.observation(report) != null) eligible.add(kind);
        }
        require(status.equals("SINGLE_TYPE") == (kinds.size() == 1));
        require(codes.contains("INSUFFICIENT_EVIDENCE") == (linkable && eligible.size() < 2));
        require(root.path("signals").size() == (linkable && !codes.contains("INSUFFICIENT_EVIDENCE") ? 1 : 0));
        for (var signal : root.path("signals")) {
            require(signal.path("code").asText().equals(status.equals("COMPARABLE")
                    ? "CO_OBSERVED_ARTIFACTS" : "UNVERIFIED_CORRELATION"));
            var pair = new HashMap<String, String>();
            boolean matched = BundleAnalyzer.matchClass(root.get("reports"), pair);
            require(signal.path("basis").asText().equals(matched ? "SHARED_PROFILE_CLASS" : "ARTIFACT_SET"));
            var linked = new HashSet<String>();
            require(signal.path("evidence_ids").isArray());
            for (var id : signal.path("evidence_ids")) {
                String eid = id.asText();
                String owner = owners.get(eid);
                JsonNode ownerReport = ownerReports.get(eid);
                require(owner != null && ownerReport != null && linked.add(owner));
                require(BundleAnalyzer.observation(ownerReport) != null && isValidObservationAnchor(ownerReport, owner, eid));
                if (pair.containsKey(owner)) require(pair.get(owner).equals(eid));
            }
            require(linked.size() >= 2 && linked.equals(eligible));
        }
    }

    private static boolean isValidObservationAnchor(JsonNode report, String kind, String evidenceId) {
        return switch (kind) {
            case "gc" -> report.at("/summary/complete_events").asInt(0) > 0
                    && BundleAnalyzer.isGcEventEvidence(report, evidenceId);
            case "histo" -> containsEvidenceId(report.at("/summary/top_classes"), evidenceId);
            case "flame" -> containsEvidenceId(report.at("/summary/top_self"), evidenceId)
                    || containsEvidenceId(report.at("/summary/top_inclusive"), evidenceId);
            case "jstack" -> {
                int total = 0;
                var counts = report.at("/summary/total_threads_per_dump");
                if (counts.isObject()) {
                    var it = counts.elements();
                    while (it.hasNext()) total += it.next().asInt(0);
                }
                yield total > 0 && report.path("evidence").has(evidenceId);
            }
            default -> false;
        };
    }

    private static boolean containsEvidenceId(JsonNode arrayNode, String evidenceId) {
        if (!arrayNode.isArray()) return false;
        for (var item : arrayNode) {
            if (evidenceId.equals(item.path("evidence_id").asText())) return true;
        }
        return false;
    }

    private static void checkReferences(JsonNode node, JsonNode index) {
        if (node.isArray()) node.forEach(child -> checkReferences(child, index));
        if (!node.isObject()) return;
        node.fields().forEachRemaining(entry -> {
            String name = entry.getKey();
            var value = entry.getValue();
            if (name.endsWith("evidence_ids")) {
                require(value.isArray());
                for (var id : value) require(index.has(id.asText()));
            } else if (name.endsWith("evidence_id")) require(index.has(value.asText()));
            else checkReferences(value, index);
        });
    }
}
