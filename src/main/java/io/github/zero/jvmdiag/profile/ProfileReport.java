package io.github.zero.jvmdiag.profile;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Map;

public record ProfileReport(String schema_version, String tool_version, String source_type,
                            boolean redacted, boolean budget_exceeded, List<Input> inputs, List<Refusal> refusals, Summary summary,
                            Map<String, Evidence> evidence, Truncation truncation_summary,
                            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean confirmed_leak,
                            List<Void> confirmed_facts, List<Void> signals, List<Void> parse_warnings) {
    ProfileReport(String type, boolean redact, boolean exceeded, List<Input> inputs, List<Refusal> refusals,
                  Summary summary, Map<String, Evidence> evidence, Truncation truncation, Boolean leak) {
        this("1.0.0", "0.1.0-SNAPSHOT", type, redact, exceeded, inputs, refusals, summary,
                evidence, truncation, leak, List.of(), List.of(), List.of());
    }

    public record Input(String source_file_id, String file_hash_sha256, int line_count, long byte_size) {}
    public record Refusal(String code, String reason, List<String> evidence_ids) {
        Refusal(String code, String reason) { this(code, reason, List.of()); }
    }
    public record Evidence(String evidence_id, String source_file_id, List<Integer> raw_line_range) {}
    public record Truncation(int max_bytes, int actual_bytes, List<String> pruned_sections) {}

    public sealed interface Summary {
        Summary prefix(int n);
        int size();
    }
    public record Frame(String frame, long samples, String evidence_id) {}
    public record Flame(String event, String unit, long total_samples, List<Frame> top_inclusive,
                        List<Frame> top_self) implements Summary {
        public int size() { return top_inclusive.size(); }
        public Flame prefix(int n) {
            return new Flame(event, unit, total_samples, top_inclusive.subList(0, n),
                    top_self.subList(0, Math.min(n, top_self.size())));
        }
    }
    public record Row(int rank, long instances, long bytes, String class_name, String evidence_id) {}
    public record Histo(long total_instances, long total_bytes, boolean totals_reconciled,
                        String total_evidence_id, List<Row> top_classes) implements Summary {
        public int size() { return top_classes.size(); }
        public Histo prefix(int n) {
            return new Histo(total_instances, total_bytes, totals_reconciled, total_evidence_id,
                    top_classes.subList(0, n));
        }
    }
}
