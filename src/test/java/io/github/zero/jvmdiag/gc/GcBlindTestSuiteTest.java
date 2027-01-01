package io.github.zero.jvmdiag.gc;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Synthetic end-to-end scenarios independent of the fixture pack. */
class GcBlindTestSuiteTest extends GcTestSupport {
    @Test void healthyYoungAndConcurrentActivity() throws Exception {
        var r = analyze("""
                [0.001s][91][info][gc] Using G1
                [0.002s][91][info][gc,init] Version: 17.0.1+12
                [0.100s][91][info][gc,start] GC(0) Pause Young (Normal) (G1 Evacuation Pause)
                [0.105s][91][info][gc      ] GC(0) Pause Young (Normal) (G1 Evacuation Pause) 50M->10M(128M) 5ms
                [0.200s][91][info][gc] GC(1) Concurrent Mark Cycle
                [0.210s][91][info][gc,marking] GC(1) Concurrent Scan Root Regions 10ms
                [0.300s][91][info][gc] GC(2) Pause Young (Normal) (G1 Evacuation Pause) 40M->11M(128M) 2ms
                [0.400s][91][info][gc] GC(1) Concurrent Mark Cycle 200ms
                [0.500s][91][info][gc] GC(3) Pause Young (Normal) (G1 Evacuation Pause) 52M->12M(128M) 4ms
                [1.100s][91][info][gc] GC(4) Pause Young (Normal) (G1 Evacuation Pause) 45M->11M(128M) 3ms
                """);
        assertTrue(r.refusals().isEmpty());
        assertTrue(r.signals().isEmpty());
        assertTrue(r.confirmedFacts().isEmpty());
        assertEquals(0.986, r.summary().nonGcPauseTimeRatio());
        var young = r.summary().series().get(0);
        assertEquals(3, young.pauseMsP50());
        assertEquals(5, young.pauseMsP95());
        assertEquals(14, young.pauseMsTotal());
    }

    @Test void noGrowthWhenMixedAndFullHaveDifferentBaselines() throws Exception {
        var r = analyze("""
                [100ms][gc] Using G1
                [150ms][gc] GC(0) Pause Young (Mixed) 80M->10M(128M) 1ms
                [200ms][gc] GC(1) Pause Young (Mixed) 80M->15M(128M) 2ms
                [250ms][gc] GC(2) Pause Full (G1 Compaction Pause) 80M->40M(128M) 5ms
                [300ms][gc] GC(3) Pause Full (G1 Compaction Pause) 80M->45M(128M) 6ms
                """);
        refused(r, "INSUFFICIENT_EVIDENCE");
        assertEquals(2, r.confirmedFacts().size());
        assertEquals(2, r.summary().series().size());
    }

    @Test void partialClosingLineIsOneIncompleteEvent() throws Exception {
        var r = analyze("""
                [0s][gc] Using G1
                [1s][gc,start] GC(2) Pause Young (Normal)
                [2s][gc] GC(2) Pause Young (Normal) 30M->1
                """);
        refused(r, "TRUNCATED_LOG");
        assertEquals(1, r.summary().incompleteEvents());
    }

    @Test void missingMiddleTimestampCannotBeInterpolated() throws Exception {
        var r = analyze(samples(MIXED, 10, 20, 30, 40).replace("[2s]", ""));
        refused(r, "INSUFFICIENT_EVIDENCE");
        assertEquals("MISSING_TIMESTAMPS", r.summary().windowStatus());
        assertNull(r.summary().nonGcPauseTimeRatio());
    }
}
