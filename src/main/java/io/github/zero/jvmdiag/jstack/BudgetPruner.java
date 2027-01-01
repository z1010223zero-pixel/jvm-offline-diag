package io.github.zero.jvmdiag.jstack;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.model.JstackReport;
import io.github.zero.jvmdiag.model.JstackReport.ConfirmedFact;
import io.github.zero.jvmdiag.model.JstackReport.EvidenceItem;
import io.github.zero.jvmdiag.model.JstackReport.LockContentionItem;
import io.github.zero.jvmdiag.model.JstackReport.Refusal;
import io.github.zero.jvmdiag.model.JstackReport.Signal;
import io.github.zero.jvmdiag.model.JstackReport.Summary;
import io.github.zero.jvmdiag.model.JstackReport.TruncationSummary;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Item-level UTF-8 budget pruner (DOT-003).
 * Never truncates mid-string and never drops evidence still referenced by findings.
 * Uses bounded fixed-point convergence so truncation_summary.actual_bytes always equals
 * the final serialized UTF-8 byte length, including across decimal digit-count boundaries.
 * If the report cannot fit within maxBytes without dropping pinned evidence, switches
 * to compact BUDGET_EXCEEDED mode (withholding conclusions so evidence closure holds).
 */
public final class BudgetPruner {
    public static final class BudgetTooSmallException extends IllegalArgumentException {
        BudgetTooSmallException(String message) { super(message); }
    }


    public static final int DEFAULT_MAX_BYTES = 12_288;
    private static final int MAX_FIXED_POINT_ITERS = 8;

    private final ObjectMapper mapper;

    public BudgetPruner(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public JstackReport enforceBudget(JstackReport report, int maxBytes) throws JsonProcessingException {
        int currentBytes = utf8Length(report);
        if (currentBytes <= maxBytes) {
            return report;
        }

        List<String> pruned = new ArrayList<>();
        Summary s = report.summary();
        List<LockContentionItem> lockTop = s.lockContentionTop();
        var threadPools = s.threadPools();

        // Pass 1: prune optional summary.thread_pools (unreferenced)
        if (!threadPools.isEmpty()) {
            threadPools = List.of();
            pruned.add("summary.thread_pools");
        }
        JstackReport candidate = rebuildWithSummary(report, threadPools, lockTop, report.evidence(), false,
                new TruncationSummary(maxBytes, 0, pruned));
        candidate = updateActualBytes(candidate, maxBytes, pruned);
        if (utf8Length(candidate) <= maxBytes) {
            return candidate;
        }

        // Pass 2: prune optional summary.lock_contention_top and unreferenced evidence
        if (!lockTop.isEmpty()) {
            lockTop = List.of();
            pruned.add("summary.lock_contention_top");
        }
        Map<String, EvidenceItem> pinnedEvidence = retainPinnedEvidence(
                report.evidence(), report.confirmedFacts(), report.signals(), report.refusals(), lockTop);
        if (pinnedEvidence.size() < report.evidence().size()) {
            pruned.add("evidence.unreferenced");
        }
        candidate = rebuildWithSummary(report, threadPools, lockTop, pinnedEvidence, false,
                new TruncationSummary(maxBytes, 0, pruned));
        candidate = updateActualBytes(candidate, maxBytes, pruned);
        if (utf8Length(candidate) <= maxBytes) {
            return candidate;
        }

        // Pass 3: compact BUDGET_EXCEEDED mode — withhold conclusions rather than dropping pinned evidence
        pruned.add("confirmed_facts");
        pruned.add("signals");
        pruned.add("evidence");
        List<Refusal> compactRefusals = new ArrayList<>();
        for (Refusal r : report.refusals()) {
            if (!"BUDGET_EXCEEDED".equals(r.code())) {
                compactRefusals.add(new Refusal(r.code(), r.reason(), r.missingEvidence(), List.of()));
            }
        }
        compactRefusals.add(new Refusal(
                "BUDGET_EXCEEDED",
                "Report exceeded max_bytes=" + maxBytes + " even after pruning unreferenced sections; conclusions withheld to preserve evidence closure.",
                List.of("increase_max_bytes_limit"),
                List.of()
        ));

        Summary compactSummary = new Summary(
                s.totalThreadsPerDump(),
                s.threadStatesLatest(),
                List.of(),
                List.of()
        );
        JstackReport compact = new JstackReport(
                report.schemaVersion(),
                report.toolVersion(),
                report.sourceType(),
                report.redacted(),
                true,
                new TruncationSummary(maxBytes, 0, pruned),
                report.inputs(),
                report.comparability(),
                List.of(),
                List.of(),
                compactRefusals,
                compactSummary,
                Map.of(),
                report.parseWarnings()
        );
        compact = updateActualBytes(compact, maxBytes, pruned);
        if (utf8Length(compact) > maxBytes) {
            throw new BudgetTooSmallException(
                    "max_bytes=" + maxBytes + " is too small for even the minimal closed BUDGET_EXCEEDED envelope ("
                            + utf8Length(compact) + " bytes)");
        }
        return compact;
    }

    private JstackReport rebuildWithSummary(
            JstackReport base,
            List<JstackReport.ThreadPoolSummary> pools,
            List<LockContentionItem> locks,
            Map<String, EvidenceItem> evidence,
            boolean budgetExceeded,
            TruncationSummary trunc
    ) {
        Summary newSummary = new Summary(
                base.summary().totalThreadsPerDump(),
                base.summary().threadStatesLatest(),
                pools,
                locks
        );
        return new JstackReport(
                base.schemaVersion(),
                base.toolVersion(),
                base.sourceType(),
                base.redacted(),
                budgetExceeded,
                trunc,
                base.inputs(),
                base.comparability(),
                base.confirmedFacts(),
                base.signals(),
                base.refusals(),
                newSummary,
                evidence,
                base.parseWarnings()
        );
    }

    /**
     * Bounded fixed-point convergence for truncation_summary.actual_bytes so it always matches
     * the final serialized UTF-8 byte length, even across 9->10, 99->100, 999->1000 boundaries.
     */
    JstackReport updateActualBytes(JstackReport report, int maxBytes, List<String> pruned)
            throws JsonProcessingException {
        List<String> immutablePruned = List.copyOf(pruned);
        JstackReport current = report;
        int recorded = -1;
        for (int i = 0; i < MAX_FIXED_POINT_ITERS; i++) {
            int measured = utf8Length(current);
            if (measured == recorded) {
                return current;
            }
            recorded = measured;
            current = withTruncation(current, new TruncationSummary(maxBytes, recorded, immutablePruned));
        }
        int finalMeasured = utf8Length(current);
        if (finalMeasured != recorded) {
            throw new IllegalStateException(
                    "actual_bytes failed to converge within " + MAX_FIXED_POINT_ITERS
                            + " iterations (recorded=" + recorded + ", measured=" + finalMeasured + ")");
        }
        return current;
    }

    private static JstackReport withTruncation(JstackReport r, TruncationSummary ts) {
        return new JstackReport(
                r.schemaVersion(), r.toolVersion(), r.sourceType(), r.redacted(),
                r.budgetExceeded(), ts, r.inputs(), r.comparability(),
                r.confirmedFacts(), r.signals(), r.refusals(), r.summary(),
                r.evidence(), r.parseWarnings()
        );
    }

    private static Map<String, EvidenceItem> retainPinnedEvidence(
            Map<String, EvidenceItem> all,
            List<ConfirmedFact> facts,
            List<Signal> signals,
            List<Refusal> refusals,
            List<LockContentionItem> locks
    ) {
        Set<String> pinned = new HashSet<>();
        for (ConfirmedFact f : facts) pinned.addAll(f.evidenceIds());
        for (Signal s : signals) pinned.addAll(s.evidenceIds());
        for (Refusal r : refusals) pinned.addAll(r.evidenceIds());
        for (LockContentionItem l : locks) pinned.addAll(l.evidenceIds());

        Map<String, EvidenceItem> kept = new LinkedHashMap<>();
        for (Map.Entry<String, EvidenceItem> e : all.entrySet()) {
            if (pinned.contains(e.getKey())) {
                kept.put(e.getKey(), e.getValue());
            }
        }
        return kept;
    }

    public int utf8Length(JstackReport report) throws JsonProcessingException {
        return mapper.writeValueAsString(report).getBytes(StandardCharsets.UTF_8).length;
    }
}
