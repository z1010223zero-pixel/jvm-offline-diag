package io.github.zero.jvmdiag.bundle;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zero.jvmdiag.Main;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class BundleBlindTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String INCIDENT = "bundle --jstack fixtures/bundle/threads.txt --gc fixtures/bundle/incident.log"
            + " --flame fixtures/bundle/profile.folded --flame-event cpu --flame-unit samples"
            + " --histo fixtures/bundle/classes.txt";
    static final String MISMATCH = INCIDENT.replace("profile.folded", "other.folded");

    static byte[] run(int expected, String... args) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int result = Main.run(args, new PrintStream(out), new PrintStream(err));
        assertEquals(expected, result, err.toString(UTF_8));
        assertEquals(expected == 0, err.size() == 0);
        assertEquals(expected != 0, out.size() == 0);
        return out.toByteArray();
    }

    static ObjectNode report(String args) throws IOException {
        return (ObjectNode) JSON.readTree(run(0, args.split(" ")));
    }

    @Test void incident() throws Exception {
        var r = report(INCIDENT);
        assertEquals("COMPARABLE", r.at("/comparability/status").asText());
        assertEquals("CO_OBSERVED_ARTIFACTS", r.at("/signals/0/code").asText());
        assertEquals("SHARED_PROFILE_CLASS", r.at("/signals/0/basis").asText());
        assertEquals(4, r.at("/signals/0/evidence_ids").size());
        assertTrue(r.get("confirmed_facts").isEmpty());
        assertFalse(r.get("leak_confirmed").asBoolean());
        assertEquals("VERIFIED_LOCK_CYCLE", r.at("/reports/0/confirmed_facts/0/code").asText());
        assertEquals("JVM_REPORTED_FULL_GC", r.at("/reports/1/confirmed_facts/0/code").asText());
        assertEquals(9, r.at("/reports/2/summary/total_samples").asInt());
        assertEquals(208, r.at("/reports/3/summary/total_bytes").asInt());
        assertEquals("RETENTION_UNSUPPORTED", r.at("/reports/3/refusals/0/code").asText());
    }

    @Test void mismatchPreservesIndependentFacts() throws Exception {
        for (String options : List.of("", " --max-bytes 700")) {
            var r = report(MISMATCH + options);
            assertEquals("CROSS_ARTIFACT_INCOMPARABLE", r.at("/refusals/0/code").asText());
            assertTrue(r.get("signals").isEmpty());
            if (options.isEmpty()) assertEquals(1, r.at("/reports/0/confirmed_facts").size());
            else assertTrue(r.get("budget_exceeded").asBoolean());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"# host=elsewhere", "# pid=778", "# capture_timestamp=2026-01-01T10:30:01Z",
            "# jvm_instance_id=another", "# host=fixture-host\n# host=another"})
    void partialConflictWinsOverMissing(String metadata, @TempDir Path tmp) throws Exception {
        Path stack = Files.writeString(tmp.resolve("one.folded"), metadata + "\napp.Widget.run 1\n");
        var r = JSON.readTree(run(0, "bundle", "--flame", stack.toString(), "--flame-event", "cpu",
                "--flame-unit", "samples", "--jstack", "fixtures/bundle/threads.txt"));
        assertEquals("INCOMPARABLE", r.at("/comparability/status").asText());
        assertTrue(r.get("signals").isEmpty());
    }

    @Test void unknownAndRepeatedProfiles() throws Exception {
        var r = report("bundle --flame fixtures/flame/recursive.folded fixtures/bundle/profile.folded"
                + " --flame-unit ns --flame-event wall --histo fixtures/histo/arrays.txt fixtures/bundle/classes.txt");
        assertEquals("UNVERIFIED_CORRELATION", r.at("/signals/0/code").asText());
        assertTrue(r.get("confirmed_facts").isEmpty());
        assertEquals("f1", r.at("/reports/1/inputs/0/source_file_id").asText());
        assertEquals("h1", r.at("/reports/3/inputs/0/source_file_id").asText());
        assertEquals("ev-f1-5-5", r.at("/signals/0/evidence_ids/0").asText());
        assertEquals("ev-h1-7-7", r.at("/signals/0/evidence_ids/1").asText());
    }

    @Test void redactionArrivalControls() throws Exception {
        String control = report(INCIDENT + " --no-redact").toString();
        String masked = report(INCIDENT).toString();
        assertEquals(masked, report(INCIDENT + " --redact").toString());
        for (String marker : List.of("STACK_SECRET", "GC_SECRET", "FLAME_SECRET", "HISTO_SECRET")) {
            assertTrue(control.contains(marker));
            assertFalse(masked.contains(marker));
        }
        assertFalse(masked.contains("fixture-host"));
    }

    @Test void fileAndLineLimits() throws Exception {
        for (String option : List.of("--max-file-bytes", "--max-lines")) {
            var r = report(INCIDENT + " " + option + " 1");
            assertTrue(r.get("signals").isEmpty());
            for (var child : r.get("reports")) assertTrue(child.path("refusals").toString().contains("INPUT_LIMIT_EXCEEDED"));
        }
    }

    @Test void exactUtf8AndCompactBoundary() throws Exception {
        String args = INCIDENT.replace("samples", "微秒");
        byte[] full = run(0, args.split(" "));
        assertArrayEquals(full, run(0, (args + " --max-bytes " + full.length).split(" ")));
        byte[] compact = run(0, (args + " --max-bytes " + (full.length - 1)).split(" "));
        var r = JSON.readTree(compact);
        assertTrue(r.get("reports").isEmpty());
        assertTrue(r.get("signals").isEmpty());
        assertEquals(compact.length, r.at("/truncation_summary/actual_bytes").asInt());
        int limit = compact.length - 1; // max_bytes itself now has one fewer digit
        assertEquals(limit, run(0, (args + " --max-bytes " + limit).split(" ")).length);
        run(2, (args + " --max-bytes " + (limit - 1)).split(" "));
    }

    @Test void nativeClocksCanBlockEvenWithoutHeaders() throws Exception {
        var r = report("bundle --jstack fixtures/jstack/bt01_deadlock/dump1.txt"
                + " --gc fixtures/gc/gc_bt01_healthy_g1/gc.log --max-bytes 90000");
        assertEquals("CROSS_ARTIFACT_INCOMPARABLE", r.at("/refusals/0/code").asText());
        assertTrue(r.get("signals").isEmpty());
    }

    @Test void profileWithoutDeclarationsKeepsStandaloneSemantics() throws Exception {
        var standalone = JSON.readTree(run(0, "histo", "fixtures/histo/arrays.txt"));
        var r = report("bundle --histo fixtures/histo/arrays.txt");
        assertEquals(standalone, r.at("/reports/0"));
        assertEquals("SINGLE_TYPE", r.at("/comparability/status").asText());
        assertTrue(r.get("signals").isEmpty());
    }

    @Test void usage() {
        for (String args : List.of("bundle", "bundle --jstack", "bundle x", "bundle --gc --histo x",
                "bundle --flame x", "bundle --flame x --flame-unit ns --flame-event unknown",
                "bundle --histo x --flame-unit ns", "bundle --max-lines 0", "bundle --gc x --top 1"))
            run(2, args.split(" "));
        assertTrue(new String(run(0, "bundle", "--help"), UTF_8).contains("--flame-event"));
    }
}
