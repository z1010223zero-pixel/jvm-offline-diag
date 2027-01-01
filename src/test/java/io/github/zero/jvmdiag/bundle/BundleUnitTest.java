package io.github.zero.jvmdiag.bundle;

import com.fasterxml.jackson.databind.node.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static io.github.zero.jvmdiag.bundle.BundleBlindTest.*;
import static org.junit.jupiter.api.Assertions.*;

class BundleUnitTest {
    private void rejects(Consumer<ObjectNode> mutation) throws Exception {
        var root = report(INCIDENT);
        mutation.accept(root);
        assertThrows(IllegalStateException.class, () -> BundleSemanticValidator.validate(JSON, root, 12288));
    }

    @Test void danglingAndCrossScopeReferences() throws Exception {
        rejects(r -> ((ArrayNode) r.at("/signals/0/evidence_ids")).add("ev-f9-1-1"));
        rejects(r -> ((ObjectNode) r.at("/reports/2/summary/top_self/0")).put("evidence_id", "ev-d1-t0"));
        rejects(r -> ((ObjectNode) r.at("/reports/0/evidence")).remove("ev-d1-t0"));
        rejects(r -> ((ArrayNode) r.at("/reports/0/evidence/ev-d1-t0/raw_line_range")).add(999));
    }

    @Test void inconsistentClaims() throws Exception {
        rejects(r -> ((ObjectNode) r.at("/reports/3/summary/top_classes/0")).put("class_name", "Unrelated"));
        rejects(r -> r.put("leak_confirmed", true));
        rejects(r -> r.withArray("confirmed_facts").addObject());
        rejects(r -> ((ObjectNode) r.get("comparability")).put("status", "UNVERIFIED"));
        rejects(r -> ((ObjectNode) r.at("/reports/2")).put("redacted", false));
        rejects(r -> ((ObjectNode) r.at("/reports/3/inputs/0")).put("source_file_id", "f0"));
    }

    @Test void compactSizeCannotBeForged() throws Exception {
        var root = report(INCIDENT + " --max-bytes 800");
        ((ObjectNode) root.get("truncation_summary")).put("actual_bytes", 1);
        assertThrows(IllegalStateException.class, () -> BundleSemanticValidator.validate(JSON, root, 800));
    }

    @Test void toctouSwapBetweenProvenanceAndSubAnalysisIsRefused(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception {
        var threads = java.nio.file.Files.copy(java.nio.file.Path.of("fixtures/bundle/threads.txt"), tmp.resolve("threads.txt"));
        var gc = java.nio.file.Files.copy(java.nio.file.Path.of("fixtures/bundle/incident.log"), tmp.resolve("incident.log"));
        var groups = new java.util.LinkedHashMap<String, java.util.List<java.nio.file.Path>>();
        groups.put("jstack", java.util.List.of(threads));
        groups.put("gc", java.util.List.of(gc));
        // Positive control: unchanged files remain COMPARABLE with CO_OBSERVED_ARTIFACTS.
        var ok = new BundleAnalyzer(JSON).analyze(groups, null, null, true, 65536, 10_000_000L, 100_000);
        assertEquals("COMPARABLE", ok.at("/comparability/status").asText());
        assertEquals("CO_OBSERVED_ARTIFACTS", ok.at("/signals/0/code").asText());
        // Negative control (DOT-017): mutating GC file between provenance snapshot and sub-analyzer read triggers conflict.
        var swapped = new BundleAnalyzer(JSON).analyze(groups, null, null, true, 65536, 10_000_000L, 100_000, () -> {
            try {
                String modified = java.nio.file.Files.readString(gc).replace("90M->12M(128M)", "92M->14M(128M)");
                java.nio.file.Files.writeString(gc, modified);
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
        assertEquals("INCOMPARABLE", swapped.at("/comparability/status").asText());
        assertEquals("CROSS_ARTIFACT_INCOMPARABLE", swapped.at("/refusals/0/code").asText());
        assertTrue(swapped.get("signals").isEmpty());
    }

    @Test void jstackToctouSwapBetweenProvenanceAndSubAnalysisIsRefusedAndSinglePassHashed(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception {
        // DOT-017: deterministic jstack two-phase swap negative control + unmodified positive control.
        var threads = java.nio.file.Files.copy(java.nio.file.Path.of("fixtures/bundle/threads.txt"), tmp.resolve("threads.txt"));
        var gc = java.nio.file.Files.copy(java.nio.file.Path.of("fixtures/bundle/incident.log"), tmp.resolve("incident.log"));
        var groups = new java.util.LinkedHashMap<String, java.util.List<java.nio.file.Path>>();
        groups.put("jstack", java.util.List.of(threads));
        groups.put("gc", java.util.List.of(gc));

        // Positive control: unmodified jstack + gc stays COMPARABLE and hash matches exact file bytes.
        var ok = new BundleAnalyzer(JSON).analyze(groups, null, null, true, 65536, 10_000_000L, 100_000);
        assertEquals("COMPARABLE", ok.at("/comparability/status").asText());
        assertEquals("CO_OBSERVED_ARTIFACTS", ok.at("/signals/0/code").asText());
        String originalHash = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(java.nio.file.Files.readAllBytes(threads)));
        assertEquals(originalHash, ok.at("/reports/0/inputs/0/file_hash_sha256").asText());

        // Negative control: mutating jstack file between provenance snapshot and JstackAnalyzer single-pass read.
        var swapped = new BundleAnalyzer(JSON).analyze(groups, null, null, true, 65536, 10_000_000L, 100_000, () -> {
            try {
                String modified = java.nio.file.Files.readString(threads).replace("\"other\"", "\"other-swapped\"");
                java.nio.file.Files.writeString(threads, modified);
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
        assertEquals("INCOMPARABLE", swapped.at("/comparability/status").asText());
        assertEquals("CROSS_ARTIFACT_INCOMPARABLE", swapped.at("/refusals/0/code").asText());
        assertTrue(swapped.get("signals").isEmpty());
        String swappedHash = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(java.nio.file.Files.readAllBytes(threads)));
        assertNotEquals(originalHash, swappedHash);
        assertEquals(swappedHash, swapped.at("/reports/0/inputs/0/file_hash_sha256").asText());
    }

    @Test void bannerOnlyGcCannotEmitBundleSignalAndYoungOnlyLinksRealEvent(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception {
        // DOT-018 negative control: banner-only GC (0 complete events) + valid histo -> INSUFFICIENT_EVIDENCE, zero signals.
        var bannerGc = java.nio.file.Files.writeString(tmp.resolve("banner.log"),
                "# host=fixture-host\n# pid=777\n# capture_timestamp=2026-01-01T10:30:00Z\n[0.010s][info][gc] Using G1\n");
        var histo = java.nio.file.Files.copy(java.nio.file.Path.of("fixtures/bundle/classes.txt"), tmp.resolve("classes.txt"));
        var bannerOut = JSON.readTree(run(0, "bundle", "--gc", bannerGc.toString(), "--histo", histo.toString()));
        assertTrue(bannerOut.get("signals").isEmpty());
        assertEquals("INSUFFICIENT_EVIDENCE", bannerOut.at("/refusals/0/code").asText());

        // DOT-018 positive control: Young-only GC (no confirmed_facts, no signals) + valid histo -> links real GC event, never ev-g1-1 banner.
        var youngGc = java.nio.file.Files.writeString(tmp.resolve("young.log"),
                "# host=fixture-host\n# pid=777\n# capture_timestamp=2026-01-01T10:30:00Z\n"
                        + "[0.010s][info][gc] Using G1\n"
                        + "[1.000s][info][gc] GC(0) Pause Young (Normal) (G1 Evacuation Pause) 50M->10M(128M) 2ms\n");
        var youngOut = (ObjectNode) JSON.readTree(run(0, "bundle", "--gc", youngGc.toString(), "--histo", histo.toString()));
        assertEquals(1, youngOut.get("signals").size());
        String gcEvId = youngOut.at("/signals/0/evidence_ids/0").asText();
        assertNotEquals("ev-g1-1", gcEvId);
        assertEquals("G1_YOUNG_NORMAL", youngOut.at("/reports/0/evidence/" + gcEvId + "/gc_event_type").asText());

        // DOT-018 validator negative control: mutating GC signal evidence to startup banner ev-g1-1 is rejected.
        ((ArrayNode) youngOut.at("/signals/0/evidence_ids")).set(0, "ev-g1-1");
        assertThrows(IllegalStateException.class, () -> BundleSemanticValidator.validate(JSON, youngOut, 12288));
    }

    @Test void legacyAndCorruptedLegacyGcPreserveOtherValidReportsInBothOrders(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception {
        // DOT-022: valid legacy JDK 8 GC log and corrupted legacy JDK 8 GC log (invalid UTF-8 bytes) paired with valid jstack.
        var legacyValid = java.nio.file.Files.writeString(tmp.resolve("legacy_valid.log"),
                "2026-01-01T10:00:00.000+0000: 0.100: [GC (Allocation Failure) 10K->5K(128K), 0.0010000 secs]\n");
        var legacyCorrupt = tmp.resolve("legacy_corrupt.log");
        byte[] prefix = "2026-01-01T10:00:00.000+0000: 0.100: [GC (Allocation Failure) 10K->5K(128K), 0.0010000 secs]\n"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] corruptBytes = new byte[prefix.length + 4];
        System.arraycopy(prefix, 0, corruptBytes, 0, prefix.length);
        corruptBytes[prefix.length] = (byte) 0xFF;
        corruptBytes[prefix.length + 1] = (byte) 0xFE;
        corruptBytes[prefix.length + 2] = 0x00;
        corruptBytes[prefix.length + 3] = '\n';
        java.nio.file.Files.write(legacyCorrupt, corruptBytes);

        String threads = "fixtures/bundle/threads.txt";
        for (var gcFile : java.util.List.of(legacyValid, legacyCorrupt)) {
            for (var args : java.util.List.of(
                    new String[]{"bundle", "--gc", gcFile.toString(), "--jstack", threads},
                    new String[]{"bundle", "--jstack", threads, "--gc", gcFile.toString()})) {
                var out = JSON.readTree(run(0, args));
                assertTrue(out.get("signals").isEmpty());
                assertEquals(2, out.get("reports").size());
                var jstackChild = out.get("reports").get(0).path("source_type").asText().equals("jstack")
                        ? out.get("reports").get(0) : out.get("reports").get(1);
                var gcChild = out.get("reports").get(0).path("source_type").asText().equals("gc")
                        ? out.get("reports").get(0) : out.get("reports").get(1);
                assertEquals("VERIFIED_LOCK_CYCLE", jstackChild.at("/confirmed_facts/0/code").asText());
                assertFalse(gcChild.path("refusals").isEmpty());
            }
        }
    }

    @Test void nativeHistogramPidReconcilesConsistentConflictingAndMissingInBothOrders(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception {
        // DOT-024: native jcmd PID prefix in Histogram must reconcile privately with cross-artifact declarations.
        String jstackContent = """
                # host=node-24
                # jvm_instance_id=jvm-24
                # pid=42424
                2026-01-01 10:30:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1 mixed mode):

                "worker-1" #1 prio=5 tid=0x1001 nid=0x11 waiting for monitor entry
                   java.lang.Thread.State: BLOCKED (on object monitor)
                        at com.example.App.run(App.java:10)
                        - waiting to lock <0x0000000700000002> (a java.lang.Object)
                        - locked <0x0000000700000001> (a java.lang.Object)

                "worker-2" #2 prio=5 tid=0x1002 nid=0x12 waiting for monitor entry
                   java.lang.Thread.State: BLOCKED (on object monitor)
                        at com.example.App.run(App.java:20)
                        - waiting to lock <0x0000000700000001> (a java.lang.Object)
                        - locked <0x0000000700000002> (a java.lang.Object)
                """;
        var jstack = java.nio.file.Files.writeString(tmp.resolve("threads.txt"), jstackContent);
        String histoBase = """
                # host=node-24
                # jvm_instance_id=jvm-24
                # capture_timestamp=2026-01-01T10:30:05Z
                """;
        String histoTable = """
                num     #instances         #bytes  class name (module)
                -------------------------------------------------------
                   1:            10            640  com.example.App
                Total            10            640
                """;

        var histoMatch = java.nio.file.Files.writeString(tmp.resolve("histo_match.txt"), histoBase + "42424:\n" + histoTable);
        var histoConflict = java.nio.file.Files.writeString(tmp.resolve("histo_conflict.txt"), histoBase + "99999:\n" + histoTable);
        var histoSelfConflict = java.nio.file.Files.writeString(tmp.resolve("histo_self_conflict.txt"),
                histoBase + "# pid=42424\n99999:\n" + histoTable);
        var histoMissing = java.nio.file.Files.writeString(tmp.resolve("histo_missing.txt"), histoBase + histoTable);

        // 1. Consistent native PID in both CLI orders -> COMPARABLE + CO_OBSERVED_ARTIFACTS, no raw PID leak.
        for (var args : java.util.List.of(
                new String[]{"bundle", "--histo", histoMatch.toString(), "--jstack", jstack.toString()},
                new String[]{"bundle", "--jstack", jstack.toString(), "--histo", histoMatch.toString()})) {
            String rawJson = new String(run(0, args), java.nio.charset.StandardCharsets.UTF_8);
            var out = JSON.readTree(rawJson);
            assertEquals("COMPARABLE", out.at("/comparability/status").asText());
            assertEquals("CO_OBSERVED_ARTIFACTS", out.at("/signals/0/code").asText());
            assertEquals(2, out.get("reports").size());
            assertFalse(rawJson.contains("42424"), "Private PID must not leak into bundle output");
        }

        // 2. Conflicting native PID (vs jstack #pid=42424 AND vs same-file #pid=42424) in both CLI orders ->
        //    INCOMPARABLE, CROSS_ARTIFACT_INCOMPARABLE, zero signals, child reports preserved, no raw PID leak.
        for (var badHisto : java.util.List.of(histoConflict, histoSelfConflict)) {
            for (var args : java.util.List.of(
                    new String[]{"bundle", "--histo", badHisto.toString(), "--jstack", jstack.toString()},
                    new String[]{"bundle", "--jstack", jstack.toString(), "--histo", badHisto.toString()})) {
                String rawJson = new String(run(0, args), java.nio.charset.StandardCharsets.UTF_8);
                var out = JSON.readTree(rawJson);
                assertEquals("INCOMPARABLE", out.at("/comparability/status").asText());
                assertEquals("CROSS_ARTIFACT_INCOMPARABLE", out.at("/refusals/0/code").asText());
                assertTrue(out.get("signals").isEmpty());
                assertEquals(2, out.get("reports").size());
                assertFalse(rawJson.contains("42424"), "Private declared PID must not leak");
                assertFalse(rawJson.contains("99999"), "Private native histogram PID must not leak");
            }
        }

        // 3. Missing native PID on histo + declared PID on jstack in both CLI orders -> COMPARABLE, no raw PID leak.
        for (var args : java.util.List.of(
                new String[]{"bundle", "--histo", histoMissing.toString(), "--jstack", jstack.toString()},
                new String[]{"bundle", "--jstack", jstack.toString(), "--histo", histoMissing.toString()})) {
            String rawJson = new String(run(0, args), java.nio.charset.StandardCharsets.UTF_8);
            var out = JSON.readTree(rawJson);
            assertEquals("COMPARABLE", out.at("/comparability/status").asText());
            assertEquals("CO_OBSERVED_ARTIFACTS", out.at("/signals/0/code").asText());
            assertEquals(2, out.get("reports").size());
            assertFalse(rawJson.contains("42424"), "Private PID must not leak");
        }
    }
}
