package io.github.zero.jvmdiag.gc;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class GcComparabilityAndRefusalTest extends GcTestSupport {
    @ParameterizedTest @ValueSource(strings = {"Parallel", "Serial", "ZGC", "Shenandoah", "CMS"})
    void rejectsForeignAndMixedCollectors(String name) throws Exception {
        String other = HEADER.replace("G1", name);
        refused(analyze(other), "UNSUPPORTED_COLLECTOR");
        refused(analyze(other + HEADER), "MIXED_COLLECTORS");
        var r = analyze(HEADER, other);
        refused(r, "MIXED_COLLECTORS");
        assertEquals("MIXED_COLLECTORS", r.comparability().collectorStatus());
        assertTrue(r.confirmedFacts().isEmpty());
    }

    @Test void mixedBannersOrEventsCannotYieldG1Findings() throws Exception {
        refused(analyze(HEADER + "[1s][gc] GC(1) Pause Init Mark 2ms"), "MIXED_COLLECTORS");
        refused(analyze(HEADER + "[1s][gc] GC(1) Garbage Collection (Warmup)"), "MIXED_COLLECTORS");
        refused(analyze(HEADER + "[1s][gc,heap] GC(1) PSYoungGen: 123K->0K"), "MIXED_COLLECTORS");
    }

    @Test void legacyAndBinary() throws Exception {
        var legacy = analyze("1.234: [GC (Allocation Failure) 1024K->512K(4M)]");
        refused(legacy, "UNSUPPORTED_LOG_FORMAT");
        assertEquals("LEGACY_NON_UNIFIED", legacy.inputs().get(0).detectedLogFormat());
        refused(analyze("\0garbage"), "UNSUPPORTED_LOG_FORMAT");
        refused(analyze("plain prose"), "UNSUPPORTED_LOG_FORMAT");
    }

    @ParameterizedTest @ValueSource(strings = {"[gc,start] GC(6) Pause Full (G1 Compaction Pause)",
            "[gc] GC(7) Concurrent Mark Cycle", "[gc] GC(7) Pause Full 120M->", "[gc] GC(7"})
    void truncatedSuppressesEarlierTrend(String end) throws Exception {
        var r = analyze(samples(MIXED, 10, 20, 30, 40) + end);
        refused(r, "TRUNCATED_LOG");
        assertEquals(1, r.summary().incompleteEvents());
        assertNull(r.summary().nonGcPauseTimeRatio());
        assertTrue(r.evidence().containsKey("ev-g1-6"));
    }

    @Test void missingMetadata() throws Exception {
        var r = analyze("[info][gc] GC(1) Pause Full 50M->20M(128M) 1ms");
        refused(r, "INSUFFICIENT_EVIDENCE");
        assertEquals("MISSING_TIMESTAMPS", r.summary().windowStatus());
        assertNull(r.summary().nonGcPauseTimeRatio());
        var noHeap = analyze(samples(MIXED, 10, 20, 30, 40).replace("100M->20M(128M)", ""));
        refused(noHeap, "INSUFFICIENT_EVIDENCE");
        assertFalse(noHeap.parseWarnings().isEmpty());
    }

    @Test void rotationsRequireIdentityOrderingAndUniqueInputs() throws Exception {
        String a = samples(MIXED, 10, 20), b = pause(3, MIXED, 30) + pause(4, MIXED, 40);
        var ok = analyze(a, b);
        assertEquals("COMPARABLE", ok.comparability().status());
        assertEquals("INFERRED_UPTIME_CONTINUITY", ok.comparability().identityProvenance());
        assertEquals(1, ok.signals().size());
        var one = a.replace("[info]", "[100][info]");
        var two = b.replace("[info]", "[100][info]");
        assertEquals("EXPLICIT_PID_MATCH", analyze(one, two).comparability().identityProvenance());
        refused(analyze(one, two.replace("[100]", "[101]")), "INCOMPARABLE_LOGS");
        refused(analyze(a, a), "INCOMPARABLE_LOGS");
        refused(analyze(b, a), "INCOMPARABLE_LOGS");
        refused(analyze(a, b.replace("[4s]", "[2000s]")), "INCOMPARABLE_LOGS");
        refused(analyze(a, b.replace("[3s]", "[2.001s]")), "INCOMPARABLE_LOGS");
    }

    @Test void rejectsOverlappingAndBackwardLinesWithinFile() throws Exception {
        var overlap = analyze(HEADER + """
                [1s][gc,start] GC(1) Pause Remark
                [1.01s][gc,start] GC(2) Pause Cleanup
                [1.02s][gc] GC(1) Pause Remark 20M->18M(32M) 20ms
                [1.03s][gc] GC(2) Pause Cleanup 18M->17M(32M) 20ms
                """);
        refused(overlap, "INCOMPARABLE_LOGS");
        assertEquals("INCOMPARABLE", overlap.comparability().status());
        assertNull(overlap.summary().nonGcPauseTimeRatio());
        refused(analyze(HEADER + pause(3, MIXED, 30) + pause(2, MIXED, 20)), "INCOMPARABLE_LOGS");
    }
}
