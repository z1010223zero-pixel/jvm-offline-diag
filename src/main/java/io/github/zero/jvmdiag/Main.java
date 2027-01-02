package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.jstack.BudgetPruner;
import io.github.zero.jvmdiag.jstack.ComparabilityChecker;
import io.github.zero.jvmdiag.jstack.JstackAnalyzer;
import io.github.zero.jvmdiag.jstack.JstackParser;
import io.github.zero.jvmdiag.gc.GcAnalyzer;
import io.github.zero.jvmdiag.gc.GcLogParser;
import io.github.zero.jvmdiag.gc.GcBudgetPruner;
import io.github.zero.jvmdiag.profile.ProfileAnalyzer;
import io.github.zero.jvmdiag.bundle.BundleAnalyzer;
import io.github.zero.jvmdiag.bundle.BundleBudgetPruner;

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

    private static final String PROFILE_OPTIONS = " [--top N] [--max-bytes N] [--max-file-bytes B]"
            + " [--max-lines L] [--redact | --no-redact]";
    private static final String FLAME_USAGE = "Usage: jvm-diag flame <stacks.folded> "
            + "--event cpu|wall|alloc|lock --unit UNIT" + PROFILE_OPTIONS;
    private static final String HISTO_USAGE = "Usage: jvm-diag histo <histogram.txt>" + PROFILE_OPTIONS;

    private static final String BUNDLE_USAGE = "Usage: jvm-diag bundle [--jstack FILE...] [--gc FILE...]"
            + " [--flame FILE... --flame-event cpu|wall|alloc|lock --flame-unit UNIT] [--histo FILE...]"
            + " [--max-bytes N] [--max-file-bytes B] [--max-lines L] [--redact | --no-redact]";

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
            out.println(FLAME_USAGE);
            out.println(HISTO_USAGE);
            out.println(BUNDLE_USAGE);
            return 0;
        }
        boolean bundle = "bundle".equals(args[0]);
        var groups = new java.util.LinkedHashMap<String, List<Path>>();
        boolean gc = "gc".equals(args[0]);
        boolean flame = "flame".equals(args[0]);
        boolean profile = flame || "histo".equals(args[0]);
        String usage = bundle ? BUNDLE_USAGE : flame ? FLAME_USAGE : profile ? HISTO_USAGE : gc ? GC_USAGE : USAGE;
        String event = null, unit = null;
        int top = 10;
        if (args.length < 2 || (!bundle && !profile && !gc && !"jstack".equals(args[0]))) {
            err.println(usage);
            return 2;
        }

        boolean redact = true;
        boolean redactionSpecified = false;
        int maxBytes = BudgetPruner.DEFAULT_MAX_BYTES;
        int maxWindowMinutes = ComparabilityChecker.DEFAULT_MAX_WINDOW_MINUTES;
        long maxFileBytes = JstackParser.DEFAULT_MAX_FILE_BYTES;
        int maxLines = JstackParser.DEFAULT_MAX_LINES;
        GcLogParser.NumericDecoratorLayout numericDecoratorLayout = GcLogParser.NumericDecoratorLayout.AUTO;
        List<Path> files = new ArrayList<>();

        try {
            for (int i = 1; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    case "--help", "-h" -> {
                        out.println(usage);
                        return 0;
                    }
                    case "--no-redact", "--redact" -> {
                        boolean requested = arg.equals("--redact");
                        if (redactionSpecified && redact != requested) {
                            throw new IllegalArgumentException("Conflicting redaction options");
                        }
                        redact = requested;
                        redactionSpecified = true;
                    }
                    case "--max-bytes" -> maxBytes = parsePositiveInt(arg, requireValue(args, ++i, arg));
                    case "--jstack", "--gc", "--flame", "--histo" -> {
                        if (!bundle || i + 1 == args.length || args[i + 1].startsWith("-"))
                            throw new IllegalArgumentException(usage);
                        var group = groups.computeIfAbsent(arg.substring(2), key -> new ArrayList<>());
                        while (i + 1 < args.length && !args[i + 1].startsWith("-")) group.add(Path.of(args[++i]));
                    }
                    case "--event", "--flame-event" -> {
                        if (bundle != arg.equals("--flame-event")) throw new IllegalArgumentException(usage);
                        if ((!flame && !bundle) || event != null) throw new IllegalArgumentException(usage);
                        event = requireValue(args, ++i, arg);
                    }
                    case "--unit", "--flame-unit" -> {
                        if (bundle != arg.equals("--flame-unit")) throw new IllegalArgumentException(usage);
                        if ((!flame && !bundle) || unit != null) throw new IllegalArgumentException(usage);
                        unit = requireValue(args, ++i, arg);
                    }
                    case "--top" -> {
                        if (!profile) throw new IllegalArgumentException(usage);
                        top = parsePositiveInt(arg, requireValue(args, ++i, arg));
                    }
                    case "--max-window-minutes" -> {
                        if (profile || bundle) throw new IllegalArgumentException(usage);
                        maxWindowMinutes = parsePositiveInt(arg, requireValue(args, ++i, arg));
                    }
                    case "--max-file-bytes" -> maxFileBytes = parsePositiveLong(arg, requireValue(args, ++i, arg));
                    case "--max-lines" -> maxLines = parsePositiveInt(arg, requireValue(args, ++i, arg));
                    case "--numeric-decorator-layout" -> {
                        if (!gc) throw new IllegalArgumentException(usage);
                        String rawLayout = requireValue(args, ++i, arg);
                        try {
                            numericDecoratorLayout = GcLogParser.NumericDecoratorLayout.parseOption(rawLayout);
                        } catch (IllegalArgumentException ex) {
                            throw new IllegalArgumentException("Invalid value for --numeric-decorator-layout (expected auto|pid-only|tid-only|pid-tid)");
                        }
                    }
                    default -> {
                        if (arg.startsWith("-")) {
                            err.println("Unknown option");
                            return 2;
                        }
                        if (bundle) throw new IllegalArgumentException(usage);
                        files.add(Path.of(arg));
                    }
                }
            }
        } catch (java.nio.file.InvalidPathException e) {
            err.println("Argument error: Invalid input path");
            return 2;
        } catch (IllegalArgumentException e) {
            err.println("Argument error: " + e.getMessage());
            return 2;
        }

        boolean needsEvent = flame || groups.containsKey("flame");
        if (profile && files.size() != 1 || bundle && groups.isEmpty()
                || !needsEvent && (event != null || unit != null)
                || needsEvent && (event == null || unit == null
                || !event.matches("cpu|wall|alloc|lock") || !unit.matches("[\\p{L}][\\p{L}0-9_./-]{0,31}"))) {
            err.println(usage);
            return 2;
        }
        if (!bundle && files.isEmpty()) {
            err.println(gc ? GC_USAGE : "Error: at least one jstack dump file must be provided.");
            return 2;
        }

        ObjectMapper mapper = new ObjectMapper();
        try {
            Object report;
            if (bundle) {
                report = new BundleAnalyzer(mapper).analyze(groups, event, unit, redact, maxBytes, maxFileBytes, maxLines);
            } else if (profile) {
                report = new ProfileAnalyzer(mapper).analyze(files.get(0), event, unit, top,
                        redact, maxBytes, maxFileBytes, maxLines);
            } else if (gc) {
                report = new GcAnalyzer(mapper).analyze(files,
                        new GcAnalyzer.Options(redact, maxBytes, maxWindowMinutes, maxFileBytes, maxLines, numericDecoratorLayout));
            } else {
                report = new JstackAnalyzer(mapper).analyze(files,
                        new JstackAnalyzer.Options(redact, maxBytes, maxWindowMinutes, maxFileBytes, maxLines));
            }
            byte[] utf8 = mapper.writeValueAsString(report).getBytes(StandardCharsets.UTF_8);
            out.write(utf8);
            out.flush();
            return 0;
        } catch (BudgetPruner.BudgetTooSmallException | BundleBudgetPruner.BudgetTooSmallException
                 | GcBudgetPruner.BudgetTooSmallException | ProfileAnalyzer.BudgetTooSmallException e) {
            err.println("Argument error: " + e.getMessage());
            return 2;
        } catch (java.io.IOException e) {
            // File-system exception messages can contain the entire input path.
            err.println("Error: I/O failure (" + e.getClass().getSimpleName() + ")");
            return 1;
        } catch (Exception e) {
            err.println("Error: Analysis failed (" + e.getClass().getSimpleName() + ")");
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
                throw new IllegalArgumentException(option + " must be > 0");
            }
            return val;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid integer for " + option);
        }
    }

    private static long parsePositiveLong(String option, String raw) {
        try {
            long val = Long.parseLong(raw);
            if (val <= 0) {
                throw new IllegalArgumentException(option + " must be > 0");
            }
            return val;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid integer for " + option);
        }
    }
}
