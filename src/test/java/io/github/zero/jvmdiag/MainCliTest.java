package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class MainCliTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void helpReturnsZeroWithoutError() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int rc = Main.run(new String[]{"--help"}, new PrintStream(out), new PrintStream(err));
        assertEquals(0, rc);
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("Usage: jvm-diag jstack"));
        assertEquals("", err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void invalidArgumentsReturnExitCodeTwoWithoutThrowing() {
        assertEquals(2, runErr(new String[]{}));
        assertEquals(2, runErr(new String[]{"jstack"}));
        assertEquals(2, runErr(new String[]{"jstack", "fixtures/jstack/bt01_deadlock/dump1.txt", "--max-bytes"}));
        assertEquals(2, runErr(new String[]{"jstack", "fixtures/jstack/bt01_deadlock/dump1.txt", "--max-bytes", "abc"}));
        assertEquals(2, runErr(new String[]{"jstack", "fixtures/jstack/bt01_deadlock/dump1.txt", "--max-bytes", "0"}));
        assertEquals(2, runErr(new String[]{"jstack", "fixtures/jstack/bt01_deadlock/dump1.txt", "--max-file-bytes", "-5"}));
        assertEquals(2, runErr(new String[]{"jstack", "fixtures/jstack/bt01_deadlock/dump1.txt", "--unknown-flag"}));
    }

    @Test
    void validCliOutputsJsonToStdout() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int rc = Main.run(
                new String[]{"jstack", "fixtures/jstack/bt01_deadlock/dump1.txt"},
                new PrintStream(out),
                new PrintStream(err)
        );
        assertEquals(0, rc);
        assertEquals("", err.toString(StandardCharsets.UTF_8));
        JsonNode root = mapper.readTree(out.toString(StandardCharsets.UTF_8));
        assertEquals("1.0.0", root.get("schema_version").asText());
        assertEquals(1, root.get("confirmed_facts").size());
    }

    @Test
    void duplicateAndOutOfOrderDumpsEmitIncomparableRefusalViaCli() throws Exception {
        // Duplicate dump
        ByteArrayOutputStream dupOut = new ByteArrayOutputStream();
        ByteArrayOutputStream dupErr = new ByteArrayOutputStream();
        int rcDup = Main.run(
                new String[]{
                        "jstack",
                        "fixtures/jstack/bt02_idle_pool/dump1.txt",
                        "fixtures/jstack/bt02_idle_pool/dump1.txt"
                },
                new PrintStream(dupOut),
                new PrintStream(dupErr)
        );
        assertEquals(0, rcDup);
        JsonNode dupRoot = mapper.readTree(dupOut.toString(StandardCharsets.UTF_8));
        assertEquals("INCOMPARABLE", dupRoot.get("comparability").get("status").asText());
        assertEquals("INCOMPARABLE_DUMPS", dupRoot.get("refusals").get(0).get("code").asText());
        assertEquals(0, dupRoot.get("signals").size());

        // Out-of-order dumps
        ByteArrayOutputStream orderOut = new ByteArrayOutputStream();
        ByteArrayOutputStream orderErr = new ByteArrayOutputStream();
        int rcOrder = Main.run(
                new String[]{
                        "jstack",
                        "fixtures/jstack/bt02_idle_pool/dump3.txt",
                        "fixtures/jstack/bt02_idle_pool/dump1.txt"
                },
                new PrintStream(orderOut),
                new PrintStream(orderErr)
        );
        assertEquals(0, rcOrder);
        JsonNode orderRoot = mapper.readTree(orderOut.toString(StandardCharsets.UTF_8));
        assertEquals("INCOMPARABLE", orderRoot.get("comparability").get("status").asText());
        assertEquals("INCOMPARABLE_DUMPS", orderRoot.get("refusals").get(0).get("code").asText());
        assertEquals(0, orderRoot.get("signals").size());
    }

    private int runErr(String[] args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int rc = Main.run(args, new PrintStream(out), new PrintStream(err));
        assertEquals("", out.toString(StandardCharsets.UTF_8));
        assertFalse(err.toString(StandardCharsets.UTF_8).isBlank());
        return rc;
    }
}
