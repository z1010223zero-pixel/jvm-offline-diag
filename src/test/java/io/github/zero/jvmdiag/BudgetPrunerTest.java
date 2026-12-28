package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.jstack.BudgetPruner;
import io.github.zero.jvmdiag.jstack.JstackAnalyzer;
import io.github.zero.jvmdiag.jstack.JstackParser;
import io.github.zero.jvmdiag.model.JstackReport;
import io.github.zero.jvmdiag.validate.SemanticValidator;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers DOT-003 budget pruning, UTF-8 byte ceiling enforcement,
 * Issue #4 exact actual_bytes convergence across decimal digit boundaries,
 * and DOT-006 input file size/line guardrails.
 */
class BudgetPrunerTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final JstackAnalyzer analyzer = new JstackAnalyzer(mapper);
    private final SemanticValidator validator = new SemanticValidator(mapper);

    @Test
    void tightBudgetSwitchesToCompactBudgetExceededWhilePreservingClosure() throws Exception {
        Path deadlockDump = Path.of("fixtures/jstack/bt01_deadlock/dump1.txt");
        int tightBudget = 1200;
        JstackAnalyzer.Options opts = new JstackAnalyzer.Options(true, tightBudget, 30, 50_000_000L, 500_000);
        JstackReport report = analyzer.analyze(List.of(deadlockDump), opts);

        byte[] utf8 = mapper.writeValueAsString(report).getBytes(StandardCharsets.UTF_8);
        assertTrue(utf8.length <= tightBudget, "Serialized UTF-8 size " + utf8.length + " exceeded " + tightBudget);
        assertTrue(report.budgetExceeded());
        assertNotNull(report.truncationSummary());
        assertEquals(utf8.length, report.truncationSummary().actualBytes(),
                "truncation_summary.actual_bytes must exactly equal final serialized UTF-8 byte length");
        assertTrue(report.refusals().stream().anyMatch(r -> "BUDGET_EXCEEDED".equals(r.code())));
        assertTrue(report.confirmedFacts().isEmpty(), "Conclusions must be withheld when pinned evidence cannot fit");
        assertTrue(report.evidence().isEmpty());
        assertTrue(validator.validate(report, tightBudget).isEmpty());
    }

    @Test
    void actualBytesConvergesExactlyAcrossDecimalDigitJumpBoundaries() throws Exception {
        // Test across both the 999 -> 1000 (3->4 digit) and 9999 -> 10000 (4->5 digit) boundaries.
        BudgetPruner pruner = new BudgetPruner(mapper);
        List<JstackReport.InputFileMeta> minInputs = List.of(
                new JstackReport.InputFileMeta("d1", "a".repeat(64), "2026-12-28 10:00:00", "OpenJDK 17", 10, 100)
        );
        JstackReport.Comparability singleComp = new JstackReport.Comparability("SINGLE_DUMP", "SINGLE_DUMP", List.of(), null);
        JstackReport.Summary emptySummary = new JstackReport.Summary(Map.of("d1", 1), Map.of("RUNNABLE", 1), List.of(), List.of());

        for (int boundary : new int[]{1000, 10000}) {
            for (int offset = -6; offset <= 4; offset++) {
                int targetPass1Len = boundary + offset;
                int cap = targetPass1Len + 15;
                JstackReport probe = new JstackReport(
                        JstackReport.SCHEMA_VERSION, JstackReport.TOOL_VERSION, JstackReport.SOURCE_TYPE, true,
                        false, new JstackReport.TruncationSummary(cap, 0, List.of("summary.thread_pools")),
                        minInputs, singleComp, List.of(), List.of(), List.of(),
                        emptySummary, Map.of(), List.of("")
                );
                int baseLen = pruner.utf8Length(probe);
                assertTrue(baseLen < targetPass1Len, "Minimal envelope must sit below boundary " + boundary);
                int padNeeded = targetPass1Len - baseLen;

                JstackReport overBudget = new JstackReport(
                        JstackReport.SCHEMA_VERSION, JstackReport.TOOL_VERSION, JstackReport.SOURCE_TYPE, true,
                        false, null,
                        minInputs, singleComp, List.of(), List.of(), List.of(),
                        new JstackReport.Summary(
                                Map.of("d1", 1),
                                Map.of("RUNNABLE", 1),
                                List.of(new JstackReport.ThreadPoolSummary("pad-pool-" + "p".repeat(160), 1, 1, 0, 0, 0, 0)),
                                List.of()
                        ),
                        Map.of(),
                        List.of("w".repeat(padNeeded))
                );

                JstackReport converged = pruner.enforceBudget(overBudget, cap);
                byte[] finalBytes = mapper.writeValueAsString(converged).getBytes(StandardCharsets.UTF_8);
                assertNotNull(converged.truncationSummary());
                assertEquals(finalBytes.length, converged.truncationSummary().actualBytes(),
                        "actual_bytes must exactly match final UTF-8 bytes at target=" + targetPass1Len);
                assertTrue(finalBytes.length <= cap);
                assertTrue(validator.validate(converged, cap).isEmpty());
            }
        }
    }

    @Test
    void oversizedInputFileReturnsMachineReadableInputLimitExceededRefusal() throws Exception {
        Path deadlockDump = Path.of("fixtures/jstack/bt01_deadlock/dump1.txt");
        JstackParser parser = new JstackParser();
        assertThrows(JstackParser.InputLimitExceededException.class,
                () -> parser.parse(deadlockDump, "dump1.txt", 128L, 500_000));

        JstackAnalyzer.Options tinyFileLimit = new JstackAnalyzer.Options(true, 12_288, 30, 128L, 500_000);
        JstackReport report = analyzer.analyze(List.of(deadlockDump), tinyFileLimit);

        byte[] utf8 = mapper.writeValueAsString(report).getBytes(StandardCharsets.UTF_8);
        assertTrue(utf8.length <= 12_288);
        assertEquals("SINGLE_DUMP", report.comparability().status());
        assertTrue(report.refusals().stream().anyMatch(r -> "INPUT_LIMIT_EXCEEDED".equals(r.code())));
        assertTrue(report.confirmedFacts().isEmpty());
        assertTrue(report.signals().isEmpty());
        assertTrue(report.evidence().isEmpty());
        assertTrue(validator.validate(report, 12_288).isEmpty());
    }
}
