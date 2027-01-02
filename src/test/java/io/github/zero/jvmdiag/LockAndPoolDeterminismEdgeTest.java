package io.github.zero.jvmdiag;

import io.github.zero.jvmdiag.jstack.JstackParser;
import io.github.zero.jvmdiag.jstack.LockAnalyzer;
import io.github.zero.jvmdiag.jstack.ThreadPoolAnalyzer;
import io.github.zero.jvmdiag.model.ParsedDump;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LockAndPoolDeterminismEdgeTest {
    private final JstackParser parser = new JstackParser();
    private final LockAnalyzer lockAnalyzer = new LockAnalyzer();
    private final ThreadPoolAnalyzer poolAnalyzer = new ThreadPoolAnalyzer();

    @TempDir Path temp;

    @Test
    void tiedLocksAndPoolsSortDeterministicallyRegardlessOfThreadOrder() throws Exception {
        String tA = String.join("\n",
                "\"zeta-worker-1\" #10 prio=5 tid=0x01 nid=0x10 waiting for monitor entry [0x01]",
                "   java.lang.Thread.State: BLOCKED (on object monitor)",
                "\tat com.example.Work.run(Work.java:10)",
                "\t- waiting to lock <0x00000000bbb00002> (a java.lang.Object)",
                "");
        String tB = String.join("\n",
                "\"alpha-worker-1\" #11 prio=5 tid=0x02 nid=0x11 waiting for monitor entry [0x02]",
                "   java.lang.Thread.State: BLOCKED (on object monitor)",
                "\tat com.example.Work.run(Work.java:10)",
                "\t- waiting to lock <0x00000000aaa00001> (a java.lang.Object)",
                "");
        String header = "2026-12-28 05:33:35\nFull thread dump OpenJDK 64-Bit Server VM (21.0.2):\n\n";
        Path f1 = temp.resolve("d1.txt");
        Path f2 = temp.resolve("d2.txt");
        Files.writeString(f1, header + tA + "\n" + tB);
        Files.writeString(f2, header + tB + "\n" + tA);

        ParsedDump d1 = parser.parse(f1, "d1", JstackParser.DEFAULT_MAX_FILE_BYTES, JstackParser.DEFAULT_MAX_LINES);
        ParsedDump d2 = parser.parse(f2, "d2", JstackParser.DEFAULT_MAX_FILE_BYTES, JstackParser.DEFAULT_MAX_LINES);

        var l1 = lockAnalyzer.analyze(List.of(d1), true);
        var l2 = lockAnalyzer.analyze(List.of(d2), true);
        assertEquals(
                l1.lockContentionTop().stream().map(x -> x.lockId()).toList(),
                l2.lockContentionTop().stream().map(x -> x.lockId()).toList());
        assertEquals(List.of("0x00000000aaa00001", "0x00000000bbb00002"),
                l1.lockContentionTop().stream().map(x -> x.lockId()).toList());

        var p1 = poolAnalyzer.analyze(List.of(d1), "SINGLE_DUMP", "SINGLE_DUMP", false, true, true, new LinkedHashMap<>());
        var p2 = poolAnalyzer.analyze(List.of(d2), "SINGLE_DUMP", "SINGLE_DUMP", false, true, true, new LinkedHashMap<>());
        assertEquals(
                p1.threadPools().stream().map(x -> x.poolPattern()).toList(),
                p2.threadPools().stream().map(x -> x.poolPattern()).toList());
        assertEquals(List.of("alpha-worker-*", "zeta-worker-*"),
                p1.threadPools().stream().map(x -> x.poolPattern()).toList());
    }

    @Test
    void excludesConditionAwaitAndTimedTryLockAndRefusesDuplicateTidNid() throws Exception {
        String dump = String.join("\n",
                "2026-12-28 05:33:35",
                "Full thread dump OpenJDK 64-Bit Server VM (21.0.2):",
                "",
                "\"cond-1\" #10 prio=5 tid=0x100 nid=0x10 waiting on condition [0x01]",
                "   java.lang.Thread.State: WAITING (parking)",
                "\tat jdk.internal.misc.Unsafe.park(Native Method)",
                "\t- parking to wait for  <0x00000000c0000001> (a java.util.concurrent.locks.AbstractQueuedSynchronizer$ConditionObject)",
                "\tat java.util.concurrent.locks.AbstractQueuedSynchronizer$ConditionObject.await(AbstractQueuedSynchronizer.java:1707)",
                "   Locked ownable synchronizers:",
                "\t- <0x00000000c0000002> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)",
                "",
                "\"timed-2\" #11 prio=5 tid=0x101 nid=0x11 waiting on condition [0x02]",
                "   java.lang.Thread.State: TIMED_WAITING (parking)",
                "\tat jdk.internal.misc.Unsafe.park(Native Method)",
                "\t- parking to wait for  <0x00000000c0000002> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)",
                "\tat java.util.concurrent.locks.ReentrantLock.tryLock(ReentrantLock.java:396)",
                "   Locked ownable synchronizers:",
                "\t- <0x00000000c0000001> (a java.util.concurrent.locks.ReentrantLock$NonfairSync)",
                "",
                "\"dup-a\" #12 prio=5 tid=0x999 nid=0x99 runnable",
                "   java.lang.Thread.State: RUNNABLE",
                "",
                "\"dup-b\" #13 prio=5 tid=0x999 nid=0x99 runnable",
                "   java.lang.Thread.State: RUNNABLE",
                "");
        Path file = temp.resolve("excl.txt");
        Files.writeString(file, dump);
        var res = lockAnalyzer.analyze(List.of(parser.parse(file, "d1", JstackParser.DEFAULT_MAX_FILE_BYTES, JstackParser.DEFAULT_MAX_LINES)), true);
        assertTrue(res.confirmedFacts().isEmpty(), res.confirmedFacts().toString());
        assertTrue(res.refusals().stream().anyMatch(r -> "INSUFFICIENT_EVIDENCE".equals(r.code())));
    }
}
