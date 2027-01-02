package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.jstack.*;
import io.github.zero.jvmdiag.model.ParsedDump;
import io.github.zero.jvmdiag.profile.ProfileReport.*;
import io.github.zero.jvmdiag.validate.SemanticValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class LockPoolAndEvidenceIndexFuzzTest {
    @TempDir Path dir;

    private Path write(String id, String body) throws Exception {
        return Files.writeString(dir.resolve(id + ".txt"),
                "2026-12-31 12:00:00\nFull thread dump OpenJDK (21):\n" + body);
    }

    private ParsedDump parse(String id, String body) throws Exception {
        return new JstackParser().parse(write(id, body), id, 1_000_000, 100_000);
    }

    private static String thread(String name, int id, String state) {
        return "\"%s\" #%d tid=0x%x nid=0x%x\n   java.lang.Thread.State: %s\n"
                .formatted(name, id, id, id, state);
    }

    private static String ring(int size, boolean juc) {
        var body = new StringBuilder();
        for (int i = 1; i <= size; i++) {
            int next = i % size + 1;
            body.append(thread("工人-" + i, i, juc ? "WAITING" : "BLOCKED"));
            if (juc) {
                body.append("    at java.base/java.util.concurrent.locks.ReentrantLock.lock(ReentrantLock.java:1)\n")
                        .append("    - parking to wait for <0x").append(next).append(">\n")
                        .append("   Locked ownable synchronizers:\n    - <0x").append(i).append(">\n");
            } else {
                body.append("    at demo.Work.run(Work.java:1)\n    - waiting to lock <0x").append(next)
                        .append(">\n    - locked <0x").append(i).append(">\n");
            }
        }
        return body.toString();
    }

    private LockAnalyzer.LockAnalysisResult locks(String body) throws Exception {
        return new LockAnalyzer().analyze(List.of(parse("d1", body)), false);
    }

    @ParameterizedTest
    @ValueSource(ints = {3, 4})
    void exactCycleAndBrokenEdge(int size) throws Exception {
        for (boolean juc : List.of(false, true)) {
            String body = ring(size, juc);
            var result = locks(body);
            assertEquals(1, result.confirmedFacts().size());
            var fact = result.confirmedFacts().get(0);
            assertEquals("VERIFIED_LOCK_CYCLE", fact.code());
            assertEquals(List.of(juc ? "ownable_synchronizer" : "monitor"), fact.details().get("lock_edge_types"));
            assertEquals(size, fact.evidenceIds().stream().distinct().count());
            assertTrue(result.evidence().keySet().containsAll(fact.evidenceIds()));
            assertEquals(juc ? 0 : size, result.lockContentionTop().size());
            assertTrue(locks(body.replaceFirst("<0x2>", "<0xff>")).confirmedFacts().isEmpty());
        }
    }

    @Test
    void timedAndAmbiguousOwnableWaitsCannotProveDeadlock() throws Exception {
        String body = ring(3, true);
        assertTrue(locks(body.replaceFirst("WAITING", "TIMED_WAITING")).confirmedFacts().isEmpty());
        assertTrue(locks(body.replaceFirst("ReentrantLock.lock", "ReentrantLock.tryLock")).confirmedFacts().isEmpty());
        assertTrue(locks(body.replaceFirst("<0x2>", "<0x2>\n    - parking to wait for <0xff>"))
                .confirmedFacts().isEmpty());
    }

    @Test
    void conflictingWaitsAreAmbiguousAndDuplicateLinesCountOnlyOnce() throws Exception {
        String body = ring(4, false);
        var repeated = locks(body.replaceFirst("<0x2>", "<0x2>\n    - waiting to lock <0x2>"));
        assertEquals(1, repeated.confirmedFacts().size());
        assertEquals(1, repeated.lockContentionTop().get(0).waiterCount());
        assertTrue(locks(body.replaceFirst("<0x2>", "<0x2>\n    - waiting to lock <0xff>"))
                .confirmedFacts().isEmpty());
    }

    @Test
    void collidingPoolNamesAndFrameSeparatorsKeepDistinctGroups() throws Exception {
        var body = new StringBuilder();
        String frame = "demo.Work.run(Work.java:1)";
        for (int i = 1; i <= 512; i++) {
            String name = "pool-" + i + "-thread-1";
            if (i % 2 == 0) name += "|" + frame;
            body.append(thread(name, i, "RUNNABLE"));
            if (i % 2 != 0) body.append("    at ").append(frame).append('\n');
            body.append("    at demo.Task.run(Task.java:2)\n");
        }
        var result = new ThreadPoolAnalyzer().analyze(List.of(parse("d1", body.toString()),
                parse("d2", body.toString())), "COMPARABLE", ComparabilityChecker.PROVENANCE_EXPLICIT,
                false, false, false, new LinkedHashMap<>());
        assertEquals(List.of(256, 256), result.threadPools().stream().map(p -> p.total()).toList());
        assertEquals(2, result.signals().size());
        for (var signal : result.signals()) assertEquals(256, signal.details().get("thread_count"));
    }

    @Test
    void rangesClampBeforeDeduplicationAndRetainOnlyReferencedOverlaps() throws Exception {
        // Exercise the package-private index without widening its production API.
        var type = Class.forName("io.github.zero.jvmdiag.profile.EvidenceIndex");
        var ctor = type.getDeclaredConstructor(String.class);
        var range = type.getDeclaredMethod("range", int.class, int.class);
        var retain = type.getDeclaredMethod("retain", Summary.class);
        ctor.setAccessible(true);
        range.setAccessible(true);
        retain.setAccessible(true);
        var index = ctor.newInstance("p1");
        String a = (String) range.invoke(index, Integer.MIN_VALUE, 5);
        String b = (String) range.invoke(index, 3, 7);
        assertEquals("ev-p1-1-5", a);
        assertEquals(a, range.invoke(index, 1, 5));
        assertEquals("ev-p1-7-7", range.invoke(index, 7, -1));
        var f = new Frame("a", 2, a);
        var summary = new Flame("cpu", "samples", 2, List.of(f, new Frame("b", 1, b)), List.of(f));
        var kept = (Map<?, ?>) retain.invoke(index, summary);
        assertEquals(List.of(a, b), List.copyOf(kept.keySet()));
        assertEquals(List.of(1, 5), ((Evidence) kept.get(a)).raw_line_range());
        assertEquals(List.of(3, 7), ((Evidence) kept.get(b)).raw_line_range());
    }

    @Test
    void pruningIsByteStableAndPreservesEvidenceClosure() throws Exception {
        var json = new ObjectMapper();
        var pruner = new BudgetPruner(json);
        var body = new StringBuilder(ring(4, false));
        for (int i = 5; i <= 100; i++) body.append(thread("助手" + i, i, "RUNNABLE"));
        var raw = new JstackAnalyzer(json).analyze(List.of(write("d1", body.toString())),
                new JstackAnalyzer.Options(true, 100_000, 10, 1_000_000, 100_000));
        var samples = Files.createDirectories(Path.of("target", "t101-reports"));
        int full = pruner.utf8Length(raw);
        int first = pruner.utf8Length(pruner.enforceBudget(raw, full - 1));
        // Leave room for a change in the number of digits in max_bytes.
        for (int cap : List.of(full - 1, first - 10, 2048)) {
            var report = pruner.enforceBudget(raw, cap);
            byte[] bytes = json.writeValueAsBytes(report);
            assertArrayEquals(bytes, json.writeValueAsBytes(pruner.enforceBudget(raw, cap)));
            assertTrue(bytes.length <= cap);
            assertEquals(bytes.length, report.truncationSummary().actualBytes());
            assertEquals(List.of(), new SemanticValidator(json).validate(report, cap));
            assertEquals(cap == 2048, report.budgetExceeded());
            assertEquals(cap == 2048 ? 0 : 1, report.confirmedFacts().size());
            assertEquals(cap == full - 1 ? 4 : 0, report.summary().lockContentionTop().size());
            Files.write(samples.resolve(cap + ".json"), bytes);
        }
        var random = new Random(101);
        for (int i = 0; i < 64; i++) {
            int cap = random.nextInt(2048, first + 100);
            var report = pruner.enforceBudget(raw, cap);
            assertEquals(List.of(), new SemanticValidator(json).validate(report, cap), "cap=" + cap);
            assertArrayEquals(json.writeValueAsBytes(report), json.writeValueAsBytes(pruner.enforceBudget(raw, cap)));
        }
        assertThrows(BudgetPruner.BudgetTooSmallException.class, () -> pruner.enforceBudget(raw, 1));
    }
}
