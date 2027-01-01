package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.jstack.JstackAnalyzer;
import io.github.zero.jvmdiag.model.JstackReport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class VirtualThreadScopeTest {
    @TempDir Path dir;

    private JstackReport analyze(String stacks) throws Exception {
        var file = Files.writeString(dir.resolve("dump.txt"), """
                2026-12-31 12:00:00
                Full thread dump OpenJDK 64-Bit Server VM (21.0.2):
                """ + stacks);
        return new JstackAnalyzer(new ObjectMapper()).analyze(List.of(file), JstackAnalyzer.Options.defaults());
    }

    @ParameterizedTest
    @ValueSource(strings = {"VirtualThread[#42]/runnable", "#42 \"\" virtual",
            "\"ForkJoinPool-1-worker-1\" tid=0x1 (carrier)",
            "\"worker\" tid=0x1\n    Carrying virtual thread #42",
            "\"worker\" tid=0x1\n    mounted on ForkJoinPool-1-worker-2"})
    void limitsClaimsToPlatformThreads(String marker) throws Exception {
        var report = analyze(marker + "\n    at app.Task.run(Task.java:1)\n");
        assertEquals(1, report.parseWarnings().stream()
                .filter(w -> w.contains("no virtual-thread lock/pinning detection")).count());
        assertTrue(report.refusals().stream().anyMatch(r -> r.code().equals("INSUFFICIENT_EVIDENCE")));
        assertTrue(report.confirmedFacts().isEmpty());
        assertEquals(0, report.summary().totalThreadsPerDump().get("d1"));
    }

    @Test void plainWorkerAndSimilarApplicationClassArePlatformThreads() throws Exception {
        var report = analyze("""
                "ForkJoinPool-1-worker-1" tid=0x1
                    at app.VirtualThreadFactory.make(VirtualThreadFactory.java:1)
                """);
        assertTrue(report.parseWarnings().isEmpty());
        assertTrue(report.refusals().isEmpty());
        assertEquals(1, report.summary().totalThreadsPerDump().get("d1"));
    }

    @Test void excludesMountedCarrierFromMonitorCycle() throws Exception {
        var report = analyze("""
                "platform" tid=0x1
                    java.lang.Thread.State: BLOCKED
                    - locked <0x1>
                    - waiting to lock <0x2>
                "ForkJoinPool-1-worker-1" tid=0x2
                    java.lang.Thread.State: BLOCKED
                    - locked <0x2>
                    - waiting to lock <0x1>
                    at java.base/java.lang.VirtualThread.run(VirtualThread.java:1)
                """);
        assertEquals(1, report.summary().totalThreadsPerDump().get("d1"));
        assertTrue(report.confirmedFacts().isEmpty());
        var contention = report.summary().lockContentionTop();
        assertEquals(1, contention.size());
        assertEquals(1, contention.get(0).waiterCount());
        assertNull(contention.get(0).holderThread());
    }

    @Test void platformThreadsNamedVirtualThreadPreserveDeadlockWithAndWithoutFooter() throws Exception {
        String threads = """
                "VirtualThread-A" #21 prio=5 os_prio=0 tid=0x0000000000000011 nid=0x11 waiting for monitor entry
                   java.lang.Thread.State: BLOCKED (on object monitor)
                    at app.VirtualThreadService.enter(VirtualThreadService.java:10)
                    - waiting to lock <0x0000000700000002> (a java.lang.Object)
                    - locked <0x0000000700000001> (a java.lang.Object)

                "VirtualThread-B" #22 prio=5 os_prio=0 tid=0x0000000000000022 nid=0x22 waiting for monitor entry
                   java.lang.Thread.State: BLOCKED (on object monitor)
                    at app.VirtualThreadService.enter(VirtualThreadService.java:20)
                    - waiting to lock <0x0000000700000001> (a java.lang.Object)
                    - locked <0x0000000700000002> (a java.lang.Object)
                """;
        String footer = """

                Found one Java-level deadlock:
                =============================
                "VirtualThread-A":
                  waiting to lock monitor 0x00000001 (object 0x0000000700000002, a java.lang.Object),
                  which is held by "VirtualThread-B"
                "VirtualThread-B":
                  waiting to lock monitor 0x00000002 (object 0x0000000700000001, a java.lang.Object),
                  which is held by "VirtualThread-A"
                Found 1 deadlock.
                """;
        // Without footer: platform thread cycle detected cleanly, zero virtual-thread warnings.
        var noFooter = analyze(threads);
        assertEquals(2, noFooter.summary().totalThreadsPerDump().get("d1"));
        assertTrue(noFooter.parseWarnings().isEmpty());
        assertEquals("VERIFIED_LOCK_CYCLE", noFooter.confirmedFacts().get(0).code());

        // With HotSpot deadlock footer: both platform threads and footer preserved cleanly.
        var withFooter = analyze(threads + footer);
        assertEquals(2, withFooter.summary().totalThreadsPerDump().get("d1"));
        assertTrue(withFooter.parseWarnings().isEmpty());
        assertEquals(1, withFooter.confirmedFacts().size());
        assertEquals("JVM_REPORTED_DEADLOCK", withFooter.confirmedFacts().get(0).code());
        assertTrue(withFooter.confirmedFacts().get(0).details().toString().contains("VirtualThread-A"));
        assertTrue(withFooter.confirmedFacts().get(0).details().toString().contains("VirtualThread-B"));

        // Coexistence: independent platform deadlock + real JDK 21 mounted carrier keeps platform deadlock and excludes carrier.
        var coexisting = analyze(threads + footer + """

                "ForkJoinPool-1-worker-1" #30 daemon prio=5 tid=0x0000000000000033 nid=0x33 runnable
                   java.lang.Thread.State: RUNNABLE
                    Carrying virtual thread #99
                    at java.base/java.lang.VirtualThread.run(VirtualThread.java:309)
                """);
        assertEquals(2, coexisting.summary().totalThreadsPerDump().get("d1"));
        assertEquals(1, coexisting.parseWarnings().stream()
                .filter(w -> w.contains("no virtual-thread lock/pinning detection")).count());
        assertEquals(1, coexisting.confirmedFacts().size());
        assertEquals("JVM_REPORTED_DEADLOCK", coexisting.confirmedFacts().get(0).code());
        assertTrue(coexisting.confirmedFacts().get(0).details().toString().contains("VirtualThread-A"));
    }
}
