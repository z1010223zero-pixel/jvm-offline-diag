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
}
