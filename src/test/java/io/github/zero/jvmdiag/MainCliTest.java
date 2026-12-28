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
    void exactBoundaryStdoutByteBudgetNeverExceedsMaxBytes() throws Exception {
        // DOT-003: measure exact stdout UTF-8 bytes (no hidden line-separator overflow)
        ByteArrayOutputStream baseOut = new ByteArrayOutputStream();
        ByteArrayOutputStream baseErr = new ByteArrayOutputStream();
        assertEquals(0, Main.run(
                new String[]{"jstack", "fixtures/jstack/bt01_deadlock/dump1.txt"},
                new PrintStream(baseOut),
                new PrintStream(baseErr)
        ));
        int exactBytes = baseOut.toByteArray().length;

        // Budget == exact payload size -> must fit with stdout.length <= exactBytes and budget_exceeded=false
        ByteArrayOutputStream eqOut = new ByteArrayOutputStream();
        ByteArrayOutputStream eqErr = new ByteArrayOutputStream();
        assertEquals(0, Main.run(
                new String[]{"jstack", "fixtures/jstack/bt01_deadlock/dump1.txt", "--max-bytes", String.valueOf(exactBytes)},
                new PrintStream(eqOut),
                new PrintStream(eqErr)
        ));
        assertTrue(eqOut.toByteArray().length <= exactBytes,
                "stdout byte length " + eqOut.toByteArray().length + " exceeded exact max_bytes " + exactBytes);
        assertFalse(mapper.readTree(eqOut.toByteArray()).get("budget_exceeded").asBoolean());

        // Budget == exactBytes - 1 -> must prune/compact so stdout.length <= exactBytes - 1
        ByteArrayOutputStream minusOneOut = new ByteArrayOutputStream();
        ByteArrayOutputStream minusOneErr = new ByteArrayOutputStream();
        assertEquals(0, Main.run(
                new String[]{"jstack", "fixtures/jstack/bt01_deadlock/dump1.txt", "--max-bytes", String.valueOf(exactBytes - 1)},
                new PrintStream(minusOneOut),
                new PrintStream(minusOneErr)
        ));
        assertTrue(minusOneOut.toByteArray().length <= exactBytes - 1,
                "stdout byte length exceeded exactBytes - 1");
        assertNotNull(mapper.readTree(minusOneOut.toByteArray()).get("schema_version"));
    }

    @Test
    void inputLimitExceededEmitsMachineReadableRefusalJsonWithZeroFabricatedEvidence() throws Exception {
        // DOT-006: byte limit exceeded
        ByteArrayOutputStream byteOut = new ByteArrayOutputStream();
        ByteArrayOutputStream byteErr = new ByteArrayOutputStream();
        int rcByte = Main.run(
                new String[]{"jstack", "fixtures/jstack/bt01_deadlock/dump1.txt", "--max-file-bytes", "100"},
                new PrintStream(byteOut),
                new PrintStream(byteErr)
        );
        assertEquals(0, rcByte);
        assertEquals("", byteErr.toString(StandardCharsets.UTF_8));
        JsonNode byteRoot = mapper.readTree(byteOut.toByteArray());
        assertEquals("INPUT_LIMIT_EXCEEDED", byteRoot.get("refusals").get(0).get("code").asText());
        assertEquals(0, byteRoot.get("confirmed_facts").size());
        assertEquals(0, byteRoot.get("signals").size());
        assertEquals(0, byteRoot.get("evidence").size());

        // DOT-006: line limit exceeded
        ByteArrayOutputStream lineOut = new ByteArrayOutputStream();
        ByteArrayOutputStream lineErr = new ByteArrayOutputStream();
        int rcLine = Main.run(
                new String[]{"jstack", "fixtures/jstack/bt01_deadlock/dump1.txt", "--max-lines", "5"},
                new PrintStream(lineOut),
                new PrintStream(lineErr)
        );
        assertEquals(0, rcLine);
        assertEquals("", lineErr.toString(StandardCharsets.UTF_8));
        JsonNode lineRoot = mapper.readTree(lineOut.toByteArray());
        assertEquals("INPUT_LIMIT_EXCEEDED", lineRoot.get("refusals").get(0).get("code").asText());
        assertEquals(0, lineRoot.get("evidence").size());
    }

    @Test
    void duplicateAndOutOfOrderDumpsEmitIncomparableRefusalViaCli() throws Exception {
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
