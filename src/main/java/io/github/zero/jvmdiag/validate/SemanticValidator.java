package io.github.zero.jvmdiag.validate;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.jstack.ComparabilityChecker;
import io.github.zero.jvmdiag.model.JstackReport;
import io.github.zero.jvmdiag.model.JstackReport.ConfirmedFact;
import io.github.zero.jvmdiag.model.JstackReport.EvidenceItem;
import io.github.zero.jvmdiag.model.JstackReport.InputFileMeta;
import io.github.zero.jvmdiag.model.JstackReport.LockContentionItem;
import io.github.zero.jvmdiag.model.JstackReport.Refusal;
import io.github.zero.jvmdiag.model.JstackReport.Signal;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;

/**
 * Post-sort, post-redaction, post-pruning semantic validator enforcing DOT-001, DOT-002, and DOT-003:
 * 1. Evidence reference closure (no dangling evidence_id; confirmed_facts must have >=1 evidence_id).
 * 2. Evidence map key == item.evidence_id; valid source_file_id; 1 <= start <= end <= line_count.
 * 3. Refusal, signal, and identity_provenance consistency:
 *    - comparability.status == SINGLE_DUMP <=> identity_provenance == SINGLE_DUMP
 *    - comparability.status == INCOMPARABLE <=> identity_provenance == UNVERIFIED,
 *      INCOMPARABLE_DUMPS refusal required & NO UNCHANGED_STACK_ACROSS_SAMPLES signal.
 *    - comparability.status == COMPARABLE => identity_provenance in
 *      {EXPLICIT_CAPTURE_IDENTITY, INFERRED_RESIDENT_CONTINUITY}.
 *    - budget_exceeded == true => BUDGET_EXCEEDED refusal required.
 * 4. Final serialized UTF-8 byte size <= maxBytes (when maxBytes > 0) and truncation_summary.actual_bytes == serialized UTF-8 length.
 */
public final class SemanticValidator {

    private static final Set<String> REQUIRED_CHECKS = Set.of("UNIQUE_INDEPENDENT_SAMPLES",
            "JVM_HEADER_MATCH", "TIMESTAMP_MONOTONIC", "TIME_WINDOW_WITHIN_LIMIT", "RESIDENT_THREAD_CONTINUITY");
    private final ObjectMapper mapper;

    public SemanticValidator(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public List<String> validate(JstackReport report, int maxBytes) {
        List<String> errors = new ArrayList<>();
        if (report == null) {
            errors.add("report is null");
            return errors;
        }

        var comparison = report.comparability();
        var summary = report.summary();
        if (!JstackReport.SCHEMA_VERSION.equals(report.schemaVersion()) || !JstackReport.SOURCE_TYPE.equals(report.sourceType())
                || report.evidence() == null || report.parseWarnings() == null || summary == null
                || summary.totalThreadsPerDump() == null || summary.threadStatesLatest() == null
                || summary.lockContentionTop() == null || summary.threadPools() == null
                || summary.threadPools().stream().anyMatch(java.util.Objects::isNull)
                || report.confirmedFacts() == null || report.signals() == null || report.refusals() == null
                || comparison == null || comparison.checks() == null
                || comparison.checks().stream().anyMatch(c -> c == null || c.check() == null))
            return List.of("Missing or invalid jstack report fields");

        Map<String, InputFileMeta> inputsById = new HashMap<>();
        if (report.inputs() == null || report.inputs().isEmpty()) {
            errors.add("inputs must contain at least one file");
        } else {
            for (InputFileMeta in : report.inputs()) {
                if (in == null || in.sourceFileId() == null) return List.of("Missing input or source_file_id");
                if (inputsById.put(in.sourceFileId(), in) != null) {
                    errors.add("duplicate source_file_id in inputs: " + in.sourceFileId());
                }
            }
        }

        Map<String, EvidenceItem> evMap = report.evidence();

        // DOT-001: validate every evidence map entry
        for (Map.Entry<String, EvidenceItem> entry : evMap.entrySet()) {
            String key = entry.getKey();
            EvidenceItem item = entry.getValue();
            if (item == null) {
                errors.add("evidence[" + key + "] is null");
                continue;
            }
            if (key == null || !key.equals(item.evidenceId())) {
                errors.add("evidence map key '" + key + "' does not match internal evidence_id '" + item.evidenceId() + "'");
            }
            InputFileMeta src = inputsById.get(item.sourceFileId());
            if (src == null) {
                errors.add("evidence[" + key + "] references unknown source_file_id '" + item.sourceFileId() + "'");
            } else {
                List<Integer> range = item.rawLineRange();
                if (range == null || range.size() != 2 || range.get(0) == null || range.get(1) == null) {
                    errors.add("evidence[" + key + "] has invalid raw_line_range");
                } else {
                    int start = range.get(0);
                    int end = range.get(1);
                    if (start < 1 || end < start || end > src.lineCount()) {
                        errors.add("evidence[" + key + "] raw_line_range [" + start + ", " + end
                                + "] out of bounds for " + src.sourceFileId() + " (line_count=" + src.lineCount() + ")");
                    }
                }
            }
        }

        // DOT-001: validate evidence_ids closure across confirmed_facts, signals, refusals, lock_contention_top
        if (report.confirmedFacts() != null) {
            for (int i = 0; i < report.confirmedFacts().size(); i++) {
                ConfirmedFact fact = report.confirmedFacts().get(i);
                if (fact == null || fact.code() == null) return List.of("Invalid confirmed fact");
                if (fact.evidenceIds() == null || fact.evidenceIds().isEmpty()) {
                    errors.add("confirmed_facts[" + i + "] (" + fact.code() + ") has empty evidence_ids");
                } else {
                    checkEvidenceRefs("confirmed_facts[" + i + "]", fact.evidenceIds(), evMap, errors);
                }
            }
        }

        boolean hasUnchangedSignal = false;
        if (report.signals() != null) {
            for (int i = 0; i < report.signals().size(); i++) {
                Signal sig = report.signals().get(i);
                if (sig == null || sig.code() == null) return List.of("Invalid signal");
                if ("UNCHANGED_STACK_ACROSS_SAMPLES".equals(sig.code())) {
                    hasUnchangedSignal = true;
                    Object count = sig.details() == null ? null : sig.details().get("sample_count");
                    if (!(count instanceof Integer || count instanceof Long)
                            || ((Number) count).longValue() != inputsById.size()
                            || !"COMPARABLE".equals(comparison.status()))
                        errors.add("Invalid unchanged stack sample_count or comparability");
                }
                if (sig.evidenceIds() == null || sig.evidenceIds().isEmpty()) {
                    errors.add("signals[" + i + "] (" + sig.code() + ") has empty evidence_ids");
                } else {
                    checkEvidenceRefs("signals[" + i + "]", sig.evidenceIds(), evMap, errors);
                }
                // Intermediate samples must also be pinned by the signal during pruning.
                if (sig.details() != null && sig.details().containsKey("intermediate_change_evidence_ids")) {
                    Object refs = sig.details().get("intermediate_change_evidence_ids");
                    String location = "signals[" + i + "].details.intermediate_change_evidence_ids";
                    if (!(refs instanceof List<?> ids)) {
                        errors.add(location + " must be an array");
                    } else {
                        for (Object id : ids) {
                            if (!(id instanceof String) || !evMap.containsKey(id)
                                    || sig.evidenceIds() == null || !sig.evidenceIds().contains(id)) {
                                errors.add(location + " references missing or unpinned evidence_id '" + id + "'");
                            }
                        }
                    }
                }
            }
        }

        boolean hasIncomparableRefusal = false;
        boolean hasBudgetRefusal = false;
        if (report.refusals() != null) {
            for (int i = 0; i < report.refusals().size(); i++) {
                Refusal ref = report.refusals().get(i);
                if (ref == null || ref.code() == null || ref.evidenceIds() == null)
                    return List.of("Invalid refusal");
                if ("INCOMPARABLE_DUMPS".equals(ref.code())) {
                    hasIncomparableRefusal = true;
                }
                if ("BUDGET_EXCEEDED".equals(ref.code())) {
                    hasBudgetRefusal = true;
                }
                // INPUT_LIMIT_EXCEEDED / BUDGET_EXCEEDED / INCOMPARABLE_DUMPS may have empty evidence_ids,
                // but any present evidence_id MUST resolve in evMap.
                if (ref.evidenceIds() != null && !ref.evidenceIds().isEmpty()) {
                    checkEvidenceRefs("refusals[" + i + "]", ref.evidenceIds(), evMap, errors);
                }
            }
        }

        if (report.summary() != null && report.summary().lockContentionTop() != null) {
            for (int i = 0; i < report.summary().lockContentionTop().size(); i++) {
                LockContentionItem item = report.summary().lockContentionTop().get(i);
                if (item == null) return List.of("Missing lock contention item");
                if (item.evidenceIds() == null || item.evidenceIds().isEmpty()) {
                    errors.add("summary.lock_contention_top[" + i + "] has empty evidence_ids");
                } else {
                    checkEvidenceRefs("summary.lock_contention_top[" + i + "]", item.evidenceIds(), evMap, errors);
                }
            }
        }

        // DOT-002 & DOT-003: comparability identity_provenance & refusal/signal consistency
        if (report.comparability() != null) {
            String status = report.comparability().status();
            String prov = report.comparability().identityProvenance();
            if (!"INCOMPARABLE".equals(status) && hasIncomparableRefusal)
                errors.add("Unexpected INCOMPARABLE_DUMPS refusal");
            if ("SINGLE_DUMP".equals(status)) {
                if (inputsById.size() != 1 || !ComparabilityChecker.PROVENANCE_SINGLE_DUMP.equals(prov))
                    errors.add("Invalid SINGLE_DUMP inputs or identity_provenance");
            } else if ("INCOMPARABLE".equals(status)) {
                if (!ComparabilityChecker.PROVENANCE_UNVERIFIED.equals(prov)) {
                    errors.add("comparability.status is INCOMPARABLE but identity_provenance is '" + prov + "'");
                }
                if (!hasIncomparableRefusal) {
                    errors.add("comparability.status is INCOMPARABLE but refusals lacks INCOMPARABLE_DUMPS");
                }
                if (hasUnchangedSignal) {
                    errors.add("comparability.status is INCOMPARABLE; UNCHANGED_STACK_ACROSS_SAMPLES signal is forbidden");
                }
            } else if ("COMPARABLE".equals(status)) {
                var seen = new HashSet<String>();
                for (var check : comparison.checks()) {
                    if (!seen.add(check.check()) || !check.passed())
                        errors.add("COMPARABLE has a repeated or failed check");
                }
                if (inputsById.size() < 2 || !seen.containsAll(REQUIRED_CHECKS)
                        || ComparabilityChecker.PROVENANCE_EXPLICIT.equals(prov) && !seen.contains("CAPTURE_SESSION_IDENTITY"))
                    errors.add("COMPARABLE requires multiple inputs and complete checks");
                if (!ComparabilityChecker.PROVENANCE_EXPLICIT.equals(prov)
                        && !ComparabilityChecker.PROVENANCE_INFERRED.equals(prov)) {
                    errors.add("comparability.status is COMPARABLE but identity_provenance is '" + prov + "'");
                }
            } else {
                errors.add("Unknown comparability status");
            }
        }
        if (hasIncomparableRefusal && hasUnchangedSignal) {
            errors.add("contradictory report: INCOMPARABLE_DUMPS refusal and UNCHANGED_STACK_ACROSS_SAMPLES signal coexist");
        }
        if (report.budgetExceeded() && !hasBudgetRefusal) {
            errors.add("budget_exceeded is true but refusals lacks BUDGET_EXCEEDED");
        }

        // DOT-003 / Issue #4: UTF-8 byte budget and actual_bytes exactness check
        if (maxBytes > 0 || report.truncationSummary() != null) {
            try {
                byte[] utf8 = mapper.writeValueAsString(report).getBytes(StandardCharsets.UTF_8);
                if (maxBytes > 0 && utf8.length > maxBytes) {
                    errors.add("serialized UTF-8 size " + utf8.length + " exceeds max_bytes " + maxBytes);
                }
                if (report.truncationSummary() != null && report.truncationSummary().actualBytes() != utf8.length) {
                    errors.add("truncation_summary.actual_bytes (" + report.truncationSummary().actualBytes()
                            + ") does not equal final serialized UTF-8 byte length (" + utf8.length + ")");
                }
            } catch (JsonProcessingException e) {
                errors.add("failed to serialize report: " + e.getMessage());
            }
        }

        return errors;
    }

    private static void checkEvidenceRefs(
            String location,
            List<String> ids,
            Map<String, EvidenceItem> evMap,
            List<String> errors
    ) {
        for (String id : ids) {
            if (id == null || !evMap.containsKey(id)) {
                errors.add(location + " references missing evidence_id '" + id + "'");
            }
        }
    }
}
