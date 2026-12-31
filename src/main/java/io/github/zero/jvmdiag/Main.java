package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.jstack.BudgetPruner;
import io.github.zero.jvmdiag.jstack.ComparabilityChecker;
import io.github.zero.jvmdiag.jstack.JstackAnalyzer;
import io.github.zero.jvmdiag.jstack.JstackParser;
import io.github.zero.jvmdiag.gc.GcAnalyzer;
import io.github.zero.jvmdiag.gc.GcBudgetPruner;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * CLI entrypoint for jvm-offline-diag.
 * Writes exact UTF-8 JSON bytes strictly to stdout (no extra platform line separator, DOT-003)
 * and errors to stderr.
 */
public final class Main {

    private static final String USAGE =
            "Usage: jvm-diag jstack <dump1.txt> [dump2.txt ...] "
                    + "[--max-bytes N] [--max-window-minutes M] [--max-file-bytes B] [--max-lines L] "
                    + "[--redact | --no-redact]";

    private static final String GC_USAGE = "Usage: jvm-diag gc <gc.log> [rotation.log ...] "
            + "[--max-bytes N] [--max-window-minutes M] [--max-file-bytes B] [--max-lines L] "
            + "[--redact | --no-redact]";

    public static void main(String[] args) {
        int rc = run(args, System.out, System.err);
        if (rc != 0) {
            System.exit(rc);
        }
    }

    public static int run(String[] args) {
        return run(args, System.out, System.err);
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        if (args == null || args.length == 0) {
            err.println(USAGE);
            return 2;
        }
        if ("--help".equals(args[0]) || "-h".equals(args[0])) {
            out.println(USAGE);
            out.println(GC_USAGE);
            return 0;
        }
        boolean gc = "gc".equals(args[0]);
        if (args.length < 2 || (!gc && !"jstack".equals(args[0]))) {
            err.println(gc ? GC_USAGE : USAGE);
            return 2;
        }

        boolean redact = true;
        int maxBytes = BudgetPruner.DEFAULT_MAX_BYTES;
        int maxWindowMinutes = ComparabilityChecker.DEFAULT_MAX_WINDOW_MINUTES;
        long maxFileBytes = JstackParser.DEFAULT_MAX_FILE_BYTES;
        int maxLines = JstackParser.DEFAULT_MAX_LINES;
        List<Path> files = new ArrayList<>();

        try {
            for (int i = 1; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    case "--help", "-h" -> {
                        out.println(gc ? GC_USAGE : USAGE);
                        return 0;
                    }
                    case "--no-redact" -> redact = false;
                    case "--redact" -> redact = true;
                    case "--max-bytes" -> maxBytes = parsePositiveInt(arg, requireValue(args, ++i, arg));
                    case "--max-window-minutes" -> maxWindowMinutes = parsePositiveInt(arg, requireValue(args, ++i, arg));
                    case "--max-file-bytes" -> maxFileBytes = parsePositiveLong(arg, requireValue(args, ++i, arg));
                    case "--max-lines" -> maxLines = parsePositiveInt(arg, requireValue(args, ++i, arg));
                    default -> {
                        if (arg.startsWith("-")) {
                            err.println("Unknown option: " + arg);
                            return 2;
                        }
                        files.add(Path.of(arg));
                    }
                }
            }
        } catch (IllegalArgumentException e) {
            err.println("Argument error: " + e.getMessage());
            return 2;
        }

        if (files.isEmpty()) {
            err.println(gc ? GC_USAGE : "Error: at least one jstack dump file must be provided.");
            return 2;
        }

        ObjectMapper mapper = new ObjectMapper();
        try {
            Object report = gc
                    ? new GcAnalyzer(mapper).analyze(files,
                            new GcAnalyzer.Options(redact, maxBytes, maxWindowMinutes, maxFileBytes, maxLines))
                    : new JstackAnalyzer(mapper).analyze(files,
                            new JstackAnalyzer.Options(redact, maxBytes, maxWindowMinutes, maxFileBytes, maxLines));
            byte[] utf8 = mapper.writeValueAsString(report).getBytes(StandardCharsets.UTF_8);
            out.write(utf8);
            out.flush();
            return 0;
        } catch (GcBudgetPruner.BudgetTooSmallException e) {
            err.println("Argument error: " + e.getMessage());
            return 2;
        } catch (Exception e) {
            err.println("Error: " + e.getMessage());
            return 1;
        }
    }

    private static String requireValue(String[] args, int index, String option) {
        if (index >= args.length) {
            throw new IllegalArgumentException("Missing value for " + option);
        }
        return args[index];
    }

    private static int parsePositiveInt(String option, String raw) {
        try {
            int val = Integer.parseInt(raw);
            if (val <= 0) {
                throw new IllegalArgumentException(option + " must be > 0, got: " + raw);
            }
            return val;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid integer for " + option + ": " + raw);
        }
    }

    private static long parsePositiveLong(String option, String raw) {
        try {
            long val = Long.parseLong(raw);
            if (val <= 0) {
                throw new IllegalArgumentException(option + " must be > 0, got: " + raw);
            }
            return val;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid integer for " + option + ": " + raw);
        }
    }
}
