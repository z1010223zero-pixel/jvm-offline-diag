package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.jstack.JstackAnalyzer;
import io.github.zero.jvmdiag.model.JstackReport;
import io.github.zero.jvmdiag.model.JstackReport.ThreadPoolSummary;
import io.github.zero.jvmdiag.validate.SemanticValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class JstackEdgeAndLockGraphMatrixTest {
    private static final String HEADER = "2026-12-28 05:33:35\nFull thread dump OpenJDK 64-Bit Server VM (17):\n";
    private static final String LOCK = "java.util.concurrent.locks.ReentrantLock.lock";
    private static final String SYNC = " (a java.util.concurrent.locks.ReentrantLock$NonfairSync)";
    private final ObjectMapper mapper = new ObjectMapper();
    @TempDir Path dir;

    private JstackReport analyze(String body, int cap) throws Exception {
        Path dump = Files.writeString(dir.resolve("dump.txt"), HEADER + body);
        var options = new JstackAnalyzer.Options(false, cap, 30, 50_000_000L, 500_000);
        var report = new JstackAnalyzer(mapper).analyze(List.of(dump), options);
        assertEquals(List.of(), new SemanticValidator(mapper).validate(report, cap));
        int bytes = mapper.writeValueAsString(report).getBytes(StandardCharsets.UTF_8).length;
        assertTrue(bytes <= cap);
        if (report.truncationSummary() != null) {
            assertEquals(cap, report.truncationSummary().maxBytes());
            assertEquals(bytes, report.truncationSummary().actualBytes());
        }
        return report;
    }

    private static String thread(int id, String name, String state) {
        return "\"%s\" #%d prio=5 tid=0x%x nid=0x%x%n   java.lang.Thread.State: %s%n"
                .formatted(name, id, id, id + 100, state);
    }

    // Worker i owns lock i and waits for (i + 1) mod n. Odd locks are ownable synchronizers.
    private static String ring(int n, boolean footer, String frames) {
        var dump = new StringBuilder();
        var section = new StringBuilder("Found one Java-level deadlock:\n=============================\n");
        for (int i = 0; i < n; i++) {
            int next = (i + 1) % n;
            String held = "0xa" + i;
            String wanted = "0xa" + next;
            boolean park = next % 2 == 1;
            dump.append(thread(i + 1, "worker-" + i, park ? "WAITING" : "BLOCKED"));
            section.append("\"worker-").append(i).append("\":\n");
            if (park) {
                dump.append("    at java.util.concurrent.locks.LockSupport.park(LockSupport.java:211)\n")
                        .append("    - parking to wait for <").append(wanted).append(">").append(SYNC).append("\n")
                        .append("    at ").append(LOCK).append("(ReentrantLock.java:322)\n");
                section.append("  waiting for ownable synchronizer ").append(wanted).append(",").append(SYNC);
            } else {
                dump.append("    at demo.Work.enter(Work.java:9)\n    - waiting to lock <").append(wanted).append(">\n");
                section.append("  waiting to lock monitor 0xb").append(i).append(" (object ").append(wanted)
                        .append(", a java.lang.Object),");
            }
            section.append("\n  which is held by \"worker-").append(next).append("\"\n");
            dump.append(frames).append("    at demo.Work.run(Work.java:5)\n");
            if (i % 2 == 0) {
                dump.append("    - locked <").append(held).append(">\n");
            } else {
                dump.append("\n   Locked ownable synchronizers:\n    - <").append(held).append(">").append(SYNC).append("\n");
            }
            dump.append("\n");
        }
        if (footer) dump.append(section).append("Found 1 deadlock.\n");
        return dump.toString();
    }

    @ParameterizedTest
    @CsvSource({"3,false", "3,true", "4,false", "4,true"})
    void mixedCycleIsReportedExactlyOnce(int n, boolean footer) throws Exception {
        var report = analyze(ring(n, footer, ""), 12_288);
        assertEquals(1, report.confirmedFacts().size());
        var fact = report.confirmedFacts().get(0);
        assertEquals(footer ? "JVM_REPORTED_DEADLOCK" : "VERIFIED_LOCK_CYCLE", fact.code());
        assertEquals(n + (footer ? 1 : 0), new HashSet<>(fact.evidenceIds()).size());
        assertEquals(IntStream.range(0, n).mapToObj(i -> "worker-" + i).toList(),
                fact.details().get(footer ? "involved_threads" : "cycle_threads"));
        if (footer) {
            assertEquals(n, ((List<?>) fact.details().get("cycle_nodes")).size());
        } else {
            assertEquals(IntStream.range(0, n).mapToObj(i -> "0xa" + ((i + 1) % n)).toList(),
                    fact.details().get("cycle_lock_ids"));
            assertEquals(Set.of("monitor", "ownable_synchronizer"),
                    new HashSet<>((List<?>) fact.details().get("lock_edge_types")));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"demo.RetryReentrantLock.lockBackoff", "demo.ReentrantLock.lock",
            "java.util.concurrent.locks.AbstractQueuedSynchronizer.acquireShared"})
    void parkWithoutExclusiveAcquisitionDoesNotCloseCycle(String caller) throws Exception {
        var report = analyze(ring(3, false, "").replace(LOCK, caller), 12_288);
        assertFalse(report.budgetExceeded());
        assertTrue(report.confirmedFacts().isEmpty());
    }

    @Test
    void moduleQualifiedInterruptibleLockStillClosesCycle() throws Exception {
        String body = ring(3, false, "").replace(LOCK, "java.base@17/" + LOCK + "Interruptibly");
        var report = analyze(body, 12_288);
        assertEquals("VERIFIED_LOCK_CYCLE", report.confirmedFacts().get(0).code());
    }

    @ParameterizedTest
    @CsvSource({
            "3,demo.LockSupport.parkNanosHelper",
            "3,demo.LockSupport.parkUntilDeadline",
            "3,demo.ConditionObject.awaitReady",
            "3,demo.Retry.tryAcquireNanosWrapper",
            "4,demo.Retry.doAcquireNanosStep"
    })
    void lookalikeApplicationCallerBelowExclusiveAcquireDoesNotSuppressCycle(int n, String appCaller) throws Exception {
        String body = ring(n, false, "    at " + appCaller + "(App.java:42)\n");
        var report = analyze(body, 12_288);
        assertEquals(1, report.confirmedFacts().size());
        var fact = report.confirmedFacts().get(0);
        assertEquals("VERIFIED_LOCK_CYCLE", fact.code());
        assertEquals(IntStream.range(0, n).mapToObj(i -> "worker-" + i).toList(),
                fact.details().get("cycle_threads"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "java.base@17/java.util.concurrent.locks.LockSupport.parkNanos",
            "java.util.concurrent.locks.LockSupport.parkUntil",
            "java.base@17/java.util.concurrent.locks.AbstractQueuedSynchronizer.tryAcquireNanos",
            "java.util.concurrent.locks.AbstractQueuedSynchronizer.doAcquireNanos",
            "java.base@17/java.util.concurrent.locks.AbstractQueuedSynchronizer$ConditionObject.await",
            "java.util.concurrent.locks.AbstractQueuedSynchronizer$ConditionObject.awaitUninterruptibly",
            "java.base@17/java.util.concurrent.locks.ReentrantLock.tryLock"
    })
    void realJdkTimedOrConditionWaitFrameExcludesCycle(String excludedJdkFrame) throws Exception {
        String body = ring(3, false, "    at " + excludedJdkFrame + "(Lock.java:99)\n");
        var report = analyze(body, 12_288);
        assertFalse(report.budgetExceeded());
        assertTrue(report.confirmedFacts().isEmpty());
    }

    @Test
    void spinningOwnersAndStarvedWaitersDoNotProveDeadlock() throws Exception {
        var body = new StringBuilder();
        for (int i = 1; i <= 2; i++) {
            body.append(thread(i, "retry-" + i, "RUNNABLE"))
                    .append("    at java.lang.Thread.yield(Native Method)\n    at demo.Retry.spin(Retry.java:5)\n")
                    .append("    - locked <0xc").append(i).append(">\n");
        }
        for (int i = 3; i <= 8; i++) {
            body.append(thread(i, "starved-" + i, "BLOCKED"))
                    .append("    at demo.Retry.enter(Retry.java:8)\n    - waiting to lock <0xc1>\n");
        }
        var report = analyze(body.toString(), 12_288);
        assertFalse(report.budgetExceeded());
        assertTrue(report.confirmedFacts().isEmpty());
        var hotspot = report.summary().lockContentionTop().get(0);
        assertEquals("retry-1", hotspot.holderThread());
        assertEquals(6, hotspot.waiterCount());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ForkJoinPool.commonPool-worker-", "ForkJoinPool-2-worker-",
            "HikariPool-1 connection adder-", "http-nio-8080-exec-", "tomcat-handler-",
            "reactor-http-nio-", "custom_42_worker_", "custom#"})
    void groupsWorkerSuffixesAndCountsStates(String prefix) throws Exception {
        String body = thread(1, prefix + "1", "RUNNABLE") + "    at demo.Work.run(Work.java:5)\n"
                + thread(2, prefix + "27", "WAITING")
                + "    at java.util.concurrent.LinkedBlockingQueue.take(LinkedBlockingQueue.java:42)\n"
                + thread(3, prefix + "003", "BLOCKED") + "    at demo.Work.enter(Work.java:9)\n"
                + thread(4, "HikariPool-2 housekeeper", "TIMED_WAITING") + "    at java.lang.Thread.sleep(Native Method)\n";
        assertEquals(List.of(new ThreadPoolSummary(prefix + "*", 3, 1, 1, 1, 0, 1),
                        new ThreadPoolSummary("HikariPool-2 housekeeper", 1, 0, 0, 0, 1, 0)),
                analyze(body, 12_288).summary().threadPools());
    }

    @Test
    void deepStacksKeepPinnedCycleUntilEvenThatCannotFit() throws Exception {
        String frames = "    at demo.递归.call(Work.java:77)\n".repeat(1100);
        var body = new StringBuilder(ring(4, false, frames));
        // Independent contention adds evidence that can be dropped without breaking the cycle.
        for (int i = 10; i < 18; i++) {
            body.append(thread(i, "extra-" + i, "BLOCKED"))
                    .append("    at demo.Work.enter(Work.java:9)\n    - waiting to lock <0xd").append(i).append(">\n")
                    .append(frames);
        }
        var kept = analyze(body.toString(), 5000);
        assertFalse(kept.budgetExceeded());
        assertTrue(kept.truncationSummary().prunedSections().contains("evidence.unreferenced"));
        assertEquals(1, kept.confirmedFacts().size());
        var fact = kept.confirmedFacts().get(0);
        assertEquals("VERIFIED_LOCK_CYCLE", fact.code());
        assertEquals(4, fact.evidenceIds().size());
        assertEquals(Set.copyOf(fact.evidenceIds()), kept.evidence().keySet());
        kept.evidence().values().forEach(e -> {
            assertTrue(e.rawLineRange().get(1) - e.rawLineRange().get(0) > 1000);
            assertTrue(e.excerpt().contains("more lines)"));
        });

        var compact = analyze(body.toString(), 1500);
        assertTrue(compact.budgetExceeded());
        assertTrue(compact.refusals().stream().anyMatch(r -> r.code().equals("BUDGET_EXCEEDED")));
        assertTrue(compact.confirmedFacts().isEmpty());
        assertTrue(compact.signals().isEmpty());
        assertTrue(compact.evidence().isEmpty());
    }

    @Test
    @SuppressWarnings("unchecked")
    void emptyThreadNameUnicodeLineSeparatorsAndEmbeddedQuotesParseCleanly() throws Exception {
        // DOT-026: empty thread name "", Unicode line separators (U+2028/U+2029/U+0085), and embedded quotes.
        String unicodeName = "worker \"alpha\"\u2028beta\u2029gamma\u0085delta";
        String body = ""
                + "\"\" #1 prio=5 tid=0x1001 nid=0x101 waiting for monitor entry\n"
                + "   java.lang.Thread.State: BLOCKED (on object monitor)\n"
                + "    at demo.Work.enter(Work.java:9)\n"
                + "    - waiting to lock <0xe2> (a java.lang.Object)\n"
                + "    - locked <0xe1> (a java.lang.Object)\n\n"
                + "\"" + unicodeName + "\" #2 prio=5 tid=0x1002 nid=0x102 waiting for monitor entry\n"
                + "   java.lang.Thread.State: BLOCKED (on object monitor)\n"
                + "    at demo.Work.enter(Work.java:10)\n"
                + "    - waiting to lock <0xe1> (a java.lang.Object)\n"
                + "    - locked <0xe2> (a java.lang.Object)\n\n"
                + "Found one Java-level deadlock:\n"
                + "=============================\n"
                + "\"\":\n"
                + "  waiting to lock monitor 0x1 (object 0xe2, a java.lang.Object),\n"
                + "  which is held by \"" + unicodeName + "\"\n"
                + "\"" + unicodeName + "\":\n"
                + "  waiting to lock monitor 0x2 (object 0xe1, a java.lang.Object),\n"
                + "  which is held by \"\"\n"
                + "Found 1 deadlock.\n";
        var report = analyze(body, 12_288);
        assertEquals(2, report.summary().totalThreadsPerDump().get("d1"));
        assertEquals(1, report.confirmedFacts().size());
        var fact = report.confirmedFacts().get(0);
        assertEquals("JVM_REPORTED_DEADLOCK", fact.code());
        assertEquals(Set.of("", unicodeName), Set.copyOf((List<String>) fact.details().get("involved_threads")));
        assertEquals(3, fact.evidenceIds().size());
        var evByThread = new java.util.HashMap<String, io.github.zero.jvmdiag.model.JstackReport.EvidenceItem>();
        for (String eid : fact.evidenceIds()) {
            var ev = report.evidence().get(eid);
            assertNotNull(ev);
            if (ev.threadName() != null) {
                evByThread.put(ev.threadName(), ev);
            }
        }
        assertEquals(Set.of("", unicodeName), evByThread.keySet());
        assertEquals("0x101", evByThread.get("").nid());
        assertEquals(List.of(3, 7), evByThread.get("").rawLineRange());
        assertTrue(evByThread.get("").excerpt().contains("- locked <0xe1>"));
        assertEquals("0x102", evByThread.get(unicodeName).nid());
        assertEquals(List.of(9, 13), evByThread.get(unicodeName).rawLineRange());
        assertTrue(evByThread.get(unicodeName).excerpt().contains("- locked <0xe2>"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"corrupt-header\" unexpected \"quote\" in meta",
            "\"unclosed-thread-name #99 prio=5 tid=0x99 nid=0x99",
            "\"no-id-metadata\" daemon runnable",
            "#42 \"unclosed-compact-header prio=5 tid=0x99",
            "#42 bare-compact-worker prio=5 tid=0x99 nid=0x99",
            "BareUnquotedWorker prio=5 tid=0x99 nid=0x99"
    })
    void unrecognizedThreadHeaderClosesPreviousThreadWithoutAbsorbingEvidenceStateOrLocks(String badHeader) throws Exception {
        // DOT-026: any malformed/unrecognized unindented header must close the prior thread
        // and never attribute subsequent state, stack frames, monitors, or ownable synchronizers to it.
        String body = ""
                + thread(1, "owner-real", "RUNNABLE")
                + "    at demo.Real.run(Real.java:10)\n"
                + "    - locked <0xf1> (a java.lang.Object)\n\n"
                + badHeader + "\n"
                + "   java.lang.Thread.State: BLOCKED (on object monitor)\n"
                + "    at demo.Fake.enter(Fake.java:20)\n"
                + "    - waiting to lock <0xf2> (a java.lang.Object)\n"
                + "    - parking to wait for <0xf3> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)\n"
                + "    - locked <0xf2> (a java.lang.Object)\n"
                + "   Locked ownable synchronizers:\n"
                + "    - <0xf3> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)\n\n"
                + thread(2, "partner", "BLOCKED")
                + "    at demo.Partner.enter(Partner.java:30)\n"
                + "    - waiting to lock <0xf1> (a java.lang.Object)\n"
                + "    - locked <0xf2> (a java.lang.Object)\n";

        Path dumpFile = Files.writeString(dir.resolve("unrecognized_header.txt"), HEADER + body);
        var parsed = new io.github.zero.jvmdiag.jstack.JstackParser().parse(
                dumpFile, "d1", 50_000_000L, 500_000);
        assertEquals(2, parsed.threads().size());
        assertTrue(parsed.parseWarnings().stream().anyMatch(w -> w.contains("unrecognized thread header")),
                "Expected parser warning for unrecognized header: " + parsed.parseWarnings());

        var t1 = parsed.threads().get(0);
        assertEquals("owner-real", t1.name());
        assertEquals("0x1", t1.tid());
        assertEquals("0x65", t1.nid());
        assertEquals("RUNNABLE", t1.state());
        assertEquals(List.of("demo.Real.run(Real.java:10)"), t1.stackFrames());
        assertEquals(List.of("0xf1"), t1.lockedIds());
        assertTrue(t1.waitingToLockIds().isEmpty());
        assertTrue(t1.parkingToWaitIds().isEmpty());
        assertTrue(t1.lockedOwnableSynchronizerIds().isEmpty());
        assertEquals(3, t1.startLine());
        assertEquals(6, t1.endLine());
        assertFalse(String.join("\n", t1.rawLines()).contains("demo.Fake.enter"));
        assertFalse(String.join("\n", t1.rawLines()).contains("0xf2"));

        var t2 = parsed.threads().get(1);
        assertEquals("partner", t2.name());
        assertEquals("0x2", t2.tid());
        assertEquals("0x66", t2.nid());
        assertEquals("BLOCKED", t2.state());
        assertEquals(List.of("demo.Partner.enter(Partner.java:30)"), t2.stackFrames());
        assertEquals(List.of("0xf1"), t2.waitingToLockIds());
        assertEquals(List.of("0xf2"), t2.lockedIds());
        assertTrue(t2.lockedOwnableSynchronizerIds().isEmpty());

        var report = analyze(body, 12_288);
        assertEquals(2, report.summary().totalThreadsPerDump().get("d1"));
        assertTrue(report.confirmedFacts().isEmpty(), "Unrecognized header must not cause false lock cycle");
        assertEquals(1, report.summary().threadStatesLatest().getOrDefault("RUNNABLE", 0));
        assertEquals(1, report.summary().threadStatesLatest().getOrDefault("BLOCKED", 0));
    }
}
