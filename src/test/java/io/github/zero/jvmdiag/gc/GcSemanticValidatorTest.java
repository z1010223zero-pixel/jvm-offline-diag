package io.github.zero.jvmdiag.gc;

import io.github.zero.jvmdiag.model.GcReport;
import io.github.zero.jvmdiag.model.GcReport.*;
import io.github.zero.jvmdiag.validate.GcSemanticValidator;
import org.junit.jupiter.api.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class GcSemanticValidatorTest extends GcTestSupport {
    final GcSemanticValidator validator = new GcSemanticValidator(mapper);
    GcReport r;

    @BeforeEach void prepare() throws Exception {
        r = analyze(samples("Full", 10, 20, 30, 40));
        assertTrue(validator.validate(r, 12288).isEmpty());
    }

    private void invalid(GcReport report, String message) {
        var errors = validator.validate(report, 12288);
        assertTrue(errors.stream().anyMatch(e -> e.contains(message)), errors.toString());
    }

    private GcReport change(Comparability c, List<Finding> facts, List<Refusal> refusals,
                            Map<String, EvidenceItem> evidence) {
        return new GcReport(r.schemaVersion(), r.toolVersion(), r.sourceType(), true, false, null,
                r.inputs(), c, facts, r.signals(), refusals, r.summary(), evidence, List.of());
    }

    @Test void rejectsBadEvidenceNamespaceIdentityAndBounds() {
        for (var range : List.of(List.of(0, 1), List.of(3, 2), List.of(1, 6), List.of(1))) {
            var evidence = new LinkedHashMap<>(r.evidence());
            evidence.put("ev-new", new EvidenceItem("ev-new", "g1", null, range, null, null, "text"));
            invalid(change(r.comparability(), List.of(), List.of(), evidence), "raw_line_range");
        }
        var evidence = new LinkedHashMap<>(r.evidence());
        evidence.put("ev-new", new EvidenceItem("ev-new", "d1", null, List.of(1, 1), null, null, "text"));
        invalid(change(r.comparability(), List.of(), List.of(), evidence), "source_file_id");
        evidence.put("ev-new", r.evidence().get("ev-g1-2"));
        invalid(change(r.comparability(), List.of(), List.of(), evidence), "evidence_id");
    }

    @Test void checksAllReferenceLocations() throws Exception {
        invalid(change(r.comparability(), List.of(), List.of(), Map.of()), "Dangling");
        var bad = new Refusal("INSUFFICIENT_EVIDENCE", "bad", List.of(), List.of("ev-missing"));
        invalid(change(r.comparability(), List.of(), List.of(bad), r.evidence()), "Dangling");
        var fact = new Finding("JVM_REPORTED_FULL_GC", "Full", Map.of(), List.of());
        invalid(change(r.comparability(), List.of(fact), List.of(), r.evidence()), "Missing evidence");
        r = analyze(samples(MIXED, 10, 10, 10, 10));
        invalid(change(r.comparability(), List.of(), List.of(), Map.of()), "Dangling");
    }

    @Test void rejectsLeakClaimsAndIncompatibleStates() {
        for (var code : List.of("JVM_REPORTED_FULL_GC", GcTrendAnalyzer.CODE)) {
            var f = new Finding(code, "Memory leak confirmed", Map.of(), List.of("ev-g1-2"));
            invalid(change(r.comparability(), List.of(f), List.of(), r.evidence()), "confirmed fact");
        }
        var bad = new Comparability("INCOMPARABLE", "G1_ONLY", "UNVERIFIED", List.of(), null);
        invalid(change(bad, List.of(), List.of(), r.evidence()), "comparability");
        invalid(change(bad, List.of(), List.of(new Refusal("INCOMPARABLE_LOGS", "bad")), r.evidence()), "signal");
        bad = new Comparability("SINGLE_FILE", "NON_G1", "SINGLE_FILE", List.of(), null);
        invalid(change(bad, List.of(), List.of(), r.evidence()), "collector");
        invalid(change(r.comparability(), List.of(), List.of(new Refusal("BUDGET_EXCEEDED", "bad")), r.evidence()), "budget");
    }

    @Test void checksByteCountAndCap() {
        assertFalse(validator.validate(r, 100).isEmpty());
        invalid(new GcReport(r.schemaVersion(), r.toolVersion(), r.sourceType(), true, false,
                new TruncationSummary(12288, 1, List.of()), r.inputs(), r.comparability(), r.confirmedFacts(),
                r.signals(), r.refusals(), r.summary(), r.evidence(), List.of()), "actual_bytes");
    }
}
