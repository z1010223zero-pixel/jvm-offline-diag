package io.github.zero.jvmdiag.gc;

import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class GcLogParserTest extends GcTestSupport {
    @Test void tracksBytesAndMultilineDetails() throws Exception {
        var path = log("""
                [2026-12-30T10:15:30.123+0000][10ms][42][info][gc,start    ] GC(7) Pause Young (Normal)
                [11ms][42][info][gc,heap] GC(7) Eden regions: 24->0(24)
                [11ms][42][info][gc,heap] GC(7) Survivor regions: 3->1(4)
                [11ms][42][info][gc,heap] GC(7) Old regions: 3->4
                [11ms][42][info][gc,heap] GC(7) Humongous regions: 7->2
                [11ms][42][info][gc,metaspace] GC(7) Metaspace: 2048K(3M)->1024K(3M)
                [12ms][42][info][gc          ] GC(7) Pause Young (Normal) (G1 Evacuation Pause) 50M->512K(1G) 2.0ms
                """.replace("\n", "\r\n"));
        // Under default AUTO, single numeric decorator [42] is ambiguous (pid vs tid) and never claims explicit PID.
        var parsed = new GcLogParser().parse(path, "g9", Files.size(path), 7);
        var input = parsed.input();
        assertEquals(7, input.lineCount());
        assertEquals(Files.size(path), input.byteSize());
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path))),
                input.fileHashSha256());
        assertNull(input.pid());
        assertTrue(parsed.warnings().stream().anyMatch(w -> w.contains("Ambiguous single numeric decorator")));
        // When explicitly declared as PID_ONLY, [42] is extracted as PID 42.
        var parsedPidOnly = new GcLogParser().parse(path, "g9", Files.size(path), 7, true,
                GcLogParser.NumericDecoratorLayout.PID_ONLY);
        assertEquals("42", parsedPidOnly.input().pid());
        assertEquals("INFERRED_FROM_EVENTS", input.collectorProvenance());
        assertEquals("2026-12-30T10:15:30.123+0000", input.firstTimestamp());
        var e = parsed.events().get(0);
        assertEquals(List.of(1, 7), e.evidence().rawLineRange());
        assertEquals(50, e.before());
        assertEquals(0.5, e.after());
        assertEquals(1024, e.capacity());
        assertEquals(5, e.deltas().size());
        assertEquals(1, e.deltas().get("Metaspace").after());
        assertEquals(4, e.deltas().get("Old").after());
    }

    @Test void distinguishesPidTidFromVaryingTidOnlyAndConflictingPid() throws Exception {
        // PID+TID with constant PID 917 and varying TIDs (918, 924, 925) must succeed and extract PID 917.
        var pidTid = analyze("""
                [2026-12-30T10:15:30.004+0000][0.004s][917][918][info][gc] Using G1
                [2026-12-30T10:15:31.000+0000][1.000s][917][924][info][gc] GC(0) Pause Young (Normal) (G1 Evacuation Pause) 50M->10M(128M) 2ms
                [2026-12-30T10:15:32.000+0000][2.000s][917][925][info][gc] GC(1) Pause Young (Normal) (G1 Evacuation Pause) 50M->10M(128M) 2ms
                [2026-12-30T10:15:33.000+0000][3.000s][917][924][info][gc] GC(2) Pause Young (Normal) (G1 Evacuation Pause) 50M->10M(128M) 2ms
                [2026-12-30T10:15:34.000+0000][4.000s][917][926][info][gc] GC(3) Pause Young (Normal) (G1 Evacuation Pause) 50M->10M(128M) 2ms
                """);
        assertEquals("SINGLE_FILE", pidTid.comparability().status());
        assertEquals("917", pidTid.inputs().get(0).pid());
        assertTrue(pidTid.refusals().isEmpty());

        // PID+TID where PID itself changes must be rejected as INCOMPARABLE_LOGS.
        var badPid = analyze("""
                [2026-12-30T10:15:30.004+0000][0.004s][917][918][info][gc] Using G1
                [2026-12-30T10:15:31.000+0000][1.000s][918][924][info][gc] GC(0) Pause Young (Normal) (G1 Evacuation Pause) 50M->10M(128M) 2ms
                """);
        refused(badPid, "INCOMPARABLE_LOGS");
        assertNull(badPid.inputs().get(0).pid());

        // TID-only with varying single numeric decorator must NOT mislabel TID as PID and must not falsely fail single file.
        var tidOnly = analyze("""
                [2026-12-30T10:15:30.004+0000][0.004s][938][info][gc] Using G1
                [2026-12-30T10:15:31.000+0000][1.000s][944][info][gc] GC(0) Pause Young (Normal) (G1 Evacuation Pause) 50M->10M(128M) 2ms
                [2026-12-30T10:15:32.000+0000][2.000s][945][info][gc] GC(1) Pause Young (Normal) (G1 Evacuation Pause) 50M->10M(128M) 2ms
                [2026-12-30T10:15:33.000+0000][3.000s][944][info][gc] GC(2) Pause Young (Normal) (G1 Evacuation Pause) 50M->10M(128M) 2ms
                [2026-12-30T10:15:34.000+0000][4.000s][946][info][gc] GC(3) Pause Young (Normal) (G1 Evacuation Pause) 50M->10M(128M) 2ms
                """);
        assertEquals("SINGLE_FILE", tidOnly.comparability().status());
        assertNull(tidOnly.inputs().get(0).pid());
        assertTrue(tidOnly.parseWarnings().stream().anyMatch(w -> w.contains("tid-only")));
        assertTrue(tidOnly.refusals().isEmpty());
    }

    @Test void nestedCycleKeepsBothPausesAndUndoSeparateFromStw() throws Exception {
        var r = analyze(HEADER + """
                [1s][info][gc] GC(3) Concurrent Mark Cycle
                [1.2s][info][gc,start] GC(3) Pause Remark
                [1.21s][info][gc] GC(3) Pause Remark 20M->18M(128M) 10ms
                [1.4s][info][gc,start] GC(3) Pause Cleanup
                [1.42s][info][gc] GC(3) Pause Cleanup 18M->17M(128M) 20ms
                [2s][info][gc] GC(3) Concurrent Mark Cycle 1000ms
                [3s][info][gc] GC(4) Concurrent Undo Cycle
                [4s][info][gc] GC(4) Concurrent Undo Cycle 1000ms
                """);
        assertEquals(4, r.summary().completeEvents());
        assertEquals(30, r.summary().stwPauseTotalMs());
        assertEquals(0.99, r.summary().nonGcPauseTimeRatio());
        var series = r.summary().series();
        assertEquals("G1_REMARK", series.get(0).gcEventType());
        assertEquals("G1_CLEANUP", series.get(1).gcEventType());
        assertFalse(series.get(2).isStwPause());
        assertNull(series.get(2).pauseMsTotal());
        assertEquals(2, series.get(2).eventCount());
        assertEquals(List.of(2, 7), r.evidence().get("ev-g1-7").rawLineRange());
    }

    @Test void factsRequireExplicitMarkers() throws Exception {
        var r = analyze(HEADER + """
                [1s][info][gc,start] GC(0) Pause Full (G1 Compaction Pause)
                [1s][info][gc] GC(0) To-space exhausted
                [1s][info][gc] GC(0) Evacuation Failure
                [1s][debug][gc,phases] GC(0) Evacuation Failure: 0.0ms
                [1.01s][info][gc] GC(0) Pause Full (G1 Compaction Pause) 45M->12M(256M) 10ms
                """);
        assertEquals(List.of("JVM_REPORTED_FULL_GC", "JVM_REPORTED_TO_SPACE_EXHAUSTED",
                "JVM_REPORTED_EVACUATION_FAILURE"), r.confirmedFacts().stream().map(f -> f.code()).toList());
        assertEquals(List.of(2, 6), r.evidence().get("ev-g1-6").rawLineRange());
        assertEquals(List.of(3, 3), r.evidence().get("ev-g1-3").rawLineRange());
    }
}
