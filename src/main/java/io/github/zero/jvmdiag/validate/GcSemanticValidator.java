package io.github.zero.jvmdiag.validate;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.model.GcReport;
import io.github.zero.jvmdiag.model.GcReport.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

public final class GcSemanticValidator {
    private static final Set<String> FACTS = Set.of("JVM_REPORTED_FULL_GC",
            "JVM_REPORTED_TO_SPACE_EXHAUSTED", "JVM_REPORTED_EVACUATION_FAILURE");
    private final ObjectMapper mapper;

    public GcSemanticValidator(ObjectMapper mapper) { this.mapper = mapper; }

    public List<String> validate(GcReport r, int cap) {
        if (r == null) return List.of("Missing GC report");
        var errors = new ArrayList<String>();
        var lines = new HashMap<String, Integer>();
        for (var input : r.inputs()) {
            String id = input.sourceFileId();
            if (id == null || !id.matches("g[0-9]+") || lines.put(id, input.lineCount()) != null)
                errors.add("Invalid or duplicate source_file_id");
        }
        r.evidence().forEach((key, item) -> {
            if (item == null || !key.matches("ev-[a-z0-9-]+") || !key.equals(item.evidenceId())) {
                errors.add("Invalid evidence_id");
                return;
            }
            var range = item.rawLineRange();
            var count = lines.get(item.sourceFileId());
            if (count == null) errors.add("Unknown source_file_id");
            else if (range == null || range.size() != 2 || range.get(0) == null || range.get(1) == null
                    || range.get(0) < 1 || range.get(0) > range.get(1) || range.get(1) > count)
                errors.add("Invalid raw_line_range");
        });
        var codes = new HashSet<String>();
        for (var ref : r.refusals()) {
            codes.add(ref.code());
            refs(r, ref.evidenceIds(), false, errors);
        }
        for (var f : r.confirmedFacts()) {
            refs(r, f.evidenceIds(), true, errors);
            if (!FACTS.contains(f.code()) || (f.summary() + f.details()).toLowerCase(Locale.ROOT).contains("leak"))
                errors.add("Unsupported confirmed fact");
        }
        for (var s : r.signals()) {
            refs(r, s.evidenceIds(), true, errors);
            if (!"SUSPECTED_SUSTAINED_GROWTH_REQUIRES_VERIFICATION".equals(s.code())
                    || !Boolean.FALSE.equals(s.details().get("leak_confirmed")))
                errors.add("Invalid growth signal");
        }
        if (r.summary() != null) {
            var types = new HashSet<String>();
            for (var series : r.summary().series()) {
                refs(r, series.sampleEvidenceIds(), false, errors);
                if (!"G1".equals(series.collector()) || !types.add(series.gcEventType()))
                    errors.add("Invalid or duplicate GC series");
            }
            Double ratio = r.summary().nonGcPauseTimeRatio();
            Double window = r.summary().observationWindowMs();
            if (ratio != null && (!Double.isFinite(ratio) || ratio < 0 || ratio > 1 || window == null
                    || window <= 0 || r.summary().completeEvents() == 1 || r.summary().incompleteEvents() > 0))
                errors.add("Unverifiable window ratio");
            if ((r.summary().nonGcPauseTimeRatio() != null) != "VALID".equals(r.summary().windowStatus()))
                errors.add("Invalid window ratio");
            if (r.summary().incompleteEvents() > 0 && !codes.contains("TRUNCATED_LOG"))
                errors.add("Missing TRUNCATED_LOG");
        }
        boolean findings = !r.signals().isEmpty() || !r.confirmedFacts().isEmpty();
        if (r.budgetExceeded() != codes.contains("BUDGET_EXCEEDED")
                || r.budgetExceeded() != (r.summary() == null)) errors.add("Invalid budget refusal");
        if ((r.budgetExceeded() || codes.contains("INPUT_LIMIT_EXCEEDED")) && (findings || !r.evidence().isEmpty()))
            errors.add("Limit refusal with evidence or conclusions");
        if (r.budgetExceeded() && r.truncationSummary() == null) errors.add("Missing truncation_summary");
        if (r.comparability() == null || r.inputs().isEmpty()) {
            if (!r.budgetExceeded() || r.comparability() != null || !r.inputs().isEmpty())
                errors.add("Missing inputs or comparability");
        } else checkComparison(r, codes, findings, errors);
        try {
            int size = mapper.writeValueAsString(r).getBytes(StandardCharsets.UTF_8).length;
            if (size > cap) errors.add("Serialized UTF-8 exceeds max_bytes");
            var t = r.truncationSummary();
            if (t != null && (t.actualBytes() != size || t.maxBytes() != cap))
                errors.add("Incorrect actual_bytes or max_bytes");
        } catch (JsonProcessingException e) {
            errors.add("GC serialization failed");
        }
        return errors;
    }

    private static void checkComparison(GcReport r, Set<String> codes, boolean findings, List<String> errors) {
        var c = r.comparability();
        boolean failed = c.status().equals("INCOMPARABLE");
        String provenance = c.identityProvenance();
        boolean valid = switch (c.status()) {
            case "SINGLE_FILE" -> r.inputs().size() == 1 && "SINGLE_FILE".equals(provenance);
            case "COMPARABLE" -> r.inputs().size() > 1 && c.checks().stream().allMatch(Check::passed)
                    && Set.of("EXPLICIT_PID_MATCH", "INFERRED_UPTIME_CONTINUITY").contains(provenance);
            case "INCOMPARABLE" -> "UNVERIFIED".equals(provenance);
            default -> false;
        };
        if (!valid || failed != codes.contains("INCOMPARABLE_LOGS")
                || failed && r.summary() != null && r.summary().nonGcPauseTimeRatio() != null)
            errors.add("Inconsistent comparability");
        boolean g1 = c.collectorStatus().equals("G1_ONLY");
        if (c.collectorStatus().equals("NON_G1") != codes.contains("UNSUPPORTED_COLLECTOR")
                || c.collectorStatus().equals("MIXED_COLLECTORS") != codes.contains("MIXED_COLLECTORS")
                || !g1 && (codes.isEmpty() || findings || r.summary() != null && !r.summary().series().isEmpty())
                || "UNKNOWN".equals(c.collectorStatus()) && Collections.disjoint(codes, Set.of(
                        "UNSUPPORTED_LOG_FORMAT", "INPUT_LIMIT_EXCEEDED", "INSUFFICIENT_EVIDENCE",
                        "INCOMPARABLE_LOGS", "BUDGET_EXCEEDED"))
                || codes.contains("UNSUPPORTED_LOG_FORMAT") && findings
                || g1 && r.inputs().stream().anyMatch(i -> !"G1".equals(i.detectedCollector())))
            errors.add("Inconsistent collector refusal");
        if (!r.signals().isEmpty() && (failed || !g1 || codes.contains("TRUNCATED_LOG")
                || codes.contains("UNSUPPORTED_LOG_FORMAT") || r.summary() == null
                || r.summary().nonGcPauseTimeRatio() == null)) errors.add("Forbidden growth signal");
    }

    private static void refs(GcReport r, List<String> ids, boolean required, List<String> errors) {
        if (ids == null || required && ids.isEmpty()) errors.add("Missing evidence_ids");
        else for (var id : ids) {
            if (id == null || !r.evidence().containsKey(id)) errors.add("Dangling evidence_id");
        }
    }
}
