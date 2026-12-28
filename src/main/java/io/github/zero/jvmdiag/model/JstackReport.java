package io.github.zero.jvmdiag.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;

/**
 * Strongly typed report model matching schemas/jstack-report-v1.1.json (Draft 2020-12).
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record JstackReport(
        @JsonProperty("schema_version") String schemaVersion,
        @JsonProperty("tool_version") String toolVersion,
        @JsonProperty("source_type") String sourceType,
        @JsonProperty("redacted") boolean redacted,
        @JsonProperty("budget_exceeded") boolean budgetExceeded,
        @JsonProperty("truncation_summary") TruncationSummary truncationSummary,
        @JsonProperty("inputs") List<InputFileMeta> inputs,
        @JsonProperty("comparability") Comparability comparability,
        @JsonProperty("confirmed_facts") List<ConfirmedFact> confirmedFacts,
        @JsonProperty("signals") List<Signal> signals,
        @JsonProperty("refusals") List<Refusal> refusals,
        @JsonProperty("summary") Summary summary,
        @JsonProperty("evidence") Map<String, EvidenceItem> evidence,
        @JsonProperty("parse_warnings") List<String> parseWarnings
) {
    public static final String SCHEMA_VERSION = "1.1.0";
    public static final String TOOL_VERSION = "0.1.0-SNAPSHOT";
    public static final String SOURCE_TYPE = "jstack";

    public record TruncationSummary(
            @JsonProperty("max_bytes") int maxBytes,
            @JsonProperty("actual_bytes") int actualBytes,
            @JsonProperty("pruned_sections") List<String> prunedSections
    ) {}

    public record InputFileMeta(
            @JsonProperty("source_file_id") String sourceFileId,
            @JsonProperty("file_hash_sha256") String fileHashSha256,
            @JsonProperty("dump_timestamp") String dumpTimestamp,
            @JsonProperty("jvm_header") String jvmHeader,
            @JsonProperty("line_count") int lineCount,
            @JsonProperty("byte_size") long byteSize
    ) {}

    public record Comparability(
            @JsonProperty("status") String status,
            @JsonProperty("identity_provenance") String identityProvenance,
            @JsonProperty("checks") List<ComparabilityCheck> checks,
            @JsonProperty("reason") String reason
    ) {}

    public record ComparabilityCheck(
            @JsonProperty("check") String check,
            @JsonProperty("passed") boolean passed,
            @JsonProperty("detail") String detail
    ) {}

    public record ConfirmedFact(
            @JsonProperty("code") String code,
            @JsonProperty("summary") String summary,
            @JsonProperty("details") Map<String, Object> details,
            @JsonProperty("evidence_ids") List<String> evidenceIds
    ) {}

    public record Signal(
            @JsonProperty("code") String code,
            @JsonProperty("summary") String summary,
            @JsonProperty("likely_idle_worker") boolean likelyIdleWorker,
            @JsonProperty("details") Map<String, Object> details,
            @JsonProperty("evidence_ids") List<String> evidenceIds
    ) {}

    public record Refusal(
            @JsonProperty("code") String code,
            @JsonProperty("reason") String reason,
            @JsonProperty("missing_evidence") List<String> missingEvidence,
            @JsonProperty("evidence_ids") List<String> evidenceIds
    ) {}

    public record Summary(
            @JsonProperty("total_threads_per_dump") Map<String, Integer> totalThreadsPerDump,
            @JsonProperty("thread_states_latest") Map<String, Integer> threadStatesLatest,
            @JsonProperty("thread_pools") List<ThreadPoolSummary> threadPools,
            @JsonProperty("lock_contention_top") List<LockContentionItem> lockContentionTop
    ) {}

    public record ThreadPoolSummary(
            @JsonProperty("pool_pattern") String poolPattern,
            @JsonProperty("total") int total,
            @JsonProperty("runnable") int runnable,
            @JsonProperty("blocked") int blocked,
            @JsonProperty("waiting") int waiting,
            @JsonProperty("timed_waiting") int timedWaiting,
            @JsonProperty("idle_workers") int idleWorkers
    ) {}

    public record LockContentionItem(
            @JsonProperty("lock_id") String lockId,
            @JsonProperty("holder_thread") String holderThread,
            @JsonProperty("waiter_count") int waiterCount,
            @JsonProperty("evidence_ids") List<String> evidenceIds
    ) {}

    public record EvidenceItem(
            @JsonProperty("evidence_id") String evidenceId,
            @JsonProperty("source_file_id") String sourceFileId,
            @JsonProperty("dump_timestamp") String dumpTimestamp,
            @JsonProperty("raw_line_range") List<Integer> rawLineRange,
            @JsonProperty("thread_name") String threadName,
            @JsonProperty("nid") String nid,
            @JsonProperty("excerpt") String excerpt
    ) {}
}
