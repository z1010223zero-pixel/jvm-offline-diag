package io.github.zero.jvmdiag.gc;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.model.GcReport;
import io.github.zero.jvmdiag.model.GcReport.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

public final class GcBudgetPruner {
    public static final int DEFAULT_MAX_BYTES = 12_288;
    private final ObjectMapper mapper;

    public GcBudgetPruner(ObjectMapper mapper) { this.mapper = mapper; }

    public int utf8Length(GcReport report) throws JsonProcessingException {
        return mapper.writeValueAsString(report).getBytes(StandardCharsets.UTF_8).length;
    }

    public GcReport enforceBudget(GcReport r, int cap) throws JsonProcessingException {
        // Every retained fact requires at least its code, summary, details and evidence_ids.
        // Avoid allocating a potentially enormous serialized string for a log of repeated Full GCs.
        if (r.confirmedFacts().size() <= cap / 64 && utf8Length(r) <= cap) return r;
        var removed = new ArrayList<String>();
        if (!r.summary().gcCausesTop().isEmpty()) {
            removed.add("summary.gc_causes_top");
            var candidate = fit(r, cap, removed, r.summary().prune(false), r.evidence());
            if (candidate != null) return candidate;
        }
        var pinned = new HashSet<String>();
        r.confirmedFacts().forEach(f -> pinned.addAll(f.evidenceIds()));
        r.signals().forEach(f -> pinned.addAll(f.evidenceIds()));
        r.refusals().forEach(f -> pinned.addAll(f.evidenceIds()));
        var kept = new LinkedHashMap<>(r.evidence());
        kept.keySet().retainAll(pinned);
        removed.add("summary.series.sample_evidence_ids");
        if (kept.size() < r.evidence().size()) removed.add("evidence.unreferenced");
        var candidate = fit(r, cap, removed, r.summary().prune(true), kept);
        if (candidate != null) return candidate;

        // Withhold the whole analysis. Preserve input provenance and prior refusal codes if possible.
        var c = r.comparability();
        var compact = new Comparability(c.status(), c.collectorStatus(), c.identityProvenance(), List.of(), null);
        var budget = new Refusal("BUDGET_EXCEEDED", "Increase --max-bytes");
        var refusals = new ArrayList<Refusal>();
        for (var old : r.refusals()) refusals.add(new Refusal(old.code(), old.reason()));
        refusals.add(budget);
        var report = compact(r.redacted(), r.inputs(), compact, refusals);
        candidate = fit(report, cap, List.of("analysis"), null, Map.of());
        if (candidate != null) return candidate;
        // Even the metadata alone can exceed the cap for a long list of rotations.
        report = compact(r.redacted(), List.of(), null, List.of(budget));
        candidate = fit(report, cap, List.of("analysis", "metadata"), null, Map.of());
        if (candidate == null) throw new BudgetTooSmallException();
        return candidate;
    }

    public static final class BudgetTooSmallException extends IllegalArgumentException {
        BudgetTooSmallException() { super("--max-bytes cannot hold the minimal GC refusal"); }
    }

    private GcReport compact(boolean redact, List<InputFileMeta> inputs, Comparability c, List<Refusal> refusals) {
        return new GcReport(GcReport.SCHEMA_VERSION, GcReport.TOOL_VERSION, GcReport.SOURCE_TYPE,
                redact, true, null, inputs, c, List.of(), List.of(), refusals, null, Map.of(), List.of());
    }

    private GcReport fit(GcReport r, int cap, List<String> removed, Summary summary,
                         Map<String, EvidenceItem> evidence) throws JsonProcessingException {
        if (r.confirmedFacts().size() > cap / 64) return null;
        int actual = 0;
        for (int i = 0; i < 8; i++) {
            var candidate = new GcReport(r.schemaVersion(), r.toolVersion(), r.sourceType(), r.redacted(),
                    r.budgetExceeded(), new TruncationSummary(cap, actual, List.copyOf(removed)), r.inputs(),
                    r.comparability(), r.confirmedFacts(), r.signals(), r.refusals(), summary, evidence, r.parseWarnings());
            int measured = utf8Length(candidate);
            if (measured > cap) return null;
            if (measured == actual) return candidate;
            actual = measured;
        }
        throw new IllegalStateException("GC actual_bytes did not converge");
    }
}
