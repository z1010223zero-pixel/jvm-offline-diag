package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.jstack.JstackAnalyzer;
import io.github.zero.jvmdiag.jstack.JstackParser;
import io.github.zero.jvmdiag.model.JstackReport;
import io.github.zero.jvmdiag.model.ParsedDump;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class JstackParserAndPoolFuzzHardeningTest {
    @TempDir Path dir;
    private final JstackAnalyzer analyzer = new JstackAnalyzer(new ObjectMapper());

    private ParsedDump parse(String text) throws IOException {
        Path file = Files.writeString(dir.resolve("dump.txt"), text);
        return new JstackParser().parse(file, "d1", JstackParser.DEFAULT_MAX_FILE_BYTES,
                JstackParser.DEFAULT_MAX_LINES);
    }

    private JstackReport analyze(String text) throws IOException {
        Path file = Files.writeString(dir.resolve("dump.txt"), text);
        return analyzer.analyze(List.of(file), JstackAnalyzer.Options.defaults());
    }

    @ParameterizedTest
    @CsvSource({
            "25.382-b05, #9 daemon prio=5 os_prio=0, 0xabc",
            "11.0.22+7, #10 prio=5 cpu=1.00ms elapsed=2.00s, 0x000F",
            "17.0.10+7, #11 daemon os_prio=0 cpu=2.00ms, 0xaBcD",
            "21.0.2+13, #12 [1234] daemon, 0x00000000000004D2"
    })
    void hotspotHeaders(String version, String metadata, String nid) throws IOException {
        String header = "Full thread dump OpenJDK 64-Bit Server VM (" + version + " mixed mode):";
        var dump = parse(header + "\n\"[io] #23\" " + metadata + " tid=0xA nid=" + nid + " runnable [0x0]");
        assertEquals(header, dump.jvmHeader());
        assertEquals(1, dump.threads().size());
        var t = dump.threads().get(0);
        assertEquals("[io] #23", t.name());
        assertEquals("0xA", t.tid());
        assertEquals(nid, t.nid());
        assertEquals("RUNNABLE", t.state());
    }

    @ParameterizedTest
    @ValueSource(strings = {"[io] \"east\"-1", "job \" carrier nid=0xBAD \" #42"})
    void nameIsSeparateFromMetadataAndMatchesFooter(String name) throws IOException {
        var dump = parse("""
                "%s" #1 tid=0x1 nid=0xAB
                Found one Java-level deadlock:
                "%s":
                  waiting to lock monitor 0x1 (object 0x2, a java.lang.Object),
                  which is held by "%s"
                Found 1 deadlock.
                """.formatted(name, name, name));
        assertFalse(dump.virtualThreadMarkers());
        assertEquals(1, dump.threads().size());
        assertEquals(name, dump.threads().get(0).name());
        assertEquals("0xAB", dump.threads().get(0).nid());
        var footer = dump.jvmDeadlockSections().get(0);
        assertEquals(List.of(name), footer.involvedThreads());
        assertTrue(footer.heldLocksByThread().get(name).contains("0x2"));
    }

    @Test void markersInsideNamesDoNotCreateThreadsOrRefusals() throws IOException {
        var dump = parse("""
                "nid=0xBAD" unrelated text
                #42 "task " virtual worker" platform
                "worker-1" nid=0x1
                """);
        assertFalse(dump.virtualThreadMarkers());
        assertEquals(List.of("worker-1"), dump.threads().stream().map(ParsedDump.ParsedThread::name).toList());
    }

    @Test void separatesMonitorAndSynchronizerEvidence() throws IOException {
        var dump = parse("""
                "pool-1-thread-1" tid=0x1
                    at app.Work.run(Work.java:3)
                    - parking to wait for  <0xA>
                    - eliminated <0xB>
                    - waiting to lock <0xC>
                    - locked <0xD>
                   Locked ownable synchronizers:
                    - <0xE>
                """);
        var t = dump.threads().get(0);
        assertEquals(List.of("0xA"), t.parkingToWaitIds());
        assertEquals(List.of("0xC"), t.waitingToLockIds());
        assertEquals(List.of("0xD"), t.lockedIds());
        assertEquals(List.of("0xE"), t.lockedOwnableSynchronizerIds());
    }

    @Test void internalThreadsCountOnlyTowardGlobalTotals() throws IOException {
        var names = List.of("VM Thread", "Reference Handler", "GC Thread#0", "G1 Conc#1",
                "C1 CompilerThread0", "C2 CompilerThread1", "worker#1", "worker#2");
        var text = new StringBuilder();
        for (int i = 0; i < names.size(); i++) {
            text.append("\"%s\" nid=0x%x runnable\n".formatted(names.get(i), i + 1));
        }
        var summary = analyze(text.toString()).summary();
        assertEquals(names.size(), summary.totalThreadsPerDump().get("d1"));
        assertEquals(names.size(), summary.threadStatesLatest().get("RUNNABLE"));
        assertEquals(List.of(new JstackReport.ThreadPoolSummary("worker#*", 2, 2, 0, 0, 0, 0)),
                summary.threadPools());
    }

    @ParameterizedTest
    @ValueSource(strings = {"#42 \"task \"east\"\" virtual",
            "\"ForkJoinPool-1-worker-1\" tid=0x2\n    Carrying virtual thread #42"})
    void mixedDumpKeepsPlatformPoolAndRefusesVirtualOwnership(String marker) throws IOException {
        var report = analyze("""
                "worker-1" tid=0x1 runnable
                %s
                    - locked <0x2>
                "worker-2" tid=0x3 runnable
                """.formatted(marker));
        assertEquals(2, report.summary().totalThreadsPerDump().get("d1"));
        assertEquals(2, report.summary().threadPools().get(0).total());
        assertTrue(report.refusals().stream().anyMatch(r -> r.code().equals("INSUFFICIENT_EVIDENCE")
                && r.missingEvidence().contains("virtual_thread_lock_ownership")));
        assertTrue(report.confirmedFacts().isEmpty());
    }

    @Test void malformedDumpsSurviveFullAnalysis() {
        Random random = new Random(53);
        String[] lines = {"\"worker#1\" tid=0x1 nid=0xF", "\"pool-1-thread-2\" nid=0x",
                "\"broken", "    java.lang.Thread.State: BLOCKED", "    at app.Task.run(",
                "    - locked <0xa>", "    - waiting to lock <0xa>", "    - parking to wait for <0xb>",
                "    - eliminated <0xc>", "   Locked ownable synchronizers:", "    - <0xb>",
                "Found one Java-level deadlock:", "\"worker#1\":", "Found 1 deadlock.",
                "    Carrying virtual thread #9", "#9 \"\" virtual", "JNI global refs:", ""};
        for (int i = 0; i < 256; i++) {
            StringBuilder text = new StringBuilder();
            for (int j = random.nextInt(32); j > 0; j--) {
                String line = lines[random.nextInt(lines.length)];
                int end = random.nextBoolean() ? line.length() : random.nextInt(line.length() + 1);
                text.append(line, 0, end).append('\n');
            }
            assertDoesNotThrow(() -> analyze(text.toString()), "seed 53, case " + i);
        }
    }
}
