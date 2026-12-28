package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.jstack.JstackAnalyzer;
import io.github.zero.jvmdiag.jstack.JstackParser;
import io.github.zero.jvmdiag.model.JstackReport;
import io.github.zero.jvmdiag.validate.SemanticValidator;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers DOT-003 budget pruning, UTF-8 byte ceiling enforcement,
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
        assertTrue(report.refusals().stream().anyMatch(r -> "BUDGET_EXCEEDED".equals(r.code())));
        assertTrue(report.confirmedFacts().isEmpty(), "Conclusions must be withheld when pinned evidence cannot fit");
        assertTrue(report.evidence().isEmpty());
        assertTrue(validator.validate(report, tightBudget).isEmpty());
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
