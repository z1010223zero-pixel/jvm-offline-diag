package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.jstack.JstackAnalyzer;
import io.github.zero.jvmdiag.model.JstackReport;
import io.github.zero.jvmdiag.validate.SemanticValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Issue #5: cross-sample thread state reporting and idle-worker inference scope.
 * - Same top-5 stack frames with varying thread states across samples preserves the valid
 *   UNCHANGED_STACK_ACROSS_SAMPLES signal while reporting thread_state="MIXED", observed_states,
 *   and state_sequences rather than summarizing the group with only sample 0's state.
 * - An idle marker present only in sample 1 (absent in sample 2) must NOT classify the group
 *   as likely_idle_worker=true across samples.
 */
class ThreadPoolAnalyzerTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final JstackAnalyzer analyzer = new JstackAnalyzer(mapper);
    private final SemanticValidator validator = new SemanticValidator(mapper);

    @Test
    @SuppressWarnings("unchecked")
    void sameTopStackWithDifferentStatesPreservesSignalAndReportsMixedStates(@TempDir Path tmp) throws Exception {
        String dump1 = """
                2026-12-28 10:00:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "Reference Handler" #2 daemon prio=10 os_prio=0 tid=0x00007f0000001001 nid=0x101 waiting on condition
                   java.lang.Thread.State: RUNNABLE
                \tat java.lang.ref.Reference.waitForReferencePendingList(Native Method)

                "Finalizer" #3 daemon prio=8 os_prio=0 tid=0x00007f0000001002 nid=0x102 in Object.wait()
                   java.lang.Thread.State: WAITING (on object monitor)
                \tat java.lang.Object.wait(Native Method)

                "Signal Dispatcher" #4 daemon prio=9 os_prio=0 tid=0x00007f0000001003 nid=0x103 waiting on condition
                   java.lang.Thread.State: RUNNABLE

                "biz-worker-1" #21 prio=5 os_prio=0 tid=0x00007f0000002001 nid=0x201 waiting on condition
                   java.lang.Thread.State: WAITING
                \tat com.example.Pipe.step5(Pipe.java:50)
                \tat com.example.Pipe.step4(Pipe.java:40)
                \tat com.example.Pipe.step3(Pipe.java:30)
                \tat com.example.Pipe.step2(Pipe.java:20)
                \tat com.example.Pipe.step1(Pipe.java:10)
                """;
        String dump2 = dump1
                .replace("2026-12-28 10:00:00", "2026-12-28 10:00:10")
                .replace("java.lang.Thread.State: WAITING\n\tat com.example.Pipe.step5",
                        "java.lang.Thread.State: RUNNABLE\n\tat com.example.Pipe.step5");

        Path f1 = tmp.resolve("d1.txt");
        Path f2 = tmp.resolve("d2.txt");
        Files.writeString(f1, dump1, StandardCharsets.UTF_8);
        Files.writeString(f2, dump2, StandardCharsets.UTF_8);

        JstackReport report = analyzer.analyze(List.of(f1, f2), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(report, 12_288).isEmpty());
        assertEquals("COMPARABLE", report.comparability().status());
        assertEquals(1, report.signals().size());

        JstackReport.Signal sig = report.signals().get(0);
        assertEquals("UNCHANGED_STACK_ACROSS_SAMPLES", sig.code());
        assertFalse(sig.likelyIdleWorker());
        assertEquals("MIXED", sig.details().get("thread_state"));
        assertEquals(Boolean.FALSE, sig.details().get("state_consistent_across_samples"));
        List<String> observed = (List<String>) sig.details().get("observed_states");
        assertEquals(List.of("WAITING", "RUNNABLE"), observed);
        List<String> sequences = (List<String>) sig.details().get("state_sequences");
        assertEquals(List.of("WAITING->RUNNABLE"), sequences);
    }

    @Test
    void idleMarkerOnlyInFirstSampleDoesNotClaimCrossSampleIdle(@TempDir Path tmp) throws Exception {
        String dump1 = """
                2026-12-28 10:00:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1):

                "Reference Handler" #2 daemon prio=10 os_prio=0 tid=0x00007f0000001001 nid=0x101 waiting on condition
                   java.lang.Thread.State: RUNNABLE
                \tat java.lang.ref.Reference.waitForReferencePendingList(Native Method)

                "Finalizer" #3 daemon prio=8 os_prio=0 tid=0x00007f0000001002 nid=0x102 in Object.wait()
                   java.lang.Thread.State: WAITING (on object monitor)
                \tat java.lang.Object.wait(Native Method)

                "Signal Dispatcher" #4 daemon prio=9 os_prio=0 tid=0x00007f0000001003 nid=0x103 waiting on condition
                   java.lang.Thread.State: RUNNABLE

                "pool-worker-1" #21 prio=5 os_prio=0 tid=0x00007f0000002001 nid=0x201 waiting on condition
                   java.lang.Thread.State: WAITING (parking)
                \tat jdk.internal.misc.Unsafe.park(Native Method)
                \tat java.util.concurrent.locks.LockSupport.park(LockSupport.java:341)
                \tat com.example.CustomLock.await(CustomLock.java:30)
                \tat com.example.CustomLock.acquire(CustomLock.java:20)
                \tat com.example.CustomLock.enter(CustomLock.java:10)
                \tat java.util.concurrent.ThreadPoolExecutor.getTask(ThreadPoolExecutor.java:1062)
                """;
        String dump2 = dump1
                .replace("2026-12-28 10:00:00", "2026-12-28 10:00:10")
                .replace("java.util.concurrent.ThreadPoolExecutor.getTask(ThreadPoolExecutor.java:1062)",
                        "com.example.BusinessHandler.execute(BusinessHandler.java:88)");

        Path f1 = tmp.resolve("idle1.txt");
        Path f2 = tmp.resolve("idle2.txt");
        Files.writeString(f1, dump1, StandardCharsets.UTF_8);
        Files.writeString(f2, dump2, StandardCharsets.UTF_8);

        JstackReport report = analyzer.analyze(List.of(f1, f2), JstackAnalyzer.Options.defaults());
        assertTrue(validator.validate(report, 12_288).isEmpty());
        assertEquals(1, report.signals().size());
        assertFalse(report.signals().get(0).likelyIdleWorker(),
                "Must NOT claim cross-sample idle when the idle marker disappears in a later sample");
        assertTrue(report.refusals().stream().anyMatch(r -> "INSUFFICIENT_EVIDENCE".equals(r.code())));
    }
}
