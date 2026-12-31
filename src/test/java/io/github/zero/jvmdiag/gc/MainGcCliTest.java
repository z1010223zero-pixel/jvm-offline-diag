package io.github.zero.jvmdiag.gc;

import io.github.zero.jvmdiag.Main;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import java.io.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class MainGcCliTest extends GcTestSupport {
    private byte[] run(int expected, String... args) {
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        int rc = Main.run(args, new PrintStream(stdout), new PrintStream(stderr));
        assertEquals(expected, rc, stderr.toString(UTF_8));
        if (rc == 0) assertEquals(0, stderr.size());
        else {
            assertTrue(stderr.size() > 0);
            assertEquals(0, stdout.size());
        }
        return stdout.toByteArray();
    }

    private JsonNode refusal(String code, String... args) throws Exception {
        byte[] raw = run(0, args);
        assertEquals('}', raw[raw.length - 1]);
        var r = mapper.readTree(raw);
        assertEquals("gc", r.path("source_type").asText());
        assertEquals("1.0.0", r.path("schema_version").asText());
        assertTrue(r.path("refusals").findValuesAsText("code").contains(code));
        assertTrue(r.path("signals").isEmpty());
        return r;
    }

    @Test void refusalExitCodes() throws Exception {
        String f = log(samples(MIXED, 10, 20, 30, 40)).toString();
        refusal("INCOMPARABLE_LOGS", "gc", f, f);
        refusal("UNSUPPORTED_LOG_FORMAT", "gc", log("[Full GC ...]").toString());
        refusal("UNSUPPORTED_COLLECTOR", "gc", log("[gc] Using ZGC").toString());
        refusal("MIXED_COLLECTORS", "gc", log(HEADER + "[gc] Using Serial").toString());
        refusal("TRUNCATED_LOG", "gc", log(HEADER + "[gc,start] GC(1) Pause Full").toString());
        refusal("INSUFFICIENT_EVIDENCE", "gc", log(HEADER).toString());
        for (String flag : List.of("--max-file-bytes", "--max-lines")) {
            var limit = refusal("INPUT_LIMIT_EXCEEDED", "gc", f, flag, "1");
            assertTrue(limit.at("/inputs/0/file_hash_sha256").isNull());
            for (String key : List.of("evidence", "confirmed_facts", "signals"))
                assertTrue(limit.get(key).isEmpty());
            assertTrue(limit.at("/refusals/0/evidence_ids").isEmpty());
        }
        refusal("BUDGET_EXCEEDED", "gc", f, "--max-bytes", "900");
    }

    @Test void exactBoundaryRedactionAndCompactBytes() throws Exception {
        String f = log(HEADER + pause(1, "Full (测试🔥 token=SYNTHETIC https://secret.invalid 10.42.20.1 /home/alice/key)", 12)).toString();
        String raw = new String(run(0, "gc", "--no-redact", f), UTF_8);
        byte[] safe = run(0, "gc", f);
        String json = new String(safe, UTF_8);
        for (String marker : List.of("SYNTHETIC", "secret.invalid", "10.42.20.1", "alice")) {
            assertTrue(raw.contains(marker));
            assertFalse(json.contains(marker));
        }
        assertTrue(json.contains("测试🔥"));
        assertTrue(json.contains("100M->12M(128M) 2.5ms"));
        assertArrayEquals(safe, run(0, "gc", f, "--redact", "--max-bytes", "" + safe.length));
        byte[] compact = run(0, "gc", f, "--max-bytes", "900");
        assertTrue(compact.length <= 900);
        assertEquals(compact.length, mapper.readTree(compact).at("/truncation_summary/actual_bytes").asInt());
    }

    @Test void rejectsImpossibleBudgetWithoutExceedingIt() throws Exception {
        run(2, "gc", log(HEADER).toString(), "--max-bytes", "1");
    }

    @Test void usageAndIo() {
        assertTrue(new String(run(0, "gc", "--help"), UTF_8).contains("gc"));
        run(2, "gc");
        run(2, "gc", "--unknown");
        run(2, "gc", "--max-lines", "0");
        run(2, "gc", "--max-window-minutes");
        run(1, "gc", dir.resolve("absent").toString());
    }
}
