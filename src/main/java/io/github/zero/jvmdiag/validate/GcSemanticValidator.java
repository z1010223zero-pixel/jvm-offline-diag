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
    private static final Set<String> REQUIRED_CHECKS = Set.of(
            "UNIQUE_INDEPENDENT_FILES", "UNIFIED_LOG_FORMAT", "SINGLE_G1_COLLECTOR", "PID_MATCH",
            "TIMESTAMP_OR_UPTIME_MONOTONIC", "NO_OVERLAPPING_STW_EVENTS", "TIME_WINDOW_WITHIN_LIMIT",
            "COMPLETE_GC_CYCLES");
    private final ObjectMapper mapper;

    public GcSemanticValidator(ObjectMapper mapper) { this.mapper = mapper; }

    public List<String> validate(GcReport r, int cap) {
        if (r == null) return List.of("Missing GC report");
        if (!GcReport.SCHEMA_VERSION.equals(r.schemaVersion()) || !GcReport.SOURCE_TYPE.equals(r.sourceType())
                || r.inputs() == null || r.evidence() == null || r.refusals() == null
                || r.confirmedFacts() == null || r.signals() == null || r.parseWarnings() == null)
            return List.of("Missing or invalid GC report fields");
        var errors = new ArrayList<String>();
        var lines = new HashMap<String, Integer>();
        for (var input : r.inputs()) {
            if (input == null) return List.of("Missing GC input");
            String id = input.sourceFileId();
            if (id == null || !id.matches("g[0-9]+") || lines.put(id, input.lineCount()) != null)
                errors.add("Invalid or duplicate source_file_id");
        }
        r.evidence().forEach((key, item) -> {
            if (item == null || key == null || !key.matches("ev-[a-z0-9-]+") || !key.equals(item.evidenceId())) {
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
            if (ref == null || ref.code() == null) return List.of("Invalid GC refusal");
            codes.add(ref.code());
            refs(r, ref.evidenceIds(), false, errors);
        }
        for (var f : r.confirmedFacts()) {
            if (f == null || f.code() == null) return List.of("Invalid GC fact");
            refs(r, f.evidenceIds(), true, errors);
            if (!FACTS.contains(f.code()) || (f.summary() + f.details()).toLowerCase(Locale.ROOT).contains("leak")) {
                errors.add("Unsupported confirmed fact");
            } else {
                checkFactBinding(r, f, errors);
            }
        }
        for (var s : r.signals()) {
            if (s == null) return List.of("Missing GC signal");
            refs(r, s.evidenceIds(), true, errors);
            if (!"SUSPECTED_SUSTAINED_GROWTH_REQUIRES_VERIFICATION".equals(s.code())
                    || s.details() == null || !Boolean.FALSE.equals(s.details().get("leak_confirmed"))) {
                errors.add("Invalid growth signal");
            } else {
                checkSignalBinding(r, s, errors);
            }
        }
        if (r.summary() != null) {
            var summary = r.summary();
            if (summary.series() == null || summary.gcCausesTop() == null
                    || summary.gcCausesTop().stream().anyMatch(Objects::isNull))
                return List.of("Missing GC summary lists");
            if (summary.completeEvents() < 0 || summary.incompleteEvents() < 0
                    || (long) summary.completeEvents() + summary.incompleteEvents() != summary.totalEventsParsed())
                errors.add("Invalid GC event counts");
            long groupedEvents = 0;
            var types = new HashSet<String>();
            for (var series : r.summary().series()) {
                if (series == null || series.gcEventType() == null) return List.of("Invalid GC series");
                if (series.eventCount() <= 0) errors.add("Invalid GC series count");
                groupedEvents += series.eventCount();
                refs(r, series.sampleEvidenceIds(), false, errors);
                if (invalid(series.pauseMsMin()) || invalid(series.pauseMsP50()) || invalid(series.pauseMsP95())
                        || invalid(series.pauseMsMax()) || invalid(series.pauseMsTotal())
                        || invalid(series.heapAfterMbFirst()) || invalid(series.heapAfterMbLast())
                        || invalid(series.heapAfterMbMax()) || invalid(series.heapCapacityMbMax())
                        || invalid(series.observationWindowMs()) || invalid(series.pauseShareOfWindow())
                        || series.pauseShareOfWindow() != null && (series.pauseShareOfWindow() > 1
                            || !series.isStwPause() || r.summary().nonGcPauseTimeRatio() == null))
                    errors.add("Invalid GC series metric");
                if (!"G1".equals(series.collector()) || !types.add(series.gcEventType()))
                    errors.add("Invalid or duplicate GC series");
                else if (series.sampleEvidenceIds() != null) {
                    for (var id : series.sampleEvidenceIds()) {
                        var ev = id == null ? null : r.evidence().get(id);
                        if (ev != null && !series.gcEventType().equals(ev.gcEventType()))
                            errors.add("Series sample evidence type mismatch");
                    }
                }
            }
            boolean analyzableG1 = r.comparability() != null
                    && "G1_ONLY".equals(r.comparability().collectorStatus())
                    && !"INCOMPARABLE".equals(r.comparability().status())
                    && summary.incompleteEvents() == 0
                    && !codes.contains("INPUT_LIMIT_EXCEEDED")
                    && !codes.contains("UNSUPPORTED_LOG_FORMAT")
                    && !r.inputs().isEmpty()
                    && r.inputs().stream().allMatch(i -> "UNIFIED_XLOG_GC".equals(i.detectedLogFormat()));
            if ((!summary.series().isEmpty() || (analyzableG1 && summary.completeEvents() > 0))
                    && groupedEvents != summary.completeEvents())
                errors.add("GC series counts disagree with complete events");
            Double ratio = r.summary().nonGcPauseTimeRatio();
            Double window = r.summary().observationWindowMs();
            if (invalid(window) || invalid(r.summary().stwPauseTotalMs()))
                errors.add("Invalid GC window or pause total");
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

    private static boolean invalid(Double value) {
        return value != null && (!Double.isFinite(value) || value < 0);
    }

    private static Integer exactNonNegativeInt(Object raw) {
        if (raw instanceof Integer i) return i >= 0 ? i : null;
        if (raw instanceof Short sh) return sh >= 0 ? sh.intValue() : null;
        if (raw instanceof Byte b) return b >= 0 ? b.intValue() : null;
        if (raw instanceof Long l) return (l >= 0L && l <= Integer.MAX_VALUE) ? l.intValue() : null;
        if (raw instanceof java.math.BigInteger bi) {
            return (bi.signum() >= 0 && bi.compareTo(java.math.BigInteger.valueOf(Integer.MAX_VALUE)) <= 0)
                    ? bi.intValue() : null;
        }
        return null;
    }

    private static void checkFactBinding(GcReport r, Finding f, List<String> errors) {
        Object rawGcId = f.details() == null ? null : f.details().get("gc_id");
        Integer expectedGcIdObj = exactNonNegativeInt(rawGcId);
        if (expectedGcIdObj == null) {
            errors.add("Confirmed fact gc_id must be an exact non-negative integer");
            return;
        }
        int expectedGcId = expectedGcIdObj;
        if (f.evidenceIds() == null) return;
        for (var id : f.evidenceIds()) {
            var ev = id == null ? null : r.evidence().get(id);
            if (ev == null) continue;
            if (ev.gcId() == null || ev.gcId().intValue() != expectedGcId) {
                errors.add("Confirmed fact gc_id mismatch with evidence");
                continue;
            }
            String excerpt = ev.excerpt() == null ? "" : ev.excerpt();
            String lower = excerpt.toLowerCase(Locale.ROOT);
            switch (f.code()) {
                case "JVM_REPORTED_FULL_GC" -> {
                    if (!"G1_FULL".equals(ev.gcEventType())
                            || !(excerpt.contains("Pause Full") || (r.redacted() && excerpt.contains("[REDACTED_SECRET]"))))
                        errors.add("Confirmed fact evidence type/excerpt mismatch for JVM_REPORTED_FULL_GC");
                }
                case "JVM_REPORTED_TO_SPACE_EXHAUSTED" -> {
                    if (!"TO_SPACE_EXHAUSTED".equals(ev.gcEventType())
                            || !(lower.contains("to-space exhausted") || (r.redacted() && excerpt.contains("[REDACTED_SECRET]"))))
                        errors.add("Confirmed fact evidence type/excerpt mismatch for JVM_REPORTED_TO_SPACE_EXHAUSTED");
                }
                case "JVM_REPORTED_EVACUATION_FAILURE" -> {
                    if (!"EVACUATION_FAILURE".equals(ev.gcEventType())
                            || !(lower.contains("evacuation failure") || (r.redacted() && excerpt.contains("[REDACTED_SECRET]"))))
                        errors.add("Confirmed fact evidence type/excerpt mismatch for JVM_REPORTED_EVACUATION_FAILURE");
                }
            }
        }
    }

    private static void checkSignalBinding(GcReport r, Finding s, List<String> errors) {
        for (String key : List.of("first_heap_after_mb", "last_heap_after_mb", "delta_mb", "delta_pct",
                "monotonic_step_ratio")) {
            if (!(s.details().get(key) instanceof Number n) || invalid(n.doubleValue())
                    || key.equals("monotonic_step_ratio") && n.doubleValue() > 1)
                errors.add("Invalid growth metric " + key);
        }
        Object rawType = s.details().get("gc_event_type");
        if (!(rawType instanceof String expectedType) || expectedType.isBlank()) {
            errors.add("Growth signal missing gc_event_type");
            return;
        }
        if (s.evidenceIds() == null) return;
        for (var id : s.evidenceIds()) {
            var ev = id == null ? null : r.evidence().get(id);
            if (ev != null && !expectedType.equals(ev.gcEventType()))
                errors.add("Growth signal evidence gc_event_type mismatch");
        }
    }

    private static void checkComparison(GcReport r, Set<String> codes, boolean findings, List<String> errors) {
        var c = r.comparability();
        if (c.status() == null || c.identityProvenance() == null || c.collectorStatus() == null) {
            errors.add("Missing GC comparability fields");
            return;
        }
        boolean failed = c.status().equals("INCOMPARABLE");
        String provenance = c.identityProvenance();
        boolean budgetCompact = r.budgetExceeded();
        boolean inputLimitRefusal = codes.contains("INPUT_LIMIT_EXCEEDED");
        boolean validLimitRefusal = inputLimitRefusal && !budgetCompact
                && "UNKNOWN".equals(c.collectorStatus())
                && !findings && r.evidence().isEmpty()
                && (c.checks() != null && c.checks().isEmpty())
                && (r.summary() == null || (r.summary().nonGcPauseTimeRatio() == null && r.summary().series().isEmpty()))
                && (("INCOMPARABLE".equals(c.status()) && "UNVERIFIED".equals(provenance) && codes.contains("INCOMPARABLE_LOGS"))
                    || (r.inputs().size() == 1 && "SINGLE_FILE".equals(c.status()) && "SINGLE_FILE".equals(provenance)
                        && !codes.contains("INCOMPARABLE_LOGS")));
        boolean completeUniqueChecks = false;
        if (c.checks() != null && c.checks().size() == REQUIRED_CHECKS.size()) {
            var seen = new HashSet<String>();
            for (var chk : c.checks()) {
                if (chk != null && chk.check() != null) seen.add(chk.check());
            }
            completeUniqueChecks = seen.equals(REQUIRED_CHECKS);
        }
        if (inputLimitRefusal && !budgetCompact && !validLimitRefusal) {
            errors.add("Invalid INPUT_LIMIT_EXCEEDED comparability state");
        }
        if (!budgetCompact && !validLimitRefusal && !completeUniqueChecks) {
            errors.add("Incomplete or duplicate comparability checks");
        }
        boolean valid = switch (c.status()) {
            case "SINGLE_FILE" -> r.inputs().size() == 1 && "SINGLE_FILE".equals(provenance);
            case "COMPARABLE" -> r.inputs().size() > 1 && !inputLimitRefusal
                    && (budgetCompact || (completeUniqueChecks && c.checks().stream().allMatch(Check::passed)))
                    && Set.of("EXPLICIT_PID_MATCH", "INFERRED_UPTIME_CONTINUITY").contains(provenance);
            case "INCOMPARABLE" -> "UNVERIFIED".equals(provenance);
            default -> false;
        };
        if (!valid || failed != codes.contains("INCOMPARABLE_LOGS")
                || failed && (findings || r.summary() != null && (r.summary().nonGcPauseTimeRatio() != null
                    || !r.summary().series().isEmpty())))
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
