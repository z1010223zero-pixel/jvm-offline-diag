package io.github.zero.jvmdiag.bundle;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static io.github.zero.jvmdiag.bundle.BundleBlindTest.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class BundleCrossCorrelationMatrixTest {
    @TempDir Path tmp;
    private static final String ID = "# jvm_instance_id=matrix\n# host=node\n# pid=777\n";
    private static final String NOW = "2026-01-01T10:00:00Z";

    private String input(String name, String body) throws IOException {
        return Files.writeString(tmp.resolve(name), ID + body).toString();
    }

    private String dump(String time) throws IOException {
        String body = "2026-01-01 " + time + "\nFull thread dump OpenJDK 64-Bit Server VM (17 mixed mode):\n";
        int i = 0;
        for (String name : List.of("Reference Handler", "Finalizer", "Signal Dispatcher")) {
            i++;
            body += "\n\"" + name + "\" #" + i + " daemon prio=5 tid=0x1" + i + " nid=0x2" + i + " runnable\n"
                    + "   java.lang.Thread.State: RUNNABLE\n        at app.Work.run(Work.java:1)\n";
        }
        return input(time.replace(':', '-') + ".txt", body + blocked(4, 5) + blocked(5, 4));
    }

    private String blocked(int owner, int other) {
        return """

                "worker-%1$d" #%1$d prio=5 tid=0x1%1$d nid=0x2%1$d waiting for monitor entry
                   java.lang.Thread.State: BLOCKED (on object monitor)
                        at app.Work.run(Work.java:2)
                        - waiting to lock <0x%2$d> (a java.lang.Object)
                        - locked <0x%1$d> (a java.lang.Object)
                """.formatted(owner, other);
    }

    private String profile(String name, String timestamp, String body) throws IOException {
        return input(name, "# capture_timestamp=" + timestamp + "\n" + body);
    }

    private String histogram(String name, String timestamp, String first, String second) throws IOException {
        return profile(name, timestamp, "num #instances #bytes class name\n----\n1: 2 32 " + first
                + "\n2: 1 16 " + second + "\nTotal 3 48\n");
    }

    private static void assertCorrelation(JsonNode root, boolean allowed) {
        assertEquals(allowed ? "COMPARABLE" : "INCOMPARABLE", root.at("/comparability/status").asText());
        assertFalse(root.get("reports").isEmpty());
        if (!allowed) {
            assertTrue(root.get("signals").isEmpty());
            assertEquals("CROSS_ARTIFACT_INCOMPARABLE", root.at("/refusals/0/code").asText());
            return;
        }
        assertTrue(root.get("refusals").isEmpty());
        assertEquals("CO_OBSERVED_ARTIFACTS", root.at("/signals/0/code").asText());
        var owners = new HashSet<String>();
        for (var id : root.at("/signals/0/evidence_ids")) {
            int matches = 0;
            for (var child : root.get("reports")) {
                if (child.get("evidence").has(id.asText())) {
                    matches++;
                    assertTrue(owners.add(child.get("source_type").asText()));
                }
            }
            assertEquals(1, matches, id.asText());
        }
        assertTrue(owners.size() >= 2);
    }

    @ParameterizedTest
    @CsvSource({"+08:00,+08:00,true", "-05:00,-05:00,true", "Z,Z,true",
            "+08:00,-05:00,false", "-05:00,Z,false", "Z,+08:00,false"})
    void localDumpNeedsOneSharedOffset(String first, String second, boolean allowed) throws Exception {
        var clocks = Map.of("+08:00", "2026-01-01T18:00:00+08:00", "-05:00", "2026-01-01T05:00:00-05:00", "Z", NOW);
        String stack = dump(clocks.get(first).substring(11, 19));
        String flame = profile("a.folded", clocks.get(first), "app.A.run 3\n");
        String histo = histogram("h.txt", clocks.get(second), "app.A", "app.B");
        assertCorrelation(JSON.readTree(run(0, "bundle", "--jstack", stack, "--flame", flame,
                "--flame-event", "cpu", "--flame-unit", "samples", "--histo", histo)), allowed);
        assertCorrelation(JSON.readTree(run(0, "bundle", "--histo", histo, "--flame", flame,
                "--flame-event", "cpu", "--flame-unit", "samples", "--jstack", stack)), allowed);
    }

    @ParameterizedTest
    @CsvSource({"05:29:00,true", "05:30:00,true", "05:30:00.001,false", "05:31:00,false"})
    void absoluteSpanAcrossOffsets(String end, boolean allowed) throws Exception {
        String early = profile("a.folded", "2026-01-01T18:00:00+08:00", "app.A.run 3\n");
        String middle = profile("b.folded", "2026-01-01T10:15:00Z", "app.B.run 1\n");
        String late = histogram("h.txt", "2026-01-01T" + end + "-05:00", "app.A", "app.B");
        assertCorrelation(JSON.readTree(run(0, "bundle", "--flame", early, middle,
                "--flame-event", "cpu", "--flame-unit", "samples", "--histo", late)), allowed);
    }

    @Test void rotatedGcAndRepeatedProfilesSelectFirstRankedMatch() throws Exception {
        String old = input("gc.log.1", "[2026-01-01T10:00:00Z][0s][777][info][gc] Using G1\n"
                + "[2026-01-01T10:00:01Z][1s][777][info][gc] GC(0) Pause Full (System.gc()) 90M->12M(128M) 3ms\n");
        String current = input("gc.log", "[2026-01-01T10:00:02Z][2s][777][info][gc] GC(1) Pause Young (Normal) (G1 Evacuation Pause) 80M->10M(128M) 2ms\n");
        String[] args = {"bundle", "--jstack", dump("10:00:00"), dump("10:00:05"), "--gc", old, current,
                "--flame", profile("a.folded", NOW, "app.Other.run 9\napp/B.run 5\napp/A.run 5\n"),
                profile("b.folded", NOW, "app.A.run 20\n"), "--flame-event", "cpu", "--flame-unit", "samples",
                "--histo", histogram("h.txt", NOW, "app.B", "app.A"), histogram("later.txt", NOW, "app.A", "app.C"),
                "--max-bytes", "100000"};
        byte[] full = run(0, args);
        assertArrayEquals(full, run(0, args));
        var root = JSON.readTree(full);
        assertCorrelation(root, true);
        assertEquals(6, root.get("reports").size());
        assertEquals(2, root.at("/reports/0/inputs").size());
        assertEquals(2, root.at("/reports/1/inputs").size());
        assertEquals(2, root.at("/reports/1/summary/complete_events").asInt());
        assertEquals("SHARED_PROFILE_CLASS", root.at("/signals/0/basis").asText());
        var links = root.at("/signals/0/evidence_ids");
        assertEquals(4, links.size(), links::toString);
        // Equal samples rank A before B despite input order. First matching reports win.
        assertEquals("ev-f0-7-7", links.get(2).asText());
        assertEquals("ev-h0-8-8", links.get(3).asText());
    }

    @Test void utf8BudgetWithholdsReportsAndLinksTogether() throws Exception {
        String flame = profile("a.folded", NOW, "app.任务.run 3\n");
        String histo = histogram("h.txt", NOW, "app.Other", "app.任务");
        var args = new ArrayList<>(List.of("bundle", "--flame", flame, "--flame-event", "cpu",
                "--flame-unit", "微秒", "--histo", histo));
        byte[] full = run(0, args.toArray(String[]::new));
        var root = JSON.readTree(full);
        assertCorrelation(root, true);
        assertEquals("SHARED_PROFILE_CLASS", root.at("/signals/0/basis").asText());
        assertEquals("ev-h0-8-8", root.at("/signals/0/evidence_ids/1").asText());
        int chars = new String(full, UTF_8).length();
        assertTrue(chars < full.length);
        args.add("--max-bytes");
        args.add(Integer.toString(full.length));
        assertArrayEquals(full, run(0, args.toArray(String[]::new)));
        for (int cap : List.of(full.length - 1, chars, 700)) {
            args.set(args.size() - 1, Integer.toString(cap));
            byte[] compact = run(0, args.toArray(String[]::new));
            var r = JSON.readTree(compact);
            assertTrue(compact.length <= cap);
            assertEquals(compact.length, r.at("/truncation_summary/actual_bytes").asInt());
            assertEquals(cap, r.at("/truncation_summary/max_bytes").asInt());
            assertTrue(r.get("budget_exceeded").asBoolean());
            assertTrue(r.get("reports").isEmpty());
            assertTrue(r.get("signals").isEmpty());
            assertEquals("BUDGET_EXCEEDED", r.at("/refusals/0/code").asText());
            assertTrue(r.at("/refusals/0/evidence_ids").isEmpty());
        }
    }
}
