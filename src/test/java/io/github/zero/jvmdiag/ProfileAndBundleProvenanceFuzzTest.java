package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class ProfileAndBundleProvenanceFuzzTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path dir;

    private String file(String body) throws Exception {
        return Files.writeString(Files.createTempFile(dir, "privateCapture", ".txt"), body).toString();
    }

    private JsonNode run(String... args) throws Exception {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        assertEquals(0, Main.run(args, new PrintStream(out, true, UTF_8),
                new PrintStream(err, true, UTF_8)), err.toString(UTF_8));
        assertEquals("", err.toString(UTF_8));
        String json = out.toString(UTF_8);
        for (String marker : List.of("privateCapture", "privateLinux", "privateWindows",
                "privateSession", "192.0.2.73", "198.51.100.21", "812345678", "912345678")) {
            assertFalse(json.contains(marker), marker);
        }
        return JSON.readTree(json);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "libjvm.so!JavaCalls::call_helper;__pthread_cond_wait",
            "java.base/java.lang.Thread.run;example.Worker.compute",
            "[worker tid=42];java/lang/Thread.run_[j];example/Worker.compute_[i]"
    })
    void foldedExportsKeepRecursiveWeightsAndDeepLeaves(String prefix) throws Exception {
        for (int depth : List.of(501, 1024)) {
            var stack = new StringBuilder(prefix);
            for (int i = 0; i < depth; i++) stack.append(";level").append(i);
            String path = file(stack + ";level0;leaf\t7\r\n\n" + prefix + ";leaf 3\r\n");
            var report = run("flame", path, "--event", "cpu", "--unit", "samples", "--top", "5");
            assertEquals(3, report.at("/inputs/0/line_count").asInt());
            var summary = report.path("summary");
            assertEquals(10, summary.path("total_samples").asLong());
            var inclusive = summary.path("top_inclusive");
            for (String frame : prefix.split(";")) {
                assertTrue(inclusive.findValuesAsText("frame").contains(frame), frame);
            }
            var recursive = inclusive.get(prefix.split(";").length + 1);
            assertEquals("level0", recursive.path("frame").asText());
            assertEquals(7, recursive.path("samples").asLong());
            assertEquals(List.of("leaf"), summary.path("top_self").findValuesAsText("frame"));
            assertEquals(10, summary.at("/top_self/0/samples").asLong());
            String id = summary.at("/top_self/0/evidence_id").asText();
            assertEquals("[1,3]", report.path("evidence").path(id).path("raw_line_range").toString());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 3, 7})
    void tiesAtCutoffAreLexicalAcrossShuffles(int top) throws Exception {
        // Equal String hashes make insertion-order tie breaking visible.
        var names = List.of("AaAaAa", "AaAaBB", "AaBBAa", "AaBBBB", "BBAaAa", "BBAaBB", "BBBBAa", "BBBBBB");
        var rows = new ArrayList<>(names);
        for (int seed = 0; seed < 8; seed++) {
            Collections.shuffle(rows, new Random(seed));
            var data = new StringBuilder();
            for (int i = 0; i < rows.size(); i++) {
                data.append(rows.get(i)).append(i % 2 == 0 ? " 4\r\n" : "\t4\n");
            }
            var r = run("flame", file(data.toString()), "--event", "wall", "--unit", "samples",
                    "--top", Integer.toString(top));
            for (String rank : List.of("top_self", "top_inclusive")) {
                assertEquals(names.subList(0, top), r.path("summary").path(rank).findValuesAsText("frame"),
                        rank + " seed=" + seed);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({
            "match,      812345678, 2026-01-01T10:30:00+08:00, COMPARABLE",
            "crossPid,   912345678, 2026-01-01T02:00:00Z,      INCOMPARABLE",
            "sameFile,   912345678, 2026-01-01T02:00:00Z,      INCOMPARABLE",
            "late,       812345678, 2026-01-01T02:30:00.001Z,  INCOMPARABLE",
            "both,       912345678, 2026-01-01T01:29:59Z,      INCOMPARABLE",
            "earlyLocal, 812345678, -999999999-01-01T00:00:00, INCOMPARABLE"
    })
    void bundleConflictsStayPrivateInBothOrders(String scenario, String nativePid,
                                                String timestamp, String expected) throws Exception {
        String meta = "# host=192.0.2.73\r\n# jvm_instance_id=privateSession\n";
        String base = meta + "# timestamp=2026-01-01T10:00:00+08:00\r\n";
        String pid = "# pid=812345678\n";
        String gc = file(base + "[0s][info][gc] Using G1\n"
                + "[1s][info][gc] GC(0) Pause Young (Normal) (G1 Evacuation Pause) 200M->20M(256M) 2ms\r\n");
        String flame = file(base + (scenario.equals("sameFile") ? "" : pid)
                + "/home/privateLinux/lib(1).so;198.51.100.21;app/Widget.run 8\r\n"
                + "root;C:\\Users\\privateWindows\\bin.dll 3\n");
        String histo = file(meta + "# capture_timestamp=" + timestamp + "\n"
                + (scenario.equals("sameFile") ? pid : "") + nativePid + ":\r\n"
                + "num #instances #bytes class name\n----\r\n1: 2 32 app.Widget\nTotal 2 32\r\n");
        String extra = file(base + "root;app/Widget.run 1\n");
        for (int count : List.of(3, 4)) {
            var profiles = new ArrayList<>(List.of("--flame", flame));
            if (count == 4) profiles.add(extra);
            var groups = new ArrayList<>(List.of(profiles, List.of("--gc", gc), List.of("--histo", histo)));
            for (int order = 0; order < 2; order++) {
                var args = new ArrayList<>(List.of("bundle", "--flame-event", "cpu", "--flame-unit", "samples"));
                groups.forEach(args::addAll);
                var r = run(args.toArray(String[]::new));
                assertEquals(count, r.path("reports").size());
                for (var child : r.path("reports")) {
                    assertTrue(child.path("summary").isObject());
                    assertFalse(child.path("evidence").isEmpty());
                }
                assertTrue(r.toString().contains("app/Widget.run"));
                assertTrue(r.toString().contains("[REDACTED_PATH]"));
                assertEquals(expected, r.at("/comparability/status").asText());
                if (expected.equals("INCOMPARABLE")) {
                    assertTrue(r.path("signals").isEmpty());
                    assertEquals("CROSS_ARTIFACT_INCOMPARABLE", r.at("/refusals/0/code").asText());
                } else {
                    assertEquals("CO_OBSERVED_ARTIFACTS", r.at("/signals/0/code").asText());
                    assertEquals("SHARED_PROFILE_CLASS", r.at("/signals/0/basis").asText());
                }
                Collections.reverse(groups);
            }
        }
    }
}
