package io.github.zero.jvmdiag.gc;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class GcSeriesAnalyzerTest extends GcTestSupport {
    @Test void neverPoolsDifferentPauseKinds() throws Exception {
        var r = analyze(HEADER + pause(1, "Young (Normal)", 10) + pause(2, "Young (Concurrent Start)", 20)
                + pause(3, "Young (Prepare Mixed)", 30) + pause(4, MIXED, 40) + pause(5, "Full", 50)
                + pause(6, "Unknown", 60));
        assertEquals(List.of("G1_YOUNG_NORMAL", "G1_YOUNG_CONCURRENT_START", "G1_YOUNG_PREPARE_MIXED",
                "G1_YOUNG_MIXED", "G1_FULL", "G1_OTHER"), r.summary().series().stream().map(s -> s.gcEventType()).toList());
        assertFalse(r.parseWarnings().isEmpty());
        assertTrue(r.summary().series().stream().allMatch(s -> s.eventCount() == 1));
        refused(r, "INSUFFICIENT_EVIDENCE");
    }

    @Test void wallClockAndShares() throws Exception {
        var r = analyze(HEADER + """
                [2026-12-30T10:15:30.000+0000][1s][info][gc,start] GC(1) Pause Remark
                [2026-12-30T10:15:30.010+0000][1.01s][info][gc] GC(1) Pause Remark 10M->9M(32M) 10ms
                [2026-12-30T10:15:31.000+0000][2s][info][gc] GC(2) Pause Full 10M->9M(32M) 20ms
                """);
        assertEquals("WALL_CLOCK", r.summary().windowSource());
        assertEquals(0.97, r.summary().nonGcPauseTimeRatio());
        assertEquals(0.01, r.summary().series().get(0).pauseShareOfWindow());
    }

    @Test void zeroSingleAndZeroSpan() throws Exception {
        var empty = analyze(HEADER + "[2s][info][gc,heap,exit] Heap\n");
        assertEquals(1.0, empty.summary().nonGcPauseTimeRatio());
        assertEquals("MISSING_TIMESTAMPS", analyze("[gc] Using G1").summary().windowStatus());
        for (var r : List.of(analyze(samples(MIXED, 12)), analyze(HEADER + """
                [2s][gc] GC(1) Pause Remark 10M->9M(32M) 0ms
                [2s][gc] GC(2) Pause Cleanup 10M->9M(32M) 0ms
                """))) {
            assertNull(r.summary().nonGcPauseTimeRatio());
            assertEquals("INSUFFICIENT_WINDOW", r.summary().windowStatus());
        }
    }

    @Test void preferUptimeToOverflowAndNeverClamp() throws Exception {
        String text = """
                [1700000000000ms][gc,start] GC(1) Pause Remark
                [1700000000001ms][gc] GC(1) Pause Remark 10M->9M(32M) 10ms
                [1700000000002ms][gc,start] GC(2) Pause Cleanup
                [1700000000003ms][gc] GC(2) Pause Cleanup 10M->9M(32M) 10ms
                """;
        var overflow = analyze(HEADER + text);
        assertEquals("INVALID_WINDOW_OVERFLOW", overflow.summary().windowStatus());
        assertNull(overflow.summary().nonGcPauseTimeRatio());
        refused(overflow, "INSUFFICIENT_EVIDENCE");
        String both = text.replace("0ms][gc,start", "0ms][1s][gc,start").replace("1ms][gc]", "1ms][1.01s][gc]")
                .replace("2ms][gc,start", "2ms][1.02s][gc,start").replace("3ms][gc]", "3ms][1.04s][gc]");
        var fallback = analyze(HEADER + both);
        assertEquals("UPTIME", fallback.summary().windowSource());
        assertEquals(0.5, fallback.summary().nonGcPauseTimeRatio());
    }

    @Test void growthPinsDipPeakAndEndpoints() throws Exception {
        var r = analyze(samples(MIXED, 20, 45, 18, 35, 50));
        assertEquals(1, r.signals().size());
        var signal = r.signals().get(0);
        assertEquals("SUSPECTED_SUSTAINED_GROWTH_REQUIRES_VERIFICATION", signal.code());
        assertEquals(false, signal.details().get("leak_confirmed"));
        assertEquals(0.75, signal.details().get("monotonic_step_ratio"));
        assertEquals(150.0, signal.details().get("delta_pct"));
        assertEquals(List.of("ev-g1-2", "ev-g1-3", "ev-g1-4", "ev-g1-6"), signal.evidenceIds());
        assertTrue(r.confirmedFacts().isEmpty());
    }

    @Test void floorsAndTransientSpikes() throws Exception {
        for (var values : List.of(new int[]{10, 15, 20, 25}, new int[]{85, 90, 95, 101},
                new int[]{10, 10, 10, 60}, new int[]{10, 50, 11, 40}, new int[]{10, 20, 40}))
            assertTrue(analyze(samples(MIXED, values)).signals().isEmpty());
        var young = analyze(samples("Young (Normal)", 10, 14, 20, 26));
        assertEquals(true, young.signals().get(0).details().get("baseline_series_limited"));
        var full = analyze(samples("Full", 80, 85, 90, 96));
        assertEquals(1, full.signals().size());
        assertEquals(4, full.confirmedFacts().size());
        assertTrue(full.confirmedFacts().stream().allMatch(f -> f.code().equals("JVM_REPORTED_FULL_GC")));
    }
}
