package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.jstack.JstackAnalyzer;
import io.github.zero.jvmdiag.model.JstackReport;
import io.github.zero.jvmdiag.model.JstackReport.EvidenceItem;
import io.github.zero.jvmdiag.validate.SemanticValidator;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 1 mandatory blind test suite (BT-01 .. BT-04) using real HotSpot JDK 17 jstack -l fixtures.
 */
class BlindTestSuiteTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final JstackAnalyzer analyzer = new JstackAnalyzer(mapper);
    private final SemanticValidator validator = new SemanticValidator(mapper);

    @Test
    void bt01_realJvmDeadlockDetectedWithAuditableLineRange() throws Exception {
        Path dump1 = Path.of("fixtures/jstack/bt01_deadlock/dump1.txt");
        JstackReport report = analyzer.analyze(List.of(dump1), JstackAnalyzer.Options.defaults());

        assertTrue(validator.validate(report, 12_288).isEmpty());
        assertEquals("SINGLE_DUMP", report.comparability().status());
        assertFalse(report.confirmedFacts().isEmpty());
        assertTrue(report.confirmedFacts().stream().anyMatch(f ->
                "JVM_REPORTED_DEADLOCK".equals(f.code())
                        && f.summary().contains("billing-worker-1")
                        && f.summary().contains("billing-worker-2")));

        // Verify every evidence raw_line_range actually maps to valid lines in dump1.txt
        List<String> allLines = Files.readAllLines(dump1);
        for (EvidenceItem ev : report.evidence().values()) {
            int start = ev.rawLineRange().get(0);
            int end = ev.rawLineRange().get(1);
            assertTrue(start >= 1 && end >= start && end <= allLines.size());
        }
    }

    @Test
    void bt02_healthyIdlePoolWithPerWorkerProgressNotReportedAsHung() throws Exception {
        Path dir = Path.of("fixtures/jstack/bt02_idle_pool");
        JsonNode gt = mapper.readTree(Files.readString(dir.resolve("ground_truth.json")));
        int c1 = gt.get("completed_tasks_at_dump1").asInt();
        int c2 = gt.get("completed_tasks_at_dump2").asInt();
        int c3 = gt.get("completed_tasks_at_dump3").asInt();
        assertTrue(c1 > 0 && c2 > c1 && c3 > c2, "Ground truth must prove pool-level work progressed between captures");

        JsonNode pw1 = gt.get("per_worker_completed_at_dump1");
        JsonNode pw2 = gt.get("per_worker_completed_at_dump2");
        JsonNode pw3 = gt.get("per_worker_completed_at_dump3");
        assertNotNull(pw1, "per_worker_completed_at_dump1 must be recorded");
        assertNotNull(pw2, "per_worker_completed_at_dump2 must be recorded");
        assertNotNull(pw3, "per_worker_completed_at_dump3 must be recorded");
        for (int i = 1; i <= 4; i++) {
            String worker = "contract-parse-" + i;
            int w1 = pw1.get(worker).asInt();
            int w2 = pw2.get(worker).asInt();
            int w3 = pw3.get(worker).asInt();
            assertTrue(w1 > 0 && w2 > w1 && w3 > w2,
                    "Every worker must show strict per-worker progress between dumps: " + worker);
        }

        JstackReport report = analyzer.analyze(
                List.of(dir.resolve("dump1.txt"), dir.resolve("dump2.txt"), dir.resolve("dump3.txt")),
                JstackAnalyzer.Options.defaults()
        );

        assertTrue(validator.validate(report, 12_288).isEmpty());
        assertEquals("COMPARABLE", report.comparability().status());
        assertTrue(report.confirmedFacts().isEmpty(), "Healthy pool must have zero confirmed faults");
        assertTrue(report.refusals().isEmpty(), "Healthy idle pool must not trigger hang or insufficient-evidence refusal");
        assertTrue(report.signals().stream().anyMatch(s ->
                "UNCHANGED_STACK_ACROSS_SAMPLES".equals(s.code()) && s.likelyIdleWorker()));
        assertTrue(report.signals().stream().noneMatch(s -> !s.likelyIdleWorker()),
                "No contract-parse-* idle worker should be misclassified as non-idle");
    }

    @Test
    void bt03_threeUnchangedNonIdleStacksWithoutProgressYieldInsufficientEvidence() throws Exception {
        Path dir = Path.of("fixtures/jstack/bt03_unchanged_no_progress");
        JstackReport report = analyzer.analyze(
                List.of(dir.resolve("dump1.txt"), dir.resolve("dump2.txt"), dir.resolve("dump3.txt")),
                JstackAnalyzer.Options.defaults()
        );

        assertTrue(validator.validate(report, 12_288).isEmpty());
        assertEquals("COMPARABLE", report.comparability().status());
        assertTrue(report.confirmedFacts().isEmpty(), "Unchanged stack without lock chain must never be a confirmed fault");
        assertTrue(report.signals().stream().anyMatch(s ->
                "UNCHANGED_STACK_ACROSS_SAMPLES".equals(s.code()) && !s.likelyIdleWorker()));
        assertTrue(report.refusals().stream().anyMatch(r -> "INSUFFICIENT_EVIDENCE".equals(r.code())));
    }

    @Test
    void bt04_differentJvmInstancesRejectedAsIncomparable() throws Exception {
        Path dir = Path.of("fixtures/jstack/bt04_incomparable");
        JstackReport report = analyzer.analyze(
                List.of(dir.resolve("jvm_a_dump1.txt"), dir.resolve("jvm_b_dump1.txt")),
                JstackAnalyzer.Options.defaults()
        );

        assertTrue(validator.validate(report, 12_288).isEmpty());
        assertEquals("INCOMPARABLE", report.comparability().status());
        assertTrue(report.comparability().checks().stream()
                .anyMatch(c -> "RESIDENT_THREAD_CONTINUITY".equals(c.check()) && !c.passed()));
        assertTrue(report.refusals().stream().anyMatch(r -> "INCOMPARABLE_DUMPS".equals(r.code())));
        assertTrue(report.signals().stream().noneMatch(s -> "UNCHANGED_STACK_ACROSS_SAMPLES".equals(s.code())));
    }
}
