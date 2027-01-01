package io.github.zero.jvmdiag.gc;

import io.github.zero.jvmdiag.model.GcReport;
import io.github.zero.jvmdiag.model.GcReport.*;
import io.github.zero.jvmdiag.validate.GcSemanticValidator;
import org.junit.jupiter.api.*;
import java.nio.file.Path;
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
        var fact = new Finding("JVM_REPORTED_FULL_GC", "Full", Map.of("gc_id", 1), List.of());
        invalid(change(r.comparability(), List.of(fact), List.of(), r.evidence()), "Missing evidence");
        r = analyze(samples(MIXED, 10, 10, 10, 10));
        invalid(change(r.comparability(), List.of(), List.of(), Map.of()), "Dangling");
    }

    @Test void enforcesFactToEvidenceTypeGcIdAndExcerptBinding() throws Exception {
        // Positive control: unpruned BT-03 passes.
        var bt03 = new GcAnalyzer(mapper).analyze(
                List.of(Path.of("fixtures/gc/gc_bt03_full_gc_g1/gc.log")), GcAnalyzer.Options.defaults());
        assertEquals(List.of(), validator.validate(bt03, 12288));

        // Positive control: pruned BT-03 (retaining valid Full GC fact & evidence) still passes.
        var pruner = new GcBudgetPruner(mapper);
        int prunedCap = pruner.utf8Length(bt03) - 50;
        var prunedBt03 = pruner.enforceBudget(bt03, prunedCap);
        assertFalse(prunedBt03.budgetExceeded());
        assertNotNull(prunedBt03.truncationSummary());
        assertEquals(List.of(), validator.validate(prunedBt03, prunedCap));

        // Negative mutation 1: point Full GC fact to Mixed GC evidence (ev-g1-3) in the same report.
        var originalFact = bt03.confirmedFacts().get(0);
        var mixedRefFact = new Finding(originalFact.code(), originalFact.summary(),
                Map.of("gc_id", bt03.evidence().get("ev-g1-3").gcId()), List.of("ev-g1-3"));
        var mutatedMixed = new GcReport(bt03.schemaVersion(), bt03.toolVersion(), bt03.sourceType(), true, false,
                null, bt03.inputs(), bt03.comparability(), List.of(mixedRefFact), bt03.signals(), bt03.refusals(),
                bt03.summary(), bt03.evidence(), bt03.parseWarnings());
        invalid(mutatedMixed, "type/excerpt mismatch");

        // Negative mutation 2: point Full GC fact to startup banner (ev-g1-1).
        var bannerRefFact = new Finding(originalFact.code(), originalFact.summary(),
                originalFact.details(), List.of("ev-g1-1"));
        var mutatedBanner = new GcReport(bt03.schemaVersion(), bt03.toolVersion(), bt03.sourceType(), true, false,
                null, bt03.inputs(), bt03.comparability(), List.of(bannerRefFact), bt03.signals(), bt03.refusals(),
                bt03.summary(), bt03.evidence(), bt03.parseWarnings());
        invalid(mutatedBanner, "gc_id mismatch");

        // Negative mutation 3: point Full GC fact with gc_id=1 to another valid Full GC evidence with gc_id=2.
        var wrongGcIdFact = new Finding("JVM_REPORTED_FULL_GC", "HotSpot reported a Full GC",
                Map.of("gc_id", 1), List.of("ev-g1-3"));
        invalid(change(r.comparability(), List.of(wrongGcIdFact), List.of(), r.evidence()), "gc_id mismatch");

        // Negative mutation 4: point To-space exhausted fact to Full GC evidence without marker text.
        var wrongMarkerFact = new Finding("JVM_REPORTED_TO_SPACE_EXHAUSTED", "HotSpot reported To-space exhausted",
                Map.of("gc_id", 1), List.of("ev-g1-2"));
        invalid(change(r.comparability(), List.of(wrongMarkerFact), List.of(), r.evidence()), "excerpt mismatch");
    }

    @Test void rejectsEmptyOrIncompleteChecksOnUnprunedComparableWhileKeepingCompactBudgetRefusalValid() throws Exception {
        String a = samples(MIXED, 10, 20), b = pause(3, MIXED, 30) + pause(4, MIXED, 40);
        var multi = analyze(a, b);
        assertEquals("COMPARABLE", multi.comparability().status());
        assertEquals(List.of(), validator.validate(multi, 12288));

        // Empty checks on unpruned COMPARABLE must be rejected (no vacuous allMatch pass).
        var emptyChecks = new Comparability("COMPARABLE", "G1_ONLY", "INFERRED_UPTIME_CONTINUITY", List.of(), null);
        var mutatedEmpty = new GcReport(multi.schemaVersion(), multi.toolVersion(), multi.sourceType(), true, false,
                null, multi.inputs(), emptyChecks, multi.confirmedFacts(), multi.signals(), multi.refusals(),
                multi.summary(), multi.evidence(), multi.parseWarnings());
        invalid(mutatedEmpty, "Incomplete or duplicate comparability checks");

        // Partial/duplicate checks on unpruned COMPARABLE must also be rejected.
        var dupCheck = multi.comparability().checks().get(0);
        var dupChecks = new Comparability("COMPARABLE", "G1_ONLY", "INFERRED_UPTIME_CONTINUITY",
                Collections.nCopies(8, dupCheck), null);
        var mutatedDup = new GcReport(multi.schemaVersion(), multi.toolVersion(), multi.sourceType(), true, false,
                null, multi.inputs(), dupChecks, multi.confirmedFacts(), multi.signals(), multi.refusals(),
                multi.summary(), multi.evidence(), multi.parseWarnings());
        invalid(mutatedDup, "Incomplete or duplicate comparability checks");

        // Explicit BUDGET_EXCEEDED compact refusal with empty checks remains valid.
        var compact = new GcBudgetPruner(mapper).enforceBudget(multi, 1100);
        assertTrue(compact.budgetExceeded());
        assertEquals(List.of(), validator.validate(compact, 1100));

        // DOT-016: fractional or overflow gc_id must be rejected instead of silently truncated by Number.intValue().
        var fracFact = new Finding("JVM_REPORTED_FULL_GC", "HotSpot reported a Full GC",
                Map.of("gc_id", 2.5d), List.of("ev-g1-3"));
        invalid(change(r.comparability(), List.of(fracFact), List.of(), r.evidence()), "gc_id");
        var overflowFact = new Finding("JVM_REPORTED_FULL_GC", "HotSpot reported a Full GC",
                Map.of("gc_id", 4294967298L), List.of("ev-g1-3"));
        invalid(change(r.comparability(), List.of(overflowFact), List.of(), r.evidence()), "gc_id");

        // DOT-016: real 1-input and 2-input INPUT_LIMIT_EXCEEDED reports pass validation.
        var limitOpts = new GcAnalyzer.Options(true, 12288, 30, 10L, 100_000);
        var singleLimit = new GcAnalyzer(mapper).analyze(List.of(log(a)), limitOpts);
        assertEquals(List.of(), validator.validate(singleLimit, 12288));
        var multiLimit = new GcAnalyzer(mapper).analyze(List.of(log(a), log(b)), limitOpts);
        assertEquals("INCOMPARABLE", multiLimit.comparability().status());
        assertEquals("UNVERIFIED", multiLimit.comparability().identityProvenance());
        assertEquals(List.of(), validator.validate(multiLimit, 12288));

        // DOT-016: mutated 2-input INPUT_LIMIT_EXCEEDED claiming COMPARABLE + EXPLICIT_PID_MATCH must be rejected.
        var forgedLimitComp = new Comparability("COMPARABLE", "G1_ONLY", "EXPLICIT_PID_MATCH", List.of(), null);
        var forgedLimit = new GcReport(multiLimit.schemaVersion(), multiLimit.toolVersion(), multiLimit.sourceType(),
                true, false, null, multiLimit.inputs(), forgedLimitComp, List.of(), List.of(),
                List.of(new Refusal("INPUT_LIMIT_EXCEEDED", "exceeded")), multiLimit.summary(), Map.of(), List.of());
        invalid(forgedLimit, "INPUT_LIMIT_EXCEEDED");
    }

    @Test void rejectsLeakClaimsAndIncompatibleStates() {
        for (var code : List.of("JVM_REPORTED_FULL_GC", GcTrendAnalyzer.CODE)) {
            var f = new Finding(code, "Memory leak confirmed", Map.of("gc_id", 1), List.of("ev-g1-2"));
            invalid(change(r.comparability(), List.of(f), List.of(), r.evidence()), "confirmed fact");
        }
        var bad = new Comparability("INCOMPARABLE", "G1_ONLY", "UNVERIFIED", r.comparability().checks(), "failed");
        invalid(change(bad, List.of(), List.of(), r.evidence()), "comparability");
        invalid(change(bad, List.of(), List.of(new Refusal("INCOMPARABLE_LOGS", "bad")), r.evidence()), "signal");
        bad = new Comparability("SINGLE_FILE", "NON_G1", "SINGLE_FILE", r.comparability().checks(), null);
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
