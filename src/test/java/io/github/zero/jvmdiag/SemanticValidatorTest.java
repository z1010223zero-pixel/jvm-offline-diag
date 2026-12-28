package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.model.JstackReport;
import io.github.zero.jvmdiag.model.JstackReport.Comparability;
import io.github.zero.jvmdiag.model.JstackReport.ConfirmedFact;
import io.github.zero.jvmdiag.model.JstackReport.EvidenceItem;
import io.github.zero.jvmdiag.model.JstackReport.InputFileMeta;
import io.github.zero.jvmdiag.model.JstackReport.Refusal;
import io.github.zero.jvmdiag.model.JstackReport.Signal;
import io.github.zero.jvmdiag.model.JstackReport.Summary;
import io.github.zero.jvmdiag.validate.SemanticValidator;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers DOT-001 (T1 empty/dangling deadlock evidence, T2 all four single-variable mutations),
 * DOT-002 (identity_provenance consistency), and DOT-003 (T3/T4/T6 contradictory refusal/signal/budget states).
 */
class SemanticValidatorTest {

    private static final String SHA_A = "a".repeat(64);
    private final SemanticValidator validator = new SemanticValidator(new ObjectMapper());

    private JstackReport validBaseReport() {
        InputFileMeta in = new InputFileMeta("d1", SHA_A, "2026-12-28 05:33:35", "Full thread dump OpenJDK 17", 100, 4096);
        EvidenceItem ev = new EvidenceItem("ev-d1-t1", "d1", "2026-12-28 05:33:35", List.of(10, 25), "worker-1", "0x10", "excerpt");
        ConfirmedFact fact = new ConfirmedFact("JVM_REPORTED_DEADLOCK", "Deadlock", Map.of(), List.of("ev-d1-t1"));
        Summary summary = new Summary(Map.of("d1", 10), Map.of("BLOCKED", 2), List.of(), List.of());
        return new JstackReport(
                JstackReport.SCHEMA_VERSION, JstackReport.TOOL_VERSION, "jstack", true, false, null,
                List.of(in),
                new Comparability("SINGLE_DUMP", "SINGLE_DUMP", List.of(), null),
                List.of(fact),
                List.of(),
                List.of(),
                summary,
                Map.of("ev-d1-t1", ev),
                List.of()
        );
    }

    @Test
    void validReportPasses() {
        List<String> errors = validator.validate(validBaseReport(), 12_288);
        assertTrue(errors.isEmpty(), "Expected no errors, got: " + errors);
    }

    @Test
    void dot001_T1_danglingEvidenceIdAndEmptyEvidenceRejected() {
        JstackReport base = validBaseReport();
        ConfirmedFact badFact = new ConfirmedFact("JVM_REPORTED_DEADLOCK", "Deadlock", Map.of(), List.of("ev-no-such"));
        JstackReport dangling = new JstackReport(
                base.schemaVersion(), base.toolVersion(), base.sourceType(), base.redacted(), base.budgetExceeded(),
                base.truncationSummary(), base.inputs(), base.comparability(),
                List.of(badFact), List.of(), List.of(), base.summary(), Map.of(), List.of());
        List<String> errors = validator.validate(dangling, 12_288);
        assertFalse(errors.isEmpty(), "Dangling ev-no-such with empty evidence must be rejected");

        ConfirmedFact emptyEvFact = new ConfirmedFact("JVM_REPORTED_DEADLOCK", "Deadlock", Map.of(), List.of());
        JstackReport emptyFactReport = new JstackReport(
                base.schemaVersion(), base.toolVersion(), base.sourceType(), base.redacted(), base.budgetExceeded(),
                base.truncationSummary(), base.inputs(), base.comparability(),
                List.of(emptyEvFact), List.of(), List.of(), base.summary(), base.evidence(), List.of());
        assertFalse(validator.validate(emptyFactReport, 12_288).isEmpty(), "Empty evidence_ids on deadlock must be rejected");
    }

    @Test
    void dot001_T2_fourSingleVariableMutationsRejected() {
        JstackReport base = validBaseReport();

        // Mutation 1: map key != internal evidence_id
        EvidenceItem mismatchedId = new EvidenceItem("ev-d1-other", "d1", "2026-12-28 05:33:35", List.of(10, 25), "w", "0x1", "x");
        Map<String, EvidenceItem> map1 = new LinkedHashMap<>();
        map1.put("ev-d1-t1", mismatchedId);
        assertFalse(validator.validate(withEvidence(base, map1), 12_288).isEmpty(), "Map key mismatch must be rejected");

        // Mutation 2: source_file_id points to non-existent input
        EvidenceItem badSrc = new EvidenceItem("ev-d1-t1", "d99", "2026-12-28 05:33:35", List.of(10, 25), "w", "0x1", "x");
        assertFalse(validator.validate(withEvidence(base, Map.of("ev-d1-t1", badSrc)), 12_288).isEmpty(), "Unknown source_file_id must be rejected");

        // Mutation 3: reversed raw_line_range
        EvidenceItem reversed = new EvidenceItem("ev-d1-t1", "d1", "2026-12-28 05:33:35", List.of(30, 10), "w", "0x1", "x");
        assertFalse(validator.validate(withEvidence(base, Map.of("ev-d1-t1", reversed)), 12_288).isEmpty(), "Reversed line range must be rejected");

        // Mutation 4: end line exceeds input line_count (100)
        EvidenceItem outOfBounds = new EvidenceItem("ev-d1-t1", "d1", "2026-12-28 05:33:35", List.of(10, 101), "w", "0x1", "x");
        assertFalse(validator.validate(withEvidence(base, Map.of("ev-d1-t1", outOfBounds)), 12_288).isEmpty(), "Out-of-bounds end line must be rejected");
    }

    @Test
    void dot003_T3_T4_T6_contradictoryStatesRejected() {
        JstackReport base = validBaseReport();

        // T3: INCOMPARABLE without INCOMPARABLE_DUMPS refusal
        JstackReport t3 = new JstackReport(
                base.schemaVersion(), base.toolVersion(), base.sourceType(), base.redacted(), false, null,
                base.inputs(), new Comparability("INCOMPARABLE", "UNVERIFIED", List.of(), "mismatch"),
                List.of(), List.of(), List.of(), base.summary(), base.evidence(), List.of());
        assertFalse(validator.validate(t3, 12_288).isEmpty(), "T3: INCOMPARABLE without refusal must be rejected");

        // T4: budget_exceeded=true without BUDGET_EXCEEDED refusal
        JstackReport t4 = new JstackReport(
                base.schemaVersion(), base.toolVersion(), base.sourceType(), base.redacted(), true, null,
                base.inputs(), base.comparability(),
                List.of(), List.of(), List.of(), base.summary(), base.evidence(), List.of());
        assertFalse(validator.validate(t4, 12_288).isEmpty(), "T4: budget_exceeded without refusal must be rejected");

        // T6: INCOMPARABLE_DUMPS coexisting with UNCHANGED_STACK_ACROSS_SAMPLES
        Signal unchanged = new Signal("UNCHANGED_STACK_ACROSS_SAMPLES", "unchanged", false, Map.of(), List.of("ev-d1-t1"));
        Refusal incomp = new Refusal("INCOMPARABLE_DUMPS", "different JVM", List.of(), List.of());
        JstackReport t6 = new JstackReport(
                base.schemaVersion(), base.toolVersion(), base.sourceType(), base.redacted(), false, null,
                base.inputs(), new Comparability("INCOMPARABLE", "UNVERIFIED", List.of(), "different JVM"),
                List.of(), List.of(unchanged), List.of(incomp), base.summary(), base.evidence(), List.of());
        assertFalse(validator.validate(t6, 12_288).isEmpty(), "T6: INCOMPARABLE_DUMPS + UNCHANGED_STACK must be rejected");

        // DOT-002: COMPARABLE with UNVERIFIED identity_provenance must be rejected
        JstackReport badProv = new JstackReport(
                base.schemaVersion(), base.toolVersion(), base.sourceType(), base.redacted(), false, null,
                base.inputs(), new Comparability("COMPARABLE", "UNVERIFIED", List.of(), null),
                List.of(), List.of(), List.of(), base.summary(), base.evidence(), List.of());
        assertFalse(validator.validate(badProv, 12_288).isEmpty(), "COMPARABLE with UNVERIFIED provenance must be rejected");
    }

    private static JstackReport withEvidence(JstackReport base, Map<String, EvidenceItem> ev) {
        return new JstackReport(
                base.schemaVersion(), base.toolVersion(), base.sourceType(), base.redacted(), base.budgetExceeded(),
                base.truncationSummary(), base.inputs(), base.comparability(),
                base.confirmedFacts(), base.signals(), base.refusals(), base.summary(), ev, base.parseWarnings());
    }
}
