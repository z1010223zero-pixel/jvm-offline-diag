package io.github.zero.jvmdiag.gc;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.Files;
import java.util.List;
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
        assertTrue(ok.comparability().checks().stream()
                .anyMatch(c -> c.check().equals("PID_MATCH") && c.passed() && c.detail().contains("Inferred")));
        assertEquals(1, ok.signals().size());
        // Under default AUTO, single numeric decorator [100] cannot claim EXPLICIT_PID_MATCH.
        var one = a.replace("[info]", "[100][info]");
        var two = b.replace("[info]", "[100][info]");
        assertEquals("INFERRED_UPTIME_CONTINUITY", analyze(one, two).comparability().identityProvenance());
        // With explicit PID_ONLY layout, [100] claims EXPLICIT_PID_MATCH and [100] vs [101] is refused.
        var pidOnlyOpts = new GcAnalyzer.Options(true, 12288, 30, 10_000_000L, 100_000,
                GcLogParser.NumericDecoratorLayout.PID_ONLY);
        var pidOne = log(one);
        var pidTwo = log(two);
        var pidTwoDiff = log(two.replace("[100]", "[101]"));
        assertEquals("EXPLICIT_PID_MATCH",
                new GcAnalyzer(mapper).analyze(List.of(pidOne, pidTwo), pidOnlyOpts).comparability().identityProvenance());
        refused(new GcAnalyzer(mapper).analyze(List.of(pidOne, pidTwoDiff), pidOnlyOpts), "INCOMPARABLE_LOGS");
        // Under default AUTO, two numeric decorators [pid][tid] extract PID unambiguously.
        var ptOne = a.replace("[info]", "[100][11][info]");
        var ptTwo = b.replace("[info]", "[100][12][info]");
        assertEquals("EXPLICIT_PID_MATCH", analyze(ptOne, ptTwo).comparability().identityProvenance());
        refused(analyze(ptOne, ptTwo.replace("[100]", "[101]")), "INCOMPARABLE_LOGS");
        refused(analyze(a, a), "INCOMPARABLE_LOGS");
        assertEquals(ok.summary().nonGcPauseTimeRatio(), analyze(b, a).summary().nonGcPauseTimeRatio());
        refused(analyze(a, b.replace("[4s]", "[2000s]")), "INCOMPARABLE_LOGS");
        refused(analyze(a, b.replace("[3s]", "[2.001s]")), "INCOMPARABLE_LOGS");
    }

    @Test void reverseRotationKeepsOriginalSourceIdsAndLineRanges() throws Exception {
        var early = Files.writeString(dir.resolve("gc.log.0"), samples(MIXED, 10, 20));
        var late = Files.writeString(dir.resolve("gc.log.1"), pause(3, MIXED, 30) + pause(4, MIXED, 40));
        var r = new GcAnalyzer(mapper).analyze(List.of(late, early), GcAnalyzer.Options.defaults());
        assertEquals("COMPARABLE", r.comparability().status());
        assertEquals("3s", r.inputs().get(0).firstTimestamp());
        assertEquals(1, r.signals().size());
        var series = r.summary().series().get(0);
        assertEquals(10, series.heapAfterMbFirst());
        assertEquals(40, series.heapAfterMbLast());
        assertEquals(List.of("ev-g2-2", "ev-g1-2"), series.sampleEvidenceIds());
        var first = r.evidence().get("ev-g2-2");
        assertEquals("g2", first.sourceFileId());
        assertEquals(List.of(2, 2), first.rawLineRange());
        assertEquals(1, first.gcId());
    }

    @Test void reportsWallClockGapInChronologicalOrder() throws Exception {
        String a = pause(1, MIXED, 10).replace("[1s]", "[2026-12-31T12:00:00Z][100][11]");
        String b = pause(2, MIXED, 20).replace("[2s]", "[2026-12-31T12:01:00Z][100][12]");
        var r = analyze(b, a);
        assertEquals("COMPARABLE", r.comparability().status());
        assertEquals("WALL_CLOCK", r.summary().windowSource());
        assertTrue(r.parseWarnings().stream().anyMatch(w -> w.contains("gap between g2 and g1")
                && w.contains("60000.0 ms")));
        refused(analyze(b.replace("[100][12]", "[1s][100][12]"), a.replace("[100][11]", "[2s][100][11]")),
                "INCOMPARABLE_LOGS");
        // Without uptime and with only an ambiguous single numeric decorator under AUTO, identity is unverified.
        refused(analyze(b.replace("[100][12]", "[100]"), a.replace("[100][11]", "[100]")),
                "INCOMPARABLE_LOGS");
    }

    @Test void duplicateBoundaryEventCannotBeCountedTwice() throws Exception {
        String a = samples(MIXED, 10, 20);
        String b = pause(2, MIXED, 20) + pause(3, MIXED, 30);
        var r = analyze(b, a);
        refused(r, "INCOMPARABLE_LOGS");
        assertTrue(r.comparability().checks().stream()
                .anyMatch(c -> c.check().equals("NO_OVERLAPPING_STW_EVENTS") && !c.passed()));
        assertTrue(r.summary().series().isEmpty());
        assertNull(r.summary().nonGcPauseTimeRatio());
        assertEquals(0, r.summary().stwPauseTotalMs());
    }

    @Test void duplicateConcurrentCycleIsRefusedEvenWithoutOverlappingPauses() throws Exception {
        String cycle = "[2s][gc] GC(2) Concurrent Mark Cycle 10ms\n";
        var r = analyze(HEADER + pause(1, MIXED, 10) + cycle, cycle + pause(3, MIXED, 30));
        refused(r, "INCOMPARABLE_LOGS");
        assertTrue(r.comparability().checks().stream().anyMatch(c -> !c.passed()
                && c.detail().contains("Duplicate GC summary")));
    }

    @Test void rejectsPairedWallVsUptimeBootEpochDriftWithoutAndWithPidReuse() throws Exception {
        // DOT-014 counterexample: boot epochs differ by 600s while both clocks appear monotonic within 30min.
        String a = """
                [2026-12-30T00:00:00.000+0000][0.001s][info][gc] Using G1
                [2026-12-30T00:00:10.000+0000][10.000s][info][gc] GC(0) Pause Full (G1 Compaction Pause) 80M->20M(128M) 10ms
                [2026-12-30T00:00:11.000+0000][11.000s][info][gc] GC(1) Pause Full (G1 Compaction Pause) 90M->30M(128M) 10ms
                """;
        String b = """
                [2026-12-30T00:10:12.000+0000][12.000s][info][gc] GC(2) Pause Full (G1 Compaction Pause) 100M->40M(128M) 10ms
                [2026-12-30T00:10:13.000+0000][13.000s][info][gc] GC(3) Pause Full (G1 Compaction Pause) 110M->50M(128M) 10ms
                """;
        var noPid = analyze(a, b);
        refused(noPid, "INCOMPARABLE_LOGS");
        assertEquals("INCOMPARABLE", noPid.comparability().status());
        assertEquals("UNVERIFIED", noPid.comparability().identityProvenance());
        assertTrue(noPid.signals().isEmpty());
        assertTrue(noPid.confirmedFacts().isEmpty());
        assertNull(noPid.summary().nonGcPauseTimeRatio());

        // Same boot-epoch divergence with identical PID (PID reuse after restart) must also be rejected.
        var pidReuse = analyze(a.replace("[info]", "[100][info]"), b.replace("[info]", "[100][info]"));
        refused(pidReuse, "INCOMPARABLE_LOGS");
        assertEquals("INCOMPARABLE", pidReuse.comparability().status());
        assertTrue(pidReuse.signals().isEmpty());

        // Positive control: consistent boot epoch (within 2000ms tolerance) passes comparability.
        String bSameProcess = """
                [2026-12-30T00:00:12.020+0000][12.000s][info][gc] GC(2) Pause Full (G1 Compaction Pause) 100M->40M(128M) 10ms
                [2026-12-30T00:00:13.010+0000][13.000s][info][gc] GC(3) Pause Full (G1 Compaction Pause) 110M->50M(128M) 10ms
                """;
        var ok = analyze(a, bSameProcess);
        assertEquals("COMPARABLE", ok.comparability().status());
        assertEquals("INFERRED_UPTIME_CONTINUITY", ok.comparability().identityProvenance());
        assertEquals(1, ok.signals().size());
    }

    @Test void rejectsSingleFileWallClockJumpConservatively() throws Exception {
        String jumped = """
                [2026-12-30T00:00:00.000+0000][0.001s][100][info][gc] Using G1
                [2026-12-30T00:00:10.000+0000][10.000s][100][info][gc] GC(0) Pause Young (Normal) (G1 Evacuation Pause) 50M->10M(128M) 2ms
                [2026-12-30T00:01:11.000+0000][11.000s][100][info][gc] GC(1) Pause Young (Normal) (G1 Evacuation Pause) 50M->10M(128M) 2ms
                """;
        var r = analyze(jumped);
        refused(r, "INCOMPARABLE_LOGS");
        assertEquals("INCOMPARABLE", r.comparability().status());
        assertTrue(r.comparability().checks().stream()
                .anyMatch(c -> c.check().equals("TIMESTAMP_OR_UPTIME_MONOTONIC") && !c.passed()
                        && c.detail().contains("boot-epoch drift")));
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
