package io.github.zero.jvmdiag.gc;

import io.github.zero.jvmdiag.model.GcReport;
import io.github.zero.jvmdiag.validate.GcSemanticValidator;
import org.junit.jupiter.api.Test;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class GcBudgetAndRedactionTest extends GcTestSupport {
    final GcBudgetPruner pruner = new GcBudgetPruner(mapper);

    @Test void pruningRemovesOptionalEvidenceButKeepsDecidingSamples() throws Exception {
        var raw = analyze(samples(MIXED, 10, 30, 20, 40, 60));
        var pruned = pruner.enforceBudget(raw, pruner.utf8Length(raw) - 1);
        assertFalse(pruned.budgetExceeded());
        assertTrue(pruned.summary().gcCausesTop().isEmpty());
        assertEquals(new HashSet<>(raw.signals().get(0).evidenceIds()), pruned.evidence().keySet());
        assertEquals(raw.signals(), pruned.signals());
        assertFalse(pruned.evidence().containsKey("ev-g1-1"));
        assertEquals(pruner.utf8Length(pruned), pruned.truncationSummary().actualBytes());
        var compact = pruner.enforceBudget(raw, pruner.utf8Length(pruned) - 1);
        assertTrue(compact.budgetExceeded());
        assertTrue(compact.evidence().isEmpty());
        refused(compact, "BUDGET_EXCEEDED");
    }

    @Test void fixedPointAcrossTenThousandBytes() throws Exception {
        var r = analyze(samples(MIXED, 10, 20, 30, 40));
        int cap = 10_100;
        var s = r.summary();
        var summary = new GcReport.Summary(s.totalEventsParsed(), s.completeEvents(), 0, s.observationWindowMs(),
                s.windowSource(), s.windowStatus(), s.stwPauseTotalMs(), s.nonGcPauseTimeRatio(), s.series(),
                List.of(new GcReport.Cause("x".repeat(12000), 1)));
        int pad = 0;
        boolean below = false, above = false;
        for (int i = 0; i < 3; i++) {
            var raw = new GcReport(r.schemaVersion(), r.toolVersion(), r.sourceType(), true, false, null,
                    r.inputs(), r.comparability(), r.confirmedFacts(), r.signals(), r.refusals(), summary,
                    r.evidence(), List.of("中文🔥" + "x".repeat(pad)));
            var result = pruner.enforceBudget(raw, cap);
            int bytes = mapper.writeValueAsString(result).getBytes(UTF_8).length;
            assertEquals(bytes, result.truncationSummary().actualBytes());
            assertTrue(new GcSemanticValidator(mapper).validate(result, cap).isEmpty());
            // One additional payload byte at 9999 also grows the counter by one digit.
            below |= bytes == 9999;
            above |= bytes == 10001;
            pad += i == 0 ? 9999 - bytes : 1;
        }
        assertTrue(below && above);
    }

    @Test void redactsHeadersAndCausesBeforeGrouping() throws Exception {
        var file = log(HEADER.replace("G1", "G1 password=headerMarker") +
                pause(1, "Full (token=eventMarker)", 20));
        var analyzer = new GcAnalyzer(mapper);
        for (boolean redact : List.of(false, true)) {
            var r = analyzer.analyze(List.of(file), new GcAnalyzer.Options(redact, 12288, 30, 2048, 10));
            String json = mapper.writeValueAsString(r);
            for (String marker : List.of("headerMarker", "eventMarker"))
                assertEquals(!redact, json.contains(marker));
            assertEquals(!redact, r.summary().gcCausesTop().get(0).cause().contains("eventMarker"));
        }
    }
}
