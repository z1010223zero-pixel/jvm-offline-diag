package io.github.zero.jvmdiag;

import io.github.zero.jvmdiag.jstack.LockAnalyzer;
import io.github.zero.jvmdiag.model.ParsedDump;
import io.github.zero.jvmdiag.model.ParsedDump.ParsedThread;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies DOT-004: LockAnalyzer must key wait-for graph nodes by unique per-dump thread
 * instance identity (tid / nid+index), never by thread display name alone.
 */
class LockAnalyzerTest {

    private final LockAnalyzer analyzer = new LockAnalyzer();

    @Test
    void duplicateThreadNamesInAcyclicChainDoNotProduceFalseCycle() {
        // Chain: T1("dup-worker", tid=0x1) waits on L1 held by T2("mid", tid=0x2),
        // which waits on L2 held by T3("dup-worker", tid=0x3) (holds L2, waits on nothing).
        // Under display-name projection this folds into dup-worker -> mid -> dup-worker (FALSE cycle).
        // Under unique instance keys it is strictly acyclic.
        ParsedThread t1 = new ParsedThread(
                0, "dup-worker", "0x00007f0000000001", "0x101", "BLOCKED",
                5, 10, List.of("\"dup-worker\" tid=0x00007f0000000001 nid=0x101"),
                List.of("com.example.Svc.a(Svc.java:10)"),
                List.of(), List.of("0x00000000aaaa0001"), List.of()
        );
        ParsedThread t2 = new ParsedThread(
                1, "mid", "0x00007f0000000002", "0x102", "BLOCKED",
                12, 18, List.of("\"mid\" tid=0x00007f0000000002 nid=0x102"),
                List.of("com.example.Svc.b(Svc.java:20)"),
                List.of("0x00000000aaaa0001"), List.of("0x00000000aaaa0002"), List.of()
        );
        ParsedThread t3 = new ParsedThread(
                2, "dup-worker", "0x00007f0000000003", "0x103", "RUNNABLE",
                20, 25, List.of("\"dup-worker\" tid=0x00007f0000000003 nid=0x103"),
                List.of("com.example.Svc.c(Svc.java:30)"),
                List.of("0x00000000aaaa0002"), List.of(), List.of()
        );

        ParsedDump dump = new ParsedDump(
                "d1", "a".repeat(64), "2026-12-28 10:00:00",
                LocalDateTime.of(2026, 12, 28, 10, 0, 0),
                "Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1)",
                null, 30, 500, List.of(t1, t2, t3), List.of(), List.of()
        );

        LockAnalyzer.LockAnalysisResult res = analyzer.analyze(List.of(dump), true);
        assertTrue(res.confirmedFacts().isEmpty(),
                "Acyclic chain with duplicate display names must NOT emit a false VERIFIED_LOCK_CYCLE");
    }

    @Test
    void duplicateThreadNamesInRealCycleAreDetectedWithDistinctInstances() {
        // Real 2-node cycle between TWO distinct threads that happen to share display name "dup-worker"
        ParsedThread t1 = new ParsedThread(
                0, "dup-worker", "0x00007f0000000011", "0x201", "BLOCKED",
                5, 10, List.of("\"dup-worker\" tid=0x00007f0000000011 nid=0x201"),
                List.of("com.example.Svc.x(Svc.java:40)"),
                List.of("0x00000000bbbb0001"), List.of("0x00000000bbbb0002"), List.of()
        );
        ParsedThread t2 = new ParsedThread(
                1, "dup-worker", "0x00007f0000000012", "0x202", "BLOCKED",
                12, 18, List.of("\"dup-worker\" tid=0x00007f0000000012 nid=0x202"),
                List.of("com.example.Svc.y(Svc.java:50)"),
                List.of("0x00000000bbbb0002"), List.of("0x00000000bbbb0001"), List.of()
        );

        ParsedDump dump = new ParsedDump(
                "d1", "b".repeat(64), "2026-12-28 10:00:00",
                LocalDateTime.of(2026, 12, 28, 10, 0, 0),
                "Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1)",
                null, 25, 450, List.of(t1, t2), List.of(), List.of()
        );

        LockAnalyzer.LockAnalysisResult res = analyzer.analyze(List.of(dump), true);
        assertEquals(1, res.confirmedFacts().size(), "Real cycle between same-named threads must be detected");
        assertEquals("VERIFIED_LOCK_CYCLE", res.confirmedFacts().get(0).code());
        assertEquals(2, res.confirmedFacts().get(0).evidenceIds().size());
    }
}
