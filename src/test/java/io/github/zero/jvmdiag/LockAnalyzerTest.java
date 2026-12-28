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

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies:
 * - DOT-004: wait-for graph keyed by unique per-dump thread instance identity (tid / nid+index).
 * - Issue #3: JVM deadlock footer binding for duplicate thread names never attaches unrelated
 *   bystanders and records explicit ambiguity when lock IDs cannot uniquely disambiguate.
 * - Issue #2: ownable synchronizer wait-for edges require explicit Locked ownable synchronizers
 *   ownership proof; unowned Condition/BlockingQueue parks, healthy waits, and acyclic chains
 *   never trigger false deadlocks.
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
        // Two threads named "worker":
        // - tid=0x00007f0000000001 holds 0x000000070000aaaa and waits on 0x000000070000bbbb (REAL participant)
        // - tid=0x00007f0000000099 holds unrelated 0x000000070000cccc (INNOCENT BYSTANDER)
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
        // Two threads named "worker" and footer gives NO lock object IDs to disambiguate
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
        // Negative cases for Issue #2:
        // 1. ConditionObject park with NO exclusive owner
        // 2. Acyclic JUC lock wait where owner is healthy RUNNABLE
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
}
