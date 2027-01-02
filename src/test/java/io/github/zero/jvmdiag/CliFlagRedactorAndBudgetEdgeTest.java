package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.redact.Redactor;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class CliFlagRedactorAndBudgetEdgeTest {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final String NAME = "edge probe 诊断 192.0.2.41 node.corp password=canary42";
    @TempDir Path temp;

    enum Command {
        jstack("jstack/bt01_deadlock/dump1.txt"),
        gc("gc/gc_bt03_full_gc_g1/gc.log"),
        flame("flame/recursive.folded"),
        histo("histo/arrays.txt"),
        bundle("bundle/threads.txt");

        final String fixture;
        Command(String fixture) { this.fixture = fixture; }

        List<String> args(String path) {
            var args = new ArrayList<String>();
            args.add(name());
            if (this == bundle) args.add("--jstack");
            args.add(path);
            if (this == flame) args.addAll(List.of("--event", "cpu", "--unit", "samples"));
            return args;
        }
    }

    private void check(int expected, List<String> args, String... flags) throws Exception {
        var argv = new ArrayList<>(args);
        argv.addAll(List.of(flags));
        for (int run = 0; run < 2; run++) {
            var out = new ByteArrayOutputStream();
            var err = new ByteArrayOutputStream();
            int code = Main.run(argv.toArray(String[]::new), new PrintStream(out, true, UTF_8),
                    new PrintStream(err, true, UTF_8));
            for (String stream : List.of(out.toString(UTF_8), err.toString(UTF_8))) {
                for (String marker : List.of(temp.getFileName().toString(), "edge probe", "诊断",
                        "192.0.2.41", "node.corp", "canary42")) {
                    assertFalse(stream.contains(marker), "input marker leaked");
                }
            }
            assertEquals(expected, code);
            if (code == 0) {
                assertEquals(0, err.size());
                assertTrue(JSON.readTree(out.toByteArray()).isObject());
                if (flags.length == 2 && flags[0].equals("--max-bytes")) {
                    assertTrue(out.size() <= Integer.parseInt(flags[1]));
                }
            } else {
                assertEquals(0, out.size());
                assertFalse(err.toString(UTF_8).isBlank());
            }
        }
    }

    @ParameterizedTest @EnumSource(Command.class)
    void paths(Command cmd) throws Exception {
        Path path = temp.resolve(NAME);
        check(2, List.of(cmd.name()));
        check(2, cmd.args(path + "\0"));
        check(1, cmd.args(path.toString()));
        check(1, cmd.args(Files.createDirectory(path).toString()));
    }

    @ParameterizedTest @EnumSource(Command.class)
    void malformedFiles(Command cmd) throws Exception {
        Path path = Files.createFile(temp.resolve(NAME));
        var args = cmd.args(path.toString());
        check(0, args);
        // Both jstack and this bundle read through JstackParser, which rejects binary data as I/O.
        int binaryExit = cmd == Command.jstack || cmd == Command.bundle ? 1 : 0;
        Files.write(path, new byte[]{0, 1, 0});
        check(binaryExit, args);
        Files.write(path, new byte[]{0, (byte) 0xff, 0});
        check(binaryExit, args);
    }

    private List<String> valid(Command cmd) throws Exception {
        return cmd.args(Files.copy(Path.of("fixtures", cmd.fixture), temp.resolve(NAME)).toString());
    }

    @ParameterizedTest @EnumSource(Command.class)
    void flags(Command cmd) throws Exception {
        var args = valid(cmd);
        check(2, args, "--unknown=" + NAME);
        check(2, args, "--max-bytes", NAME);
        check(2, args, "--max-bytes");
        check(2, args, "--redact", "--no-redact");
        check(2, args, "--no-redact", "--redact");
    }

    @ParameterizedTest @EnumSource(Command.class)
    void budgets(Command cmd) throws Exception {
        var args = valid(cmd);
        check(0, args);
        for (int cap : new int[]{0, -1, 1, 100, 4096}) {
            check(cap == 4096 ? 0 : 2, args, "--max-bytes", Integer.toString(cap));
        }
    }

    @ParameterizedTest(name = "redaction case {index}")
    @ValueSource(strings = {
            "2001:db8:abcd:0:1:2:3:4", "[2001:db8::abcd]:443", "::1",
            "jdbc:postgresql://probeUser:canary42@node.corp/db",
            "jdbc:postgresql://[2001:db8::abcd]:5432/db?user=probeUser&password=canary42",
            "?bearer=canary42&mode=read", "?access_token=canary42",
            "\\\\probeShare\\team\\canary42", "\"\\\\probeShare\\team files\\canary42\""
    })
    void preservesJvmIdentifiers(String input) {
        String ids = "locked <0x00000000abc123ef> object=0xcafe tid=0x1234 nid=0x55";
        String result = Redactor.redact(input + " " + ids, true);
        assertTrue(result.endsWith(" " + ids));
        assertTrue(result.contains("[REDACTED_"));
        for (String marker : List.of("2001", "db8", "abcd", "::1", "probeUser", "canary42", "probeShare")) {
            assertFalse(result.contains(marker), "unmasked diagnostic field");
        }
    }
}
