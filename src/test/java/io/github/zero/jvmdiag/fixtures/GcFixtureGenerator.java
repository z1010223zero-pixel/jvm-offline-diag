package io.github.zero.jvmdiag.fixtures;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class GcFixtureGenerator {
    private static volatile byte[] scratch;
    private static final byte[][] retained = new byte[5][];

    public static void main(String[] args) throws IOException {
        switch (args[0]) {
            case "gc_bt01_healthy_g1" -> {
                retained[0] = new byte[2 * 1024 * 1024];
                for (int i = 0; i < 1024; i++) scratch = new byte[256 * 1024];
                System.gc();
            }
            case "gc_bt02_growth_g1" -> {
                for (int i = 0; i < retained.length; i++) {
                    retained[i] = new byte[6 * 1024 * 1024];
                    System.gc();
                }
            }
            case "synthetic" -> generate(Path.of(args[1]), Path.of(args[2]));
            default -> throw new IllegalArgumentException(args[0]);
        }
    }

    /** Rebuild the synthetic pack from a frozen healthy log, independent of VM scheduling. */
    public static void generate(Path healthy, Path root) throws IOException {
        String g1 = "[0s][info][gc] Using G1\n";
        String parallel = "[1s][info][gc] Using Parallel\n";
        write(root, "gc_bt03_full_gc_g1/gc.log", g1 + """
                [1s][info][gc] GC(0) Pause Young (Normal) (G1 Evacuation Pause) 70M->10M(128M) 2ms
                [2s][info][gc] GC(1) Pause Young (Mixed) (G1 Evacuation Pause) 80M->24M(128M) 3ms
                [3s][info][gc,start] GC(2) Pause Full (G1 Compaction Pause)
                [3.005s][info][gc] GC(2) Pause Full (G1 Compaction Pause) 91M->40M(128M) 5ms
                """);
        write(root, "gc_neg01_parallel/gc.log", parallel);
        write(root, "gc_neg02_mixed/gc.log", g1 + parallel);
        write(root, "gc_neg03_legacy_jdk8/gc.log",
                "0.123: [GC (Allocation Failure)  8192K->1024K(32768K), 0.0020000 secs]\n");

        String capture = Files.readString(healthy).replace("\r\n", "\n");
        int cycle = capture.indexOf("Concurrent Mark Cycle\n");
        if (cycle < 0) throw new IOException("Expected a concurrent cycle start in " + healthy);
        write(root, "gc_neg04_truncated/gc.log", capture.substring(0, capture.indexOf('\n', cycle) + 1));
        write(root, "gc_neg05_missing_meta/gc.log",
                "[info][gc] GC(0) Pause Young (Normal) (G1 Evacuation Pause) 50M->14M(128M) 2ms\n");

        // Together these would be a rising four-sample series if PID checks were bypassed.
        write(root, "gc_neg06_incomparable/jvm_a.log", """
                [0s][101][info][gc] Using G1
                [1s][101][info][gc] GC(0) Pause Young (Mixed) 80M->10M(128M) 2ms
                [2s][101][info][gc] GC(1) Pause Young (Mixed) 80M->20M(128M) 2ms
                """);
        write(root, "gc_neg06_incomparable/jvm_b.log", """
                [3s][202][info][gc] Using G1
                [4s][202][info][gc] GC(2) Pause Young (Mixed) 80M->30M(128M) 2ms
                [5s][202][info][gc] GC(3) Pause Young (Mixed) 80M->40M(128M) 2ms
                """);
        write(root, "gc_neg07_redaction/gc.log", g1 +
                "[1s][info][gc] GC(0) Pause Full (token=FAKE_GC_TOKEN https://gc-secret.invalid 192.0.2.41 /home/gc-private/key) 90M->12M(128M) 3ms\n");
    }

    private static void write(Path root, String name, String text) throws IOException {
        Path file = root.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }
}
