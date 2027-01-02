package io.github.zero.jvmdiag.profile;

import java.util.*;
import static io.github.zero.jvmdiag.profile.ProfileReport.*;

final class ProfileSemanticValidator {
    private static void require(boolean valid) {
        if (!valid) throw new IllegalStateException("Invalid profile report");
    }

    static void validate(ProfileReport report, int cap, int bytes) {
        require(report != null && report.confirmed_facts() != null && report.signals() != null
                && report.inputs() != null && report.refusals() != null && report.evidence() != null
                && report.parse_warnings() != null);
        require("1.0.0".equals(report.schema_version()) && report.confirmed_facts().isEmpty()
                && report.signals().isEmpty());
        boolean flame = "flame".equals(report.source_type());
        require(flame || "histo".equals(report.source_type()));
        require(report.inputs().size() == 1);
        var input = report.inputs().get(0);
        require(input != null && input.source_file_id() != null && input.source_file_id().matches(flame ? "f[0-9]+" : "h[0-9]+"));
        var codes = new HashSet<String>();
        for (var refusal : report.refusals()) {
            require(refusal != null && refusal.code() != null && refusal.evidence_ids() != null
                    && refusal.evidence_ids().isEmpty() && codes.add(refusal.code()));
        }
        require(flame ? report.confirmed_leak() == null && !codes.contains("RETENTION_UNSUPPORTED")
                : Boolean.FALSE.equals(report.confirmed_leak()) && report.refusals().contains(ProfileAnalyzer.RETENTION));
        require(bytes <= cap && report.budget_exceeded() == codes.contains("BUDGET_EXCEEDED"));
        var truncation = report.truncation_summary();
        if (truncation != null) require(truncation.max_bytes() == cap && truncation.actual_bytes() == bytes);
        if (report.budget_exceeded()) require(truncation != null);
        var summary = report.summary();
        require((summary == null) == (report.budget_exceeded() || codes.contains("INVALID_INPUT")
                || codes.contains("INPUT_LIMIT_EXCEEDED")));
        // Validate nested rows before EvidenceIndex traverses their references.
        if (summary instanceof Flame f) {
            require(f.top_inclusive() != null && f.top_self() != null);
            checkRanking(f.top_inclusive(), f.total_samples(), false);
            checkRanking(f.top_self(), f.total_samples(), true);
        } else if (summary instanceof Histo h) {
            require(h.total_evidence_id() != null && h.top_classes() != null
                    && h.top_classes().stream().allMatch(row -> row != null && row.evidence_id() != null));
        }
        require(EvidenceIndex.references(summary).equals(report.evidence().keySet()));
        report.evidence().forEach((id, item) -> {
            require(item != null && id != null && id.equals(item.evidence_id()) && input.source_file_id().equals(item.source_file_id()));
            var range = item.raw_line_range();
            require(range != null && range.size() == 2 && range.get(0) != null && range.get(1) != null
                    && range.get(0) >= 1 && range.get(0) <= range.get(1)
                    && range.get(1) <= input.line_count());
            require(id.equals("ev-" + item.source_file_id() + "-" + range.get(0) + "-" + range.get(1)));
        });
        if (summary == null) return;
        require(input.file_hash_sha256() != null && summary.size() > 0);
        if (summary instanceof Flame f) {
            require(flame && !codes.contains("TOTAL_MISMATCH") && !f.top_self().isEmpty());
            require(f.event() != null && f.unit() != null && f.event().matches("cpu|wall|alloc|lock") && !f.unit().isBlank());
        } else if (summary instanceof Histo h) {
            require(!flame && h.totals_reconciled() != codes.contains("TOTAL_MISMATCH"));
            int totalLine = singleLine(report.evidence().get(h.total_evidence_id()));
            int rank = 0, previousLine = 0;
            long remaining = h.total_bytes(), instances = h.total_instances(), previousBytes = Long.MAX_VALUE;
            for (Row row : h.top_classes()) {
                int line = singleLine(report.evidence().get(row.evidence_id()));
                require(line > previousLine && line < totalLine);
                previousLine = line;
                rank++;
                require(row.rank() == rank && row.bytes() >= 0 && row.instances() >= 0
                        && row.bytes() <= previousBytes
                        && row.bytes() <= remaining && row.instances() <= instances);
                previousBytes = row.bytes();
                remaining -= row.bytes();
                instances -= row.instances();
            }
        }
    }

    private static int singleLine(Evidence evidence) {
        var range = evidence.raw_line_range();
        require(range.get(0).equals(range.get(1)));
        return range.get(0);
    }

    private static void checkRanking(List<Frame> frames, long total, boolean self) {
        long previous = total;
        for (var frame : frames) {
            require(frame != null && frame.evidence_id() != null && frame.samples() > 0 && frame.samples() <= previous);
            previous = frame.samples();
            if (self) {
                total -= previous;
                require(total >= 0);
            }
        }
    }
}
