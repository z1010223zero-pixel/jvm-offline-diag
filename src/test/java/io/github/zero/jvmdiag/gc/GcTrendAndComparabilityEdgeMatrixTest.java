package io.github.zero.jvmdiag.gc;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zero.jvmdiag.Main;
import io.github.zero.jvmdiag.model.GcReport;
import io.github.zero.jvmdiag.validate.GcSemanticValidator;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class GcTrendAndComparabilityEdgeMatrixTest extends GcTestSupport {
    private final GcSemanticValidator validator = new GcSemanticValidator(mapper);

    @Test void reversalWithinFileCannotBeSortedIntoGrowth() throws Exception {
        var r = analyze(HEADER + pause(1, "Full", 20) + pause(3, "Full", 30)
                + pause(2, "Full", 40) + pause(4, "Full", 50));
        refused(r, "INCOMPARABLE_LOGS");
        assertTrue(r.comparability().checks().stream().anyMatch(c ->
                c.check().equals("TIMESTAMP_OR_UPTIME_MONOTONIC") && !c.passed()));
        assertTrue(r.confirmedFacts().isEmpty());
        assertTrue(r.summary().series().isEmpty());
        assertNull(r.summary().nonGcPauseTimeRatio());
    }

    @Test void singleAndZeroDurationPausesHaveDifferentWindows() throws Exception {
        var single = analyze(samples(MIXED, 12));
        refused(single, "INSUFFICIENT_EVIDENCE");
        assertNull(single.summary().nonGcPauseTimeRatio());
        assertNull(single.summary().series().get(0).pauseShareOfWindow());
        assertEquals(2.5, single.summary().stwPauseTotalMs());
        var zero = analyze(samples(MIXED, 12, 15).replace("2.5ms", "0ms")).summary();
        assertEquals(1.0, zero.nonGcPauseTimeRatio());
        assertEquals(0.0, zero.series().get(0).pauseShareOfWindow());
        assertEquals(0.0, zero.series().get(0).pauseMsP95());
    }

    @Test void concurrentCyclesNeverContributePauseTime() throws Exception {
        var r = analyze(HEADER + """
                [1s][gc] GC(1) Concurrent Mark Cycle 500ms
                [2s][gc] GC(2) Concurrent Mark Cycle 700ms
                """);
        refused(r, "INSUFFICIENT_EVIDENCE");
        assertEquals(0, r.summary().stwPauseTotalMs());
        assertEquals(1.0, r.summary().nonGcPauseTimeRatio());
        var s = r.summary().series().get(0);
        assertEquals(2, s.eventCount());
        assertFalse(s.isStwPause());
        assertNull(s.pauseMsTotal());
        assertNull(s.pauseMsP50());
        assertNull(s.pauseShareOfWindow());
    }

    @Test void collectorPairsAcrossRotationsAndWithinOneLog() throws Exception {
        var collectors = List.of("G1", "Parallel", "ZGC", "Shenandoah");
        for (String a : collectors) {
            String first = HEADER.replace("G1", a) + pause(1, "Full", 20);
            for (String b : collectors) {
                String second = "[2s][gc] Using " + b + "\n" + pause(3, "Full", 40);
                var r = analyze(first, second);
                if (a.equals(b) && a.equals("G1")) {
                    assertEquals("COMPARABLE", r.comparability().status());
                    assertEquals(2, r.confirmedFacts().size());
                    continue;
                }
                refused(r, "INCOMPARABLE_LOGS");
                refused(r, a.equals(b) ? "UNSUPPORTED_COLLECTOR" : "MIXED_COLLECTORS");
                assertTrue(r.summary().series().isEmpty());
                assertTrue(r.confirmedFacts().isEmpty());
                assertNull(r.summary().nonGcPauseTimeRatio());
                if (!a.equals(b)) refused(analyze(first + second), "MIXED_COLLECTORS");
            }
        }
    }

    @Test void fractionalPausesAtLargeUptime() throws Exception {
        var s = analyze(HEADER + """
                [9999999999.000000100s][gc] GC(1) Pause Remark 10M->9M(32M) 0.0001ms
                [9999999999.000000400s][gc] GC(2) Pause Remark 10M->9M(32M) 0.0002ms
                """).summary();
        assertEquals(0.0004, s.observationWindowMs());
        assertEquals(0.0003, s.stwPauseTotalMs());
        assertEquals(0.25, s.nonGcPauseTimeRatio());
        assertEquals(0.75, s.series().get(0).pauseShareOfWindow());
    }

    @Test void exactTwentyPercentAndJustBelow() throws Exception {
        String text = samples(MIXED, 80, 85, 90, 96).replace("80M", "80.2M").replace("96M", "96.24M");
        assertTrue(analyze(text.replace("96.24M", "96.239999999M")).signals().isEmpty());
        var r = analyze(text);
        assertEquals(1, r.signals().size());
        assertEquals(20.0, r.signals().get(0).details().get("delta_pct"));
    }

    @Test void exactByteEndpointsAndCrossUnitThresholdsRemainExact() throws Exception {
        // DOT-029 regression: 100000025B -> 120000030B is exactly +20% and +19.07349 MiB (> 16 MiB).
        String exactBytes = HEADER + """
                [1s][gc] GC(1) Pause Young (Mixed) (G1 Evacuation Pause) 125M->100000025B(128M) 2.5ms
                [2s][gc] GC(2) Pause Young (Mixed) (G1 Evacuation Pause) 125M->101M(128M) 2.5ms
                [3s][gc] GC(3) Pause Young (Mixed) (G1 Evacuation Pause) 125M->106M(128M) 2.5ms
                [4s][gc] GC(4) Pause Young (Mixed) (G1 Evacuation Pause) 125M->120000030B(128M) 2.5ms
                """;
        var exact = analyze(exactBytes);
        assertEquals(1, exact.signals().size());
        assertEquals(20.0, exact.signals().get(0).details().get("delta_pct"));
        assertTrue(validator.validate(exact, 12288).isEmpty());

        // 1 byte below exact 20% threshold must not emit a growth signal.
        assertTrue(analyze(exactBytes.replace("120000030B", "120000029B")).signals().isEmpty());

        // Exact 16 MiB (16777216B) floor vs 1 byte below (16777215B), both > 20%.
        String floorBytes = HEADER + """
                [1s][gc] GC(1) Pause Young (Mixed) (G1 Evacuation Pause) 125M->80000000B(128M) 2.5ms
                [2s][gc] GC(2) Pause Young (Mixed) (G1 Evacuation Pause) 125M->85M(128M) 2.5ms
                [3s][gc] GC(3) Pause Young (Mixed) (G1 Evacuation Pause) 125M->90M(128M) 2.5ms
                [4s][gc] GC(4) Pause Young (Mixed) (G1 Evacuation Pause) 125M->96777216B(128M) 2.5ms
                """;
        var floor = analyze(floorBytes);
        assertEquals(1, floor.signals().size());
        assertEquals(16.0, floor.signals().get(0).details().get("delta_mb"));
        assertTrue(analyze(floorBytes.replace("96777216B", "96777215B")).signals().isEmpty());

        // Cross-unit equivalence: 80M == 81920K == 83886080B and 96M == 98304K == 100663296B == 0.09375G.
        for (String[] pair : new String[][]{
                {"83886080B", "100663296B"},
                {"81920K", "98304K"},
                {"80M", "0.09375G"},
                {"83886080B", "0.09375G"}
        }) {
            String mixedUnits = HEADER
                    + "[1s][gc] GC(1) Pause Young (Mixed) (G1 Evacuation Pause) 125M->" + pair[0] + "(128M) 2.5ms\n"
                    + "[2s][gc] GC(2) Pause Young (Mixed) (G1 Evacuation Pause) 125M->85M(128M) 2.5ms\n"
                    + "[3s][gc] GC(3) Pause Young (Mixed) (G1 Evacuation Pause) 125M->90M(128M) 2.5ms\n"
                    + "[4s][gc] GC(4) Pause Young (Mixed) (G1 Evacuation Pause) 125M->" + pair[1] + "(128M) 2.5ms\n";
            var equiv = analyze(mixedUnits);
            assertEquals(1, equiv.signals().size(), pair[0] + "->" + pair[1]);
            assertEquals(16.0, equiv.signals().get(0).details().get("delta_mb"));
            assertEquals(20.0, equiv.signals().get(0).details().get("delta_pct"));
        }

        // Verify exact-byte CLI invocation produces valid JSON with the expected signal.
        byte[] cliBytes = run(log(exactBytes).toString(), 12288);
        var cliRoot = mapper.readTree(cliBytes);
        assertEquals(1, cliRoot.path("signals").size());
        assertEquals(20.0, cliRoot.at("/signals/0/details/delta_pct").asDouble());
    }

    @Test void heapDeltaBeyondSignedLongMegabytesDoesNotWrap() throws Exception {
        String text = samples(MIXED, 1, 5, 10, 12).replace("100M->", "16000000000000P->")
                .replace("M(128M)", "000000000000P(16000000000000P)");
        var signal = analyze(text).signals().get(0);
        double delta = (double) signal.details().get("delta_mb");
        assertTrue(delta > Long.MAX_VALUE);
        assertEquals(Math.scalb(11_000_000_000_000d, 30), delta);
        assertEquals(1100.0, signal.details().get("delta_pct"));
    }

    @Test void malformedDurationsAndHeapTokensCannotCreateGrowth() throws Exception {
        for (String bad : List.of("NaN", "Infinity", "-Infinity")) {
            String text = samples(MIXED, 20, 30, 40, 50);
            refused(analyze(text.replace("50M", bad + "M")), "TRUNCATED_LOG");
            refused(analyze(text.replace("2.5ms", bad + "ms")), "TRUNCATED_LOG");
        }
    }

    @Test void rejectNonFiniteAndOutOfRangeReportMetrics() throws Exception {
        var r = analyze(samples(MIXED, 20, 30, 40, 50));
        ObjectNode original = mapper.valueToTree(r);
        ((ObjectNode) original.get("summary")).remove("overall_stw");
        assertTrue(validator.validate(mapper.treeToValue(original, GcReport.class), 12288).isEmpty());
        for (String field : List.of("observation_window_ms", "stw_pause_total_ms", "pause_ms_max",
                "heap_after_mb_last", "pause_share_of_window", "delta_pct", "monotonic_step_ratio")) {
            for (double bad : new double[]{Double.NaN, Double.POSITIVE_INFINITY, -1, 1.01}) {
                if (bad == 1.01 && !field.equals("pause_share_of_window") && !field.equals("monotonic_step_ratio"))
                    continue;
                ObjectNode root = original.deepCopy();
                ((ObjectNode) root.findParent(field)).put(field, bad);
                var changed = mapper.treeToValue(root, GcReport.class);
                assertFalse(validator.validate(changed, 12288).isEmpty(), field + " " + bad);
            }
        }
    }

    @Test void cliPruningIsRepeatableAndAccountsForUtf8Bytes() throws Exception {
        String text = samples(MIXED, 20, 30, 40, 50).replace("Pause Young (Mixed)", "Pause Young (Mixed) 测试");
        String file = log(text).toString();
        int full = new GcBudgetPruner(mapper).utf8Length(analyze(text));
        for (int cap : new int[]{full, full - 1, 900, 512}) {
            byte[] bytes = run(file, cap);
            assertArrayEquals(bytes, run(file, cap));
            assertTrue(bytes.length <= cap);
            var root = mapper.readTree(bytes);
            if (cap == full) {
                assertEquals(full, bytes.length);
                assertTrue(root.get("truncation_summary").isNull());
            } else {
                assertEquals(bytes.length, root.at("/truncation_summary/actual_bytes").asInt());
                assertEquals(cap, root.at("/truncation_summary/max_bytes").asInt());
                if (cap == full - 1) {
                    assertEquals(1, root.get("signals").size());
                    for (var id : root.at("/signals/0/evidence_ids")) assertTrue(root.get("evidence").has(id.asText()));
                } else {
                    assertTrue(root.get("budget_exceeded").asBoolean());
                    assertTrue(root.get("evidence").isEmpty());
                    assertTrue(root.get("summary").isNull());
                }
            }
        }
    }

    private byte[] run(String file, int cap) {
        var out = new ByteArrayOutputStream();
        assertEquals(0, Main.run(new String[]{"gc", file, "--max-bytes", Integer.toString(cap)},
                new PrintStream(out), System.err));
        return out.toByteArray();
    }
}
