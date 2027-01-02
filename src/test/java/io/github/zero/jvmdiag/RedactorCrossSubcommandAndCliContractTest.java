package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.redact.Redactor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URLEncoder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class RedactorCrossSubcommandAndCliContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String LOCK = "java.util.concurrent.locks.ReentrantLock";
    private static final String ADDRESS = "0x0000000712345678";
    private static final String HEAP = "1024M->512M(2048M)";
    private static final String PRIVATE = "PrivateT41 路径 ";
    @TempDir Path tmp;

    record Sample(String text, String marker) {
        Sample(String text) { this(text, text); }
    }

    static Stream<Sample> samples() {
        var samples = new ArrayList<>(List.of(
                new Sample("203.0.113.8"), new Sample("10.9.8.7"), new Sample("172.31.4.5"),
                new Sample("192.168.1.19"), new Sample("100.64.0.1"), new Sample("100.127.255.254"),
                new Sample("2001:db8:0:1:2:3:4:abcd"), new Sample("fd7a:115c:a1e0::1234"),
                new Sample("::1"), new Sample("fe80::"),
                new Sample("[2001:db8::abcd]:443", "2001:db8::abcd"),
                new Sample("jdbc:postgresql://[2001:db8::abcd]:5432/db?user=probeUser&password=ipv6JdbcCanary", "ipv6JdbcCanary"),
                new Sample("?bearer=queryBearerCanary&mode=read", "queryBearerCanary"),
                new Sample("D:\\captures\\winCanary.hprof", "winCanary"),
                new Sample("/home/alice/unixCanary.log", "unixCanary"),
                new Sample("/var/日志/unicodeCanary.log", "unicodeCanary"),
                new Sample("\\\\vaultserver\\share\\uncCanary.txt", "uncCanary"),
                new Sample("ops41@corp.example", "ops41"),
                new Sample("node41.prod.internal", "node41"),
                new Sample("eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ0ZXN0In0.sigCanary41", "sigCanary41"),
                new Sample("Authorization: Bearer bearerCanary41", "bearerCanary41"),
                new Sample("Authorization: Basic dGVzdDpwYXNz", "dGVzdDpwYXNz"),
                new Sample("AKIA" + "X".repeat(16)), new Sample("ASIA" + "Y".repeat(16)),
                new Sample("AIza" + "z".repeat(35)), new Sample("ghp_" + "a".repeat(36)),
                new Sample("github_pat_" + "b".repeat(22) + "_" + "c".repeat(59)),
                new Sample("-----BEGIN PRIVATE KEY----- pemCanary41 -----END PRIVATE KEY-----", "pemCanary41"),
                new Sample("-Ddb.password=propCanary41", "propCanary41"),
                new Sample("-XX:HeapDumpPath=/exports/heapCanary41.hprof", "heapCanary41")));
        for (String scheme : List.of("jdbc:postgresql", "redis", "amqp", "mongodb+srv")) {
            String url = scheme + "://svc:urlCanary41%40pass@db.example/catalog";
            samples.add(new Sample(url, "urlCanary41"));
            samples.add(new Sample(URLEncoder.encode(url, UTF_8), "urlCanary41"));
        }
        return samples.stream();
    }

    private Path file(String name, String content) throws Exception {
        return Files.writeString(tmp.resolve(PRIVATE + name), content);
    }

    @ParameterizedTest
    @MethodSource("samples")
    void standaloneAndBundledEvidence(Sample sample) throws Exception {
        String value = sample.text();
        Path dump = file("threads.txt", """
                2026-01-01 10:00:00
                Full thread dump OpenJDK 64-Bit Server VM (21.0.2 mixed mode):

                "worker-%s" #1 prio=5 tid=0x1234 nid=0x10 waiting for monitor entry
                   java.lang.Thread.State: BLOCKED (on object monitor)
                        at app.Widget.run(Widget.java:12)
                        - waiting to lock <%s> (a %s)
                        - locked <0x11> (a %s)

                "other" #2 prio=5 tid=0x02 nid=0x20 waiting for monitor entry
                   java.lang.Thread.State: BLOCKED (on object monitor)
                        at app.Widget.run(Widget.java:15)
                        - waiting to lock <0x11> (a java.lang.Object)
                        - locked <%s> (a java.lang.Object)
                """.formatted(value, ADDRESS, value, LOCK, ADDRESS));
        Path gc = file("gc.log", """
                [0s][info][gc] Using G1
                [1s][info][gc] GC(0) Pause Full (%s) %s 3ms
                """.formatted(value, HEAP));
        Path flame = file("samples.folded", LOCK + ";" + value + " 12\n");
        Path histo = file("classes.txt", "num #instances #bytes class name\n1: 2 64 " + LOCK
                + "\n2: 1 32 " + value + "\nTotal 3 96\n");
        List<List<String>> commands = List.of(
                List.of("jstack", dump.toString()), List.of("gc", gc.toString()),
                List.of("flame", flame.toString(), "--event", "cpu", "--unit", "samples"),
                List.of("histo", histo.toString()),
                List.of("bundle", "--jstack", dump.toString(), "--gc", gc.toString(),
                        "--flame", flame.toString(), "--flame-event", "cpu", "--flame-unit", "samples",
                        "--histo", histo.toString()));
        for (var args : commands) {
            JsonNode raw = report(args, false);
            JsonNode safe = report(args, true);
            String command = args.get(0);
            if (command.equals("bundle")) {
                assertEquals(4, safe.required("reports").size());
                assertEquals(4, raw.required("reports").size());
                for (int i = 0; i < 4; i++) {
                    check(commands.get(i).get(0), sample, raw.get("reports").get(i), safe.get("reports").get(i));
                }
            } else {
                check(command, sample, raw, safe);
            }
            assertFalse(safe.toString().contains(sample.marker()), command);
        }
    }

    private static void check(String command, Sample sample, JsonNode raw, JsonNode safe) {
        assertFalse(raw.required("redacted").asBoolean());
        assertTrue(safe.required("redacted").asBoolean());
        assertFalse(safe.required("budget_exceeded").asBoolean());
        // Histogram class names are single tokens. Headers and PEM with spaces must be refused.
        if (command.equals("histo") && sample.text().contains(" ")) {
            for (var report : List.of(raw, safe)) {
                assertTrue(report.required("refusals").toString().contains("INVALID_INPUT"));
                assertTrue(report.required("summary").isNull());
            }
            return;
        }
        String before = raw.toString();
        String after = safe.toString();
        assertTrue(before.contains(sample.marker()), command + " arrival");
        assertFalse(after.contains(sample.marker()), command + " leak");
        assertTrue(after.contains("[REDACTED_"), command);
        if (command.equals("jstack")) {
            String escaped = sample.text().replace("\\", "\\\\");
            assertTrue(before.contains("worker-" + escaped));
            assertTrue(before.contains("(a " + escaped + ")"));
            for (String keep : List.of(ADDRESS, "tid=0x1234", "21.0.2")) assertTrue(after.contains(keep), keep);
        }
        assertTrue(after.contains(command.equals("gc") ? HEAP : LOCK), command);
    }

    record PathCase(String text, List<String> markers) {}

    static Stream<PathCase> pathComponentCases() {
        return Stream.of(
                new PathCase("/opt/leadAlpha/mid+1@v2~3/tail$4%20.log",
                        List.of("leadAlpha", "mid+1@v2~3", "tail$4%20")),
                new PathCase("/home/leadBeta/10.20.30.40/ops@corp.example/tailBeta.log",
                        List.of("leadBeta", "10.20.30.40", "ops@corp.example", "tailBeta")),
                new PathCase("/tenantLead/midGamma/tailGamma.hprof",
                        List.of("tenantLead", "midGamma", "tailGamma")),
                new PathCase("C:\\Users\\leadWin\\mid@1+2\\tailWin.conf",
                        List.of("leadWin", "mid@1+2", "tailWin")),
                new PathCase("D:/leadDrive/midDrive/tailDrive.hprof",
                        List.of("leadDrive", "midDrive", "tailDrive")),
                new PathCase("\\\\10.9.8.7\\leadShare\\midShare\\tailUnc.txt",
                        List.of("10.9.8.7", "leadShare", "midShare", "tailUnc")),
                new PathCase("file:///leadUri/midUri/tailUri.log",
                        List.of("leadUri", "midUri", "tailUri")),
                new PathCase("jar:file:/leadJar/midJar/tailJar.jar!/com/example/App.class",
                        List.of("leadJar", "midJar", "tailJar")),
                new PathCase("\"/Users/leadSpace/mid Space/tailSpace.conf\"",
                        List.of("leadSpace", "mid Space", "tailSpace")),
                new PathCase("\"C:\\Users\\leadWinSp\\mid WinSp\\tailWinSp.log\"",
                        List.of("leadWinSp", "mid WinSp", "tailWinSp")),
                new PathCase("/opt/leadParen/mid(1)[2]{3},4/tailParen.log",
                        List.of("leadParen", "mid(1)[2]{3},4", "tailParen")),
                new PathCase("C:\\leadWinPar\\mid(x86)\\tailWinPar.conf",
                        List.of("leadWinPar", "mid(x86)", "tailWinPar")),
                new PathCase("~/leadTilde/midTilde/tailTilde.log",
                        List.of("leadTilde", "midTilde", "tailTilde")),
                new PathCase("~alice/leadUserTilde/midUserTilde/tailUserTilde.conf",
                        List.of("alice", "leadUserTilde", "midUserTilde", "tailUserTilde")),
                new PathCase("../leadRelUp/midRelUp/tailRelUp.log",
                        List.of("leadRelUp", "midRelUp", "tailRelUp")),
                new PathCase("./leadRelDot/midRelDot/tailRelDot.hprof",
                        List.of("leadRelDot", "midRelDot", "tailRelDot")),
                new PathCase("..\\leadWinRel\\midWinRel\\tailWinRel.conf",
                        List.of("leadWinRel", "midWinRel", "tailWinRel")),
                new PathCase("\"~/leadTildeSp/mid TildeSp/tailTildeSp.log\"",
                        List.of("leadTildeSp", "mid TildeSp", "tailTildeSp")),
                new PathCase("\"../leadRelSp/mid RelSp/tailRelSp.conf\"",
                        List.of("leadRelSp", "mid RelSp", "tailRelSp")),
                new PathCase("'/var/leadSq/mid Sq/tailSq.log'",
                        List.of("leadSq", "mid Sq", "tailSq"))
        );
    }

    @ParameterizedTest
    @MethodSource("pathComponentCases")
    void completePathComponentRedactionAcrossStandaloneAndBundle(PathCase pathCase) throws Exception {
        String value = pathCase.text();
        boolean hasQuotesOrSpaces = value.contains("\"") || value.contains(" ");
        Path dump = file("path_threads.txt", """
                2026-01-01 10:00:00
                Full thread dump OpenJDK 64-Bit Server VM (21.0.2 mixed mode):

                "worker-1" #1 prio=5 tid=0x1234 nid=0x10 waiting for monitor entry
                   java.lang.Thread.State: BLOCKED (on object monitor)
                        at app.Widget.run(Widget.java:12)
                        - waiting to lock <%s> (a %s)
                        - locked <0x11> (a %s)
                        // path=%s

                "other" #2 prio=5 tid=0x02 nid=0x20 waiting for monitor entry
                   java.lang.Thread.State: BLOCKED (on object monitor)
                        at app.Widget.run(Widget.java:15)
                        - waiting to lock <0x11> (a java.lang.Object)
                        - locked <%s> (a java.lang.Object)
                """.formatted(ADDRESS, hasQuotesOrSpaces ? "java.lang.Object" : value, LOCK, value, ADDRESS));
        Path gc = file("path_gc.log", """
                [0s][info][gc] Using G1
                [1s][info][gc] GC(0) Pause Full (%s) %s 3ms
                """.formatted(value, HEAP));
        Path flame = file("path_samples.folded", "java/lang/Thread.run;com/app/Service.handle;" + value + " 12\n");
        Path histo = file("path_classes.txt", "num #instances #bytes class name\n1: 2 64 " + LOCK
                + "\n2: 1 32 " + value + "\nTotal 3 96\n");
        List<List<String>> commands = List.of(
                List.of("jstack", dump.toString()),
                List.of("gc", gc.toString()),
                List.of("flame", flame.toString(), "--event", "cpu", "--unit", "samples"),
                List.of("histo", histo.toString()),
                List.of("bundle", "--jstack", dump.toString(), "--gc", gc.toString(),
                        "--flame", flame.toString(), "--flame-event", "cpu", "--flame-unit", "samples",
                        "--histo", histo.toString()));
        for (var args : commands) {
            String cmd = args.get(0);
            JsonNode raw = report(args, false);
            JsonNode safe = report(args, true);
            String before = raw.toString();
            String after = safe.toString();
            if (cmd.equals("histo") && value.contains(" ")) {
                assertTrue(safe.required("refusals").toString().contains("INVALID_INPUT"));
                for (String marker : pathCase.markers()) {
                    assertFalse(after.contains(marker), cmd + " leak: " + marker);
                }
                continue;
            }
            for (String marker : pathCase.markers()) {
                assertTrue(before.contains(marker), cmd + " arrival missing: " + marker);
                assertFalse(after.contains(marker), cmd + " component leaked: " + marker);
            }
            assertTrue(after.contains("[REDACTED_"), cmd);
            if (cmd.equals("jstack")) {
                for (String keep : List.of(ADDRESS, "tid=0x1234", "21.0.2", LOCK)) {
                    assertTrue(after.contains(keep), keep);
                }
            } else if (cmd.equals("gc")) {
                assertTrue(after.contains(HEAP), "GC heap summary must stay readable");
            } else if (cmd.equals("flame")) {
                assertTrue(after.contains("com/app/Service.handle"), "Slash-separated Java frame must stay readable");
            } else if (cmd.equals("histo")) {
                assertTrue(after.contains(LOCK), "Class name must stay readable");
            }
        }
    }

    @Test
    void benignIdentifiersSurviveTogether() {
        String input = LOCK + " <" + ADDRESS + "> " + HEAP
                + " tid=0x1234 21.0.2 jdk.internal.misc.Unsafe.park java/lang/Thread.run;com/app/Service.handle;io/data/Store.put";
        assertEquals(input, Redactor.redact(input, true));
    }

    private JsonNode report(List<String> args, boolean redact) throws Exception {
        var full = new ArrayList<>(args);
        full.addAll(List.of("--max-bytes", "65536"));
        if (!redact) full.add("--no-redact");
        return JSON.readTree(run(0, full));
    }

    @ParameterizedTest
    @ValueSource(strings = {"jstack", "gc", "flame", "histo", "bundle"})
    void invalidArgumentsAndIoErrors(String command) throws Exception {
        Path missing = tmp.resolve(PRIVATE + "missing.log");
        Path dir = Files.createDirectory(tmp.resolve(PRIVATE + "directory"));
        run(2, List.of(command));
        if (command.equals("bundle")) run(2, List.of(command, "--gc"));
        if (command.equals("flame")) run(2, List.of(command, missing.toString(), "--event", "cpu"));
        var args = new ArrayList<>(List.of(command));
        if (command.equals("bundle")) args.add("--gc");
        if (command.equals("flame")) args.addAll(List.of("--event", "cpu", "--unit", "samples"));
        for (var path : List.of(missing, dir)) {
            run(1, append(args, path.toString()));
            run(1, append(args, path.toString(), "--no-redact"));
        }
        Path denied = file("denied.log", "unreadable");
        if (java.io.File.separatorChar == '\\') {
            // Windows enforces exclusive byte-range locks on reads through other handles.
            try (var channel = FileChannel.open(denied, StandardOpenOption.WRITE);
                 var ignored = channel.lock()) {
                run(1, append(args, denied.toString()));
                run(1, append(args, denied.toString(), "--no-redact"));
            }
        } else if (denied.toFile().setReadable(false, false)) {
            try {
                // Privileged Unix users may still have read access.
                if (!Files.isReadable(denied)) {
                    run(1, append(args, denied.toString()));
                    run(1, append(args, denied.toString(), "--no-redact"));
                }
            } finally {
                assertTrue(denied.toFile().setReadable(true));
            }
        }
        run(2, append(args, missing + "\0"));
        args.add(missing.toString());
        run(2, append(args, "--unknown=" + missing));
        for (String flag : List.of("--max-bytes", "--budget-bytes")) {
            run(2, append(args, flag));
            for (String bad : List.of("0", "-1", "nan", missing.toString())) run(2, append(args, flag, bad));
        }
    }

    private static List<String> append(List<String> args, String... extra) {
        var result = new ArrayList<>(args);
        result.addAll(List.of(extra));
        return result;
    }

    private String run(int expected, List<String> args) {
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        int code = Main.run(args.toArray(String[]::new), new PrintStream(stdout, true, UTF_8),
                new PrintStream(stderr, true, UTF_8));
        String out = stdout.toString(UTF_8);
        String err = stderr.toString(UTF_8);
        for (String stream : List.of(out, err)) {
            assertFalse(stream.contains("PrivateT41") || stream.contains(tmp.getFileName().toString()), args.get(0));
            assertFalse(stream.contains("\tat ") || stream.contains("Exception in thread") || stream.contains("Caused by:"));
        }
        assertEquals(expected, code, err);
        if (expected == 0) assertEquals("", err);
        else {
            assertEquals("", out);
            assertFalse(err.isBlank());
        }
        return out;
    }
}
