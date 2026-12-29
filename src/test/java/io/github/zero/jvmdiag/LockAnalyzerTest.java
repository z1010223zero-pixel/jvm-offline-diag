package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.jstack.JstackAnalyzer;
import io.github.zero.jvmdiag.jstack.LockAnalyzer;
import io.github.zero.jvmdiag.model.JstackReport;
import io.github.zero.jvmdiag.model.ParsedDump;
import io.github.zero.jvmdiag.model.ParsedDump.ParsedThread;
import io.github.zero.jvmdiag.validate.SemanticValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies:
 * - DOT-004: wait-for graph keyed by unique per-dump thread instance identity (tid / nid+index).
 * - DOT-007: multiple HotSpot deadlock footer blocks in one dump are all preserved with exact
 *   non-overlapping line ranges and unique cycle attribution.
 * - Issue #3: JVM deadlock footer binding for duplicate thread names never attaches unrelated
 *   bystanders and records explicit ambiguity when lock IDs cannot uniquely disambiguate.
 * - Issue #2: ownable synchronizer wait-for edges require explicit Locked ownable synchronizers
 *   ownership proof AND untimed exclusive lock-acquire wait; unowned Condition/BlockingQueue parks,
 *   timed tryLock(timeout), diagnostic LockSupport.park(blocker), and acyclic chains never trigger
 *   false deadlocks.
 */
class LockAnalyzerTest {

    private final LockAnalyzer analyzer = new LockAnalyzer();
    private final ObjectMapper mapper = new ObjectMapper();
    private final JstackAnalyzer jstackAnalyzer = new JstackAnalyzer(mapper);
    private final SemanticValidator validator = new SemanticValidator(mapper);

    @Test
    void duplicateThreadNamesInAcyclicChainDoNotProduceFalseCycle() {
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

    @Test
    @SuppressWarnings("unchecked")
    void footerDuplicateThreadNameExcludesUnrelatedMonitorBystander(@TempDir Path tmp) throws Exception {
        String dumpText = """
                2026-12-28 10:00:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "worker" #11 prio=5 os_prio=0 tid=0x00007f0000000001 nid=0x101 waiting for monitor entry
                   java.lang.Thread.State: BLOCKED (on object monitor)
                \tat com.example.Deadlock.left(Deadlock.java:10)
                \t- waiting to lock <0x000000070000bbbb> (a java.lang.Object)
                \t- locked <0x000000070000aaaa> (a java.lang.Object)

                "worker" #12 prio=5 os_prio=0 tid=0x00007f0000000099 nid=0x199 runnable
                   java.lang.Thread.State: RUNNABLE
                \tat com.example.Healthy.process(Healthy.java:20)
                \t- locked <0x000000070000cccc> (a java.lang.Object)

                "peer" #13 prio=5 os_prio=0 tid=0x00007f0000000002 nid=0x102 waiting for monitor entry
                   java.lang.Thread.State: BLOCKED (on object monitor)
                \tat com.example.Deadlock.right(Deadlock.java:30)
                \t- waiting to lock <0x000000070000aaaa> (a java.lang.Object)
                \t- locked <0x000000070000bbbb> (a java.lang.Object)

                Found one Java-level deadlock:
                =============================
                "worker":
                  waiting to lock monitor 0x00007f0011110001 (object 0x000000070000bbbb, a java.lang.Object),
                  which is held by "peer"
                "peer":
                  waiting to lock monitor 0x00007f0011110002 (object 0x000000070000aaaa, a java.lang.Object),
                  which is held by "worker"

                Found 1 deadlock.
                """;
        Path file = tmp.resolve("footer_bystander.txt");
        Files.writeString(file, dumpText, StandardCharsets.UTF_8);

        JstackReport report = jstackAnalyzer.analyze(List.of(file), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(report, 12_288).isEmpty());
        assertEquals(1, report.confirmedFacts().size());
        JstackReport.ConfirmedFact fact = report.confirmedFacts().get(0);
        assertEquals("JVM_REPORTED_DEADLOCK", fact.code());

        List<Map<String, Object>> nodes = (List<Map<String, Object>>) fact.details().get("cycle_nodes");
        assertEquals(2, nodes.size(), "Only the 2 real deadlock participants should be bound");
        assertTrue(nodes.stream().anyMatch(n -> "0x00007f0000000001".equals(n.get("tid"))));
        assertTrue(nodes.stream().anyMatch(n -> "0x00007f0000000002".equals(n.get("tid"))));
        assertFalse(nodes.stream().anyMatch(n -> "0x00007f0000000099".equals(n.get("tid"))),
                "Unrelated same-name bystander must NEVER be bound as a confirmed deadlock node");
        assertNull(fact.details().get("ambiguous_thread_bindings"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void footerAmbiguousDuplicateNameRetainsFooterEvidenceWithoutGuessing(@TempDir Path tmp) throws Exception {
        String dumpText = """
                2026-12-28 10:00:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "worker" #11 prio=5 os_prio=0 tid=0x00007f0000000001 nid=0x101 waiting on condition
                   java.lang.Thread.State: WAITING
                \tat com.example.A.run(A.java:10)

                "worker" #12 prio=5 os_prio=0 tid=0x00007f0000000002 nid=0x102 waiting on condition
                   java.lang.Thread.State: WAITING
                \tat com.example.B.run(B.java:20)

                Found one Java-level deadlock:
                =============================
                "worker":
                  waiting to lock monitor 0x00007f0011110001,
                  which is held by "worker"

                Found 1 deadlock.
                """;
        Path file = tmp.resolve("footer_ambiguous.txt");
        Files.writeString(file, dumpText, StandardCharsets.UTF_8);

        JstackReport report = jstackAnalyzer.analyze(List.of(file), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(report, 12_288).isEmpty());
        assertEquals(1, report.confirmedFacts().size());
        JstackReport.ConfirmedFact fact = report.confirmedFacts().get(0);
        assertEquals("JVM_REPORTED_DEADLOCK", fact.code());
        assertEquals(1, fact.evidenceIds().size(), "Should keep only the trusted footer evidence");
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) fact.details().get("cycle_nodes");
        assertTrue(nodes.isEmpty(), "Must not guess a thread instance when duplicate names are ambiguous");
        List<String> ambiguous = (List<String>) fact.details().get("ambiguous_thread_bindings");
        assertNotNull(ambiguous);
        assertTrue(ambiguous.contains("worker"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void ownableSynchronizerCycleWithoutFooterIsVerifiedWhenOwnershipIsProven(@TempDir Path tmp) throws Exception {
        String dumpText = """
                2026-12-28 10:00:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "juc-1" #21 prio=5 os_prio=0 tid=0x00007f0000000101 nid=0x301 waiting on condition
                   java.lang.Thread.State: WAITING (parking)
                \tat jdk.internal.misc.Unsafe.park(java.base@17/Native Method)
                \t- parking to wait for  <0x0000000700002222> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)
                \tat java.util.concurrent.locks.ReentrantLock.lock(java.base@17/ReentrantLock.java:322)

                   Locked ownable synchronizers:
                \t- <0x0000000700001111> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)

                "juc-2" #22 prio=5 os_prio=0 tid=0x00007f0000000102 nid=0x302 waiting on condition
                   java.lang.Thread.State: WAITING (parking)
                \tat jdk.internal.misc.Unsafe.park(java.base@17/Native Method)
                \t- parking to wait for  <0x0000000700001111> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)
                \tat java.util.concurrent.locks.ReentrantLock.lock(java.base@17/ReentrantLock.java:322)

                   Locked ownable synchronizers:
                \t- <0x0000000700002222> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)
                """;
        Path file = tmp.resolve("juc_deadlock_no_footer.txt");
        Files.writeString(file, dumpText, StandardCharsets.UTF_8);

        JstackReport report = jstackAnalyzer.analyze(List.of(file), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(report, 12_288).isEmpty());
        assertEquals(1, report.confirmedFacts().size());
        JstackReport.ConfirmedFact fact = report.confirmedFacts().get(0);
        assertEquals("VERIFIED_LOCK_CYCLE", fact.code());
        List<String> edgeTypes = (List<String>) fact.details().get("lock_edge_types");
        assertEquals(List.of("ownable_synchronizer"), edgeTypes);
    }

    @Test
    void unownedParkAndAcyclicOwnableSynchronizerDoNotTriggerFalseDeadlock(@TempDir Path tmp) throws Exception {
        String dumpText = """
                2026-12-28 10:00:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "cond-waiter" #21 prio=5 os_prio=0 tid=0x00007f0000000201 nid=0x401 waiting on condition
                   java.lang.Thread.State: WAITING (parking)
                \tat jdk.internal.misc.Unsafe.park(java.base@17/Native Method)
                \t- parking to wait for  <0x0000000700009999> (a java.util.concurrent.locks.AbstractQueuedSynchronizer$ConditionObject)
                \tat java.util.concurrent.LinkedBlockingQueue.take(java.base@17/LinkedBlockingQueue.java:433)

                   Locked ownable synchronizers:
                \t- None

                "juc-waiter" #22 prio=5 os_prio=0 tid=0x00007f0000000202 nid=0x402 waiting on condition
                   java.lang.Thread.State: WAITING (parking)
                \tat jdk.internal.misc.Unsafe.park(java.base@17/Native Method)
                \t- parking to wait for  <0x0000000700008888> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)
                \tat java.util.concurrent.locks.ReentrantLock.lock(java.base@17/ReentrantLock.java:322)

                   Locked ownable synchronizers:
                \t- None

                "juc-healthy-owner" #23 prio=5 os_prio=0 tid=0x00007f0000000203 nid=0x403 runnable
                   java.lang.Thread.State: RUNNABLE
                \tat com.example.Work.compute(Work.java:55)

                   Locked ownable synchronizers:
                \t- <0x0000000700008888> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)
                """;
        Path file = tmp.resolve("juc_negative.txt");
        Files.writeString(file, dumpText, StandardCharsets.UTF_8);

        JstackReport report = jstackAnalyzer.analyze(List.of(file), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(report, 12_288).isEmpty());
        assertTrue(report.confirmedFacts().isEmpty(),
                "Unowned ConditionObject park and acyclic JUC wait must NEVER produce a deadlock fact");
    }

    @Test
    void timedTryLockAndDiagnosticParkBlockerDoNotTriggerFalseDeadlock(@TempDir Path tmp) throws Exception {
        String timedTryLockDump = """
                2026-12-28 10:00:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "try-1" #31 prio=5 os_prio=0 tid=0x00007f0000000301 nid=0x501 waiting on condition
                   java.lang.Thread.State: TIMED_WAITING (parking)
                \tat jdk.internal.misc.Unsafe.park(java.base@17/Native Method)
                \t- parking to wait for  <0x0000000700004444> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)
                \tat java.util.concurrent.locks.LockSupport.parkNanos(java.base@17/LockSupport.java:252)
                \tat java.util.concurrent.locks.AbstractQueuedSynchronizer.acquire(java.base@17/AbstractQueuedSynchronizer.java:717)
                \tat java.util.concurrent.locks.ReentrantLock.tryLock(java.base@17/ReentrantLock.java:427)

                   Locked ownable synchronizers:
                \t- <0x0000000700003333> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)

                "try-2" #32 prio=5 os_prio=0 tid=0x00007f0000000302 nid=0x502 waiting on condition
                   java.lang.Thread.State: TIMED_WAITING (parking)
                \tat jdk.internal.misc.Unsafe.park(java.base@17/Native Method)
                \t- parking to wait for  <0x0000000700003333> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)
                \tat java.util.concurrent.locks.LockSupport.parkNanos(java.base@17/LockSupport.java:252)
                \tat java.util.concurrent.locks.AbstractQueuedSynchronizer.acquire(java.base@17/AbstractQueuedSynchronizer.java:717)
                \tat java.util.concurrent.locks.ReentrantLock.tryLock(java.base@17/ReentrantLock.java:427)

                   Locked ownable synchronizers:
                \t- <0x0000000700004444> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)
                """;
        Path fTimed = tmp.resolve("timed_trylock.txt");
        Files.writeString(fTimed, timedTryLockDump, StandardCharsets.UTF_8);

        JstackReport timedReport = jstackAnalyzer.analyze(List.of(fTimed), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(timedReport, 12_288).isEmpty());
        assertTrue(timedReport.confirmedFacts().isEmpty(),
                "TIMED_WAITING tryLock(timeout) must NEVER be misclassified as a confirmed deadlock");

        String diagnosticParkDump = """
                2026-12-28 10:00:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "park-1" #41 prio=5 os_prio=0 tid=0x00007f0000000401 nid=0x601 waiting on condition
                   java.lang.Thread.State: WAITING (parking)
                \tat jdk.internal.misc.Unsafe.park(java.base@17/Native Method)
                \t- parking to wait for  <0x0000000700006666> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)
                \tat java.util.concurrent.locks.LockSupport.park(java.base@17/LockSupport.java:211)
                \tat com.example.CustomScheduler.awaitPermit(CustomScheduler.java:42)

                   Locked ownable synchronizers:
                \t- <0x0000000700005555> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)

                "park-2" #42 prio=5 os_prio=0 tid=0x00007f0000000402 nid=0x602 waiting on condition
                   java.lang.Thread.State: WAITING (parking)
                \tat jdk.internal.misc.Unsafe.park(java.base@17/Native Method)
                \t- parking to wait for  <0x0000000700005555> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)
                \tat java.util.concurrent.locks.LockSupport.park(java.base@17/LockSupport.java:211)
                \tat com.example.CustomScheduler.awaitPermit(CustomScheduler.java:42)

                   Locked ownable synchronizers:
                \t- <0x0000000700006666> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)
                """;
        Path fDiag = tmp.resolve("diagnostic_park.txt");
        Files.writeString(fDiag, diagnosticParkDump, StandardCharsets.UTF_8);

        JstackReport diagReport = jstackAnalyzer.analyze(List.of(fDiag), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(diagReport, 12_288).isEmpty());
        assertTrue(diagReport.confirmedFacts().isEmpty(),
                "Diagnostic-only LockSupport.park(blocker) without lock-acquire frames must NOT emit a deadlock");
    }

    @Test
    @SuppressWarnings("unchecked")
    void realJdk17ReentrantLockDeadlockWithAndWithoutFooter(@TempDir Path tmp) throws Exception {
        Path realFixture = Path.of("fixtures/jstack/bt05_reentrant_lock_deadlock/dump1.txt");
        assertTrue(Files.exists(realFixture), "Real HotSpot JDK 17 ReentrantLock fixture must exist");

        // 1. Full real dump with HotSpot deadlock footer -> JVM_REPORTED_DEADLOCK
        JstackReport withFooter = jstackAnalyzer.analyze(List.of(realFixture), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(withFooter, 12_288).isEmpty());
        assertEquals(1, withFooter.confirmedFacts().size());
        JstackReport.ConfirmedFact footerFact = withFooter.confirmedFacts().get(0);
        assertEquals("JVM_REPORTED_DEADLOCK", footerFact.code());
        List<Map<String, Object>> footerNodes = (List<Map<String, Object>>) footerFact.details().get("cycle_nodes");
        Set<Object> footerNames = footerNodes.stream().map(n -> n.get("thread_name")).collect(Collectors.toSet());
        assertEquals(Set.of("juc-billing-1", "juc-billing-2"), footerNames);

        // 2. Same real HotSpot dump with deadlock footer stripped -> VERIFIED_LOCK_CYCLE (ownable_synchronizer)
        String raw = Files.readString(realFixture, StandardCharsets.UTF_8);
        int footerIdx = raw.indexOf("Found one Java-level deadlock:");
        assertTrue(footerIdx > 0, "Real fixture must contain HotSpot deadlock footer");
        Path stripped = tmp.resolve("bt05_no_footer.txt");
        Files.writeString(stripped, raw.substring(0, footerIdx), StandardCharsets.UTF_8);

        JstackReport noFooter = jstackAnalyzer.analyze(List.of(stripped), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(noFooter, 12_288).isEmpty());
        assertEquals(1, noFooter.confirmedFacts().size());
        JstackReport.ConfirmedFact cycleFact = noFooter.confirmedFacts().get(0);
        assertEquals("VERIFIED_LOCK_CYCLE", cycleFact.code());
        assertEquals(List.of("ownable_synchronizer"), cycleFact.details().get("lock_edge_types"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void realJdk17DualDeadlockPreservesBothFooterCyclesAndExactLineRanges() throws Exception {
        // DOT-007: Real HotSpot JDK 17 jstack -l dump containing TWO independent deadlock cycles
        // ("Found one Java-level deadlock:" emitted twice before "Found 2 deadlocks.").
        Path realDualFixture = Path.of("fixtures/jstack/bt06_dual_deadlock/dump1.txt");
        assertTrue(Files.exists(realDualFixture), "Real HotSpot JDK 17 dual-deadlock fixture must exist");

        JstackReport report = jstackAnalyzer.analyze(List.of(realDualFixture), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(report, 12_288).isEmpty());

        List<JstackReport.ConfirmedFact> footerFacts = report.confirmedFacts().stream()
                .filter(f -> "JVM_REPORTED_DEADLOCK".equals(f.code()))
                .toList();
        assertEquals(2, footerFacts.size(),
                "Both independent JVM deadlock footer cycles must be preserved without overwriting");

        // Pin exact non-overlapping footer evidence line ranges for bt06_dual_deadlock/dump1.txt
        String evId1 = footerFacts.get(0).evidenceIds().get(0);
        String evId2 = footerFacts.get(1).evidenceIds().get(0);
        assertNotEquals(evId1, evId2);
        List<Integer> range1 = report.evidence().get(evId1).rawLineRange();
        List<Integer> range2 = report.evidence().get(evId2).rawLineRange();
        assertEquals(List.of(165, 188), range1, "First deadlock footer range must match exact fixture lines");
        assertEquals(List.of(190, 215), range2, "Second deadlock footer range must match exact fixture lines");

        // Verify unique thread attribution for each cycle
        Set<Set<Object>> cycleThreadSets = footerFacts.stream()
                .map(f -> ((List<Map<String, Object>>) f.details().get("cycle_nodes")).stream()
                        .map(n -> n.get("thread_name"))
                        .collect(Collectors.toSet()))
                .collect(Collectors.toSet());
        assertEquals(
                Set.of(Set.of("cycle1-alpha", "cycle1-beta"), Set.of("cycle2-gamma", "cycle2-delta")),
                cycleThreadSets,
                "Each deadlock fact must uniquely attribute its own cycle participants"
        );
    }

    @Test
    void conflictingDuplicateTidInMalformedDumpRefusesCycleInferenceWithoutCrossAttribution(@TempDir Path tmp) throws Exception {
        // Malformed/concatenated dump where two distinct thread blocks share the SAME tid=0x00007f0000009999,
        // plus an independent non-conflicting monitor deadlock pair in the same dump.
        String dump = """
                2026-12-29 02:20:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "dup-alpha" #10 prio=5 os_prio=0 tid=0x00007f0000009999 nid=0x501 waiting for monitor entry
                   java.lang.Thread.State: BLOCKED (on object monitor)
                \tat com.example.Dup.stepA(Dup.java:10)
                \t- waiting to lock <0x000000070000aa02> (a java.lang.Object)
                \t- locked <0x000000070000aa01> (a java.lang.Object)

                "dup-beta" #11 prio=5 os_prio=0 tid=0x00007f0000009999 nid=0x502 waiting for monitor entry
                   java.lang.Thread.State: BLOCKED (on object monitor)
                \tat com.example.Dup.stepB(Dup.java:20)
                \t- waiting to lock <0x000000070000aa01> (a java.lang.Object)
                \t- locked <0x000000070000aa02> (a java.lang.Object)

                "clean-one" #20 prio=5 os_prio=0 tid=0x00007f0000008001 nid=0x601 waiting for monitor entry
                   java.lang.Thread.State: BLOCKED (on object monitor)
                \tat com.example.Clean.one(Clean.java:11)
                \t- waiting to lock <0x000000070000bb02> (a java.lang.Object)
                \t- locked <0x000000070000bb01> (a java.lang.Object)

                "clean-two" #21 prio=5 os_prio=0 tid=0x00007f0000008002 nid=0x602 waiting for monitor entry
                   java.lang.Thread.State: BLOCKED (on object monitor)
                \tat com.example.Clean.two(Clean.java:22)
                \t- waiting to lock <0x000000070000bb01> (a java.lang.Object)
                \t- locked <0x000000070000bb02> (a java.lang.Object)
                """;

        Path dumpFile = tmp.resolve("dup_tid_malformed.txt");
        Files.writeString(dumpFile, dump, StandardCharsets.UTF_8);

        JstackAnalyzer fullAnalyzer = new JstackAnalyzer(mapper);
        JstackReport report = fullAnalyzer.analyze(List.of(dumpFile), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(report, 12_288).isEmpty());

        // Conflicting dup-alpha/dup-beta MUST NOT be inferred as a VERIFIED_LOCK_CYCLE
        assertEquals(1, report.confirmedFacts().size(), "Only the non-conflicting clean-one/clean-two cycle may be confirmed");
        var fact = report.confirmedFacts().get(0);
        assertEquals("VERIFIED_LOCK_CYCLE", fact.code());
        assertTrue(fact.summary().contains("clean-one") && fact.summary().contains("clean-two"));
        assertFalse(fact.summary().contains("dup-alpha") || fact.summary().contains("dup-beta"));

        // Explicit conservative refusal must be emitted referencing conflicting thread evidence
        assertTrue(report.refusals().stream().anyMatch(r ->
                "INSUFFICIENT_EVIDENCE".equals(r.code())
                        && r.reason().contains("tid=0x00007f0000009999")
                        && r.evidenceIds().size() == 2));

        // Non-conflicting control: when dup-beta has a distinct tid, both cycles are cleanly confirmed with zero refusals
        Path cleanControlFile = tmp.resolve("distinct_tid_control.txt");
        Files.writeString(cleanControlFile, dump.replace("tid=0x00007f0000009999 nid=0x502", "tid=0x00007f0000009998 nid=0x502"), StandardCharsets.UTF_8);
        JstackReport controlReport = fullAnalyzer.analyze(List.of(cleanControlFile), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(controlReport, 12_288).isEmpty());
        assertEquals(2, controlReport.confirmedFacts().size(), "Distinct-tid control must detect both independent cycles");
        assertTrue(controlReport.refusals().isEmpty(), "Distinct-tid control must emit zero refusals");
    }

    @Test
    void conflictingThreadLockClaimIntersectsNormalThreadsSuppressesMonitorJucCycleAndTopNHolder(@TempDir Path tmp) throws Exception {
        String normalAndCleanBlocks =
                "\"norm-m1\" #11 prio=5 tid=0x00007f0000001001 nid=0x201 waiting for monitor entry\n"
                + "   java.lang.Thread.State: BLOCKED (on object monitor)\n"
                + "\tat com.example.Mon.a(Mon.java:10)\n"
                + "\t- waiting to lock <0x0000000700001112> (a java.lang.Object)\n"
                + "\t- locked <0x0000000700001111> (a java.lang.Object)\n\n"
                + "\"norm-m2\" #12 prio=5 tid=0x00007f0000001002 nid=0x202 waiting for monitor entry\n"
                + "   java.lang.Thread.State: BLOCKED (on object monitor)\n"
                + "\tat com.example.Mon.b(Mon.java:20)\n"
                + "\t- waiting to lock <0x0000000700001111> (a java.lang.Object)\n"
                + "\t- locked <0x0000000700001112> (a java.lang.Object)\n\n"
                + "\"norm-j1\" #13 prio=5 tid=0x00007f0000001003 nid=0x203 waiting on condition\n"
                + "   java.lang.Thread.State: WAITING (parking)\n"
                + "\tat jdk.internal.misc.Unsafe.park(java.base@17.0.21/Native Method)\n"
                + "\t- parking to wait for  <0x0000000700002223> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)\n"
                + "\tat java.util.concurrent.locks.LockSupport.park(java.base@17.0.21/LockSupport.java:211)\n"
                + "\tat java.util.concurrent.locks.AbstractQueuedSynchronizer.acquire(java.base@17.0.21/AbstractQueuedSynchronizer.java:715)\n"
                + "\tat java.util.concurrent.locks.ReentrantLock.lock(java.base@17.0.21/ReentrantLock.java:322)\n"
                + "   Locked ownable synchronizers:\n"
                + "\t- <0x0000000700002222> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)\n\n"
                + "\"norm-j2\" #14 prio=5 tid=0x00007f0000001004 nid=0x204 waiting on condition\n"
                + "   java.lang.Thread.State: WAITING (parking)\n"
                + "\tat jdk.internal.misc.Unsafe.park(java.base@17.0.21/Native Method)\n"
                + "\t- parking to wait for  <0x0000000700002222> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)\n"
                + "\tat java.util.concurrent.locks.LockSupport.park(java.base@17.0.21/LockSupport.java:211)\n"
                + "\tat java.util.concurrent.locks.AbstractQueuedSynchronizer.acquire(java.base@17.0.21/AbstractQueuedSynchronizer.java:715)\n"
                + "\tat java.util.concurrent.locks.ReentrantLock.lock(java.base@17.0.21/ReentrantLock.java:322)\n"
                + "   Locked ownable synchronizers:\n"
                + "\t- <0x0000000700002223> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)\n\n"
                + "\"clean-x\" #15 prio=5 tid=0x00007f0000001005 nid=0x205 waiting for monitor entry\n"
                + "   java.lang.Thread.State: BLOCKED (on object monitor)\n"
                + "\tat com.example.Clean.x(Clean.java:10)\n"
                + "\t- waiting to lock <0x0000000700003332> (a java.lang.Object)\n"
                + "\t- locked <0x0000000700003331> (a java.lang.Object)\n\n"
                + "\"clean-y\" #16 prio=5 tid=0x00007f0000001006 nid=0x206 waiting for monitor entry\n"
                + "   java.lang.Thread.State: BLOCKED (on object monitor)\n"
                + "\tat com.example.Clean.y(Clean.java:20)\n"
                + "\t- waiting to lock <0x0000000700003331> (a java.lang.Object)\n"
                + "\t- locked <0x0000000700003332> (a java.lang.Object)\n";

        String conflictingOverlapBlocks =
                "\"dup-1\" #21 prio=5 tid=0x00007f0000009999 nid=0x299 runnable\n"
                + "   java.lang.Thread.State: RUNNABLE\n"
                + "\tat com.example.Dup.run(Dup.java:10)\n"
                + "\t- locked <0x0000000700001111> (a java.lang.Object)\n"
                + "   Locked ownable synchronizers:\n"
                + "\t- <0x0000000700002222> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)\n\n"
                + "\"dup-2\" #22 prio=5 tid=0x00007f0000009999 nid=0x29a runnable\n"
                + "   java.lang.Thread.State: RUNNABLE\n"
                + "\tat com.example.Dup.other(Dup.java:20)\n\n";

        String header = "2026-12-29 12:10:00\nFull thread dump OpenJDK 64-Bit Server VM (17.0.21):\n\n";

        Path malformedFile = tmp.resolve("malformed_overlap.txt");
        Files.writeString(malformedFile, header + conflictingOverlapBlocks + normalAndCleanBlocks, StandardCharsets.UTF_8);

        JstackAnalyzer fullAnalyzer = new JstackAnalyzer(mapper);
        JstackReport malformedReport = fullAnalyzer.analyze(List.of(malformedFile), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(malformedReport, 12_288).isEmpty());

        assertTrue(malformedReport.refusals().stream().anyMatch(r -> "INSUFFICIENT_EVIDENCE".equals(r.code())),
                "Duplicate tid must emit INSUFFICIENT_EVIDENCE refusal");

        // Only the disjoint clean-x <-> clean-y cycle may be reported
        assertEquals(1, malformedReport.confirmedFacts().size(),
                "Intersecting monitor and JUC cycles must be suppressed when conflicting block also claims their locks");
        assertTrue(malformedReport.confirmedFacts().get(0).summary().contains("clean-x")
                && malformedReport.confirmedFacts().get(0).summary().contains("clean-y"));

        // Top-N contention for 0x0000000700001111 must NOT attribute holder_thread to norm-m1 or dup-1
        var overlapTop = malformedReport.summary().lockContentionTop().stream()
                .filter(c -> "0x0000000700001111".equals(c.lockId()))
                .findFirst().orElseThrow();
        assertNull(overlapTop.holderThread(),
                "Ambiguously claimed monitor lock must have null holderThread in summary.lock_contention_top");
        var cleanTop = malformedReport.summary().lockContentionTop().stream()
                .filter(c -> "0x0000000700003331".equals(c.lockId()))
                .findFirst().orElseThrow();
        assertEquals("clean-x", cleanTop.holderThread());

        // Control: without conflicting overlap blocks, all 3 cycles & norm-m1 Top-N holder are detected
        Path cleanControlFile = tmp.resolve("clean_control.txt");
        Files.writeString(cleanControlFile, header + normalAndCleanBlocks, StandardCharsets.UTF_8);
        JstackReport controlReport = fullAnalyzer.analyze(List.of(cleanControlFile), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(controlReport, 12_288).isEmpty());
        assertTrue(controlReport.refusals().isEmpty());
        assertEquals(3, controlReport.confirmedFacts().size(),
                "Control without conflicting overlap must detect monitor, JUC, and disjoint clean cycles");
        var controlTop = controlReport.summary().lockContentionTop().stream()
                .filter(c -> "0x0000000700001111".equals(c.lockId()))
                .findFirst().orElseThrow();
        assertEquals("norm-m1", controlTop.holderThread());
    }
}
