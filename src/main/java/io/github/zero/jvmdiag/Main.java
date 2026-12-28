package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.jstack.BudgetPruner;
import io.github.zero.jvmdiag.jstack.ComparabilityChecker;
import io.github.zero.jvmdiag.jstack.JstackAnalyzer;
import io.github.zero.jvmdiag.jstack.JstackParser;
import io.github.zero.jvmdiag.model.JstackReport;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * CLI entrypoint for jvm-offline-diag (Phase 1: jstack).
 * Writes structured JSON strictly to stdout and errors to stderr.
 */
public final class Main {

    public static void main(String[] args) {
        int rc = run(args);
        if (rc != 0) {
            System.exit(rc);
        }
    }

    public static int run(String[] args) {
        if (args.length < 2 || !"jstack".equals(args[0])) {
            System.err.println("Usage: jvm-diag jstack <dump1.txt> [dump2.txt ...] "
                    + "[--max-bytes N] [--max-window-minutes M] [--max-file-bytes B] [--no-redact]");
            return 2;
        }

        boolean redact = true;
        int maxBytes = BudgetPruner.DEFAULT_MAX_BYTES;
        int maxWindowMinutes = ComparabilityChecker.DEFAULT_MAX_WINDOW_MINUTES;
        long maxFileBytes = JstackParser.DEFAULT_MAX_FILE_BYTES;
        int maxLines = JstackParser.DEFAULT_MAX_LINES;
        List<Path> files = new ArrayList<>();

        for (int i = 1; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--no-redact" -> redact = false;
                case "--redact" -> redact = true;
                case "--max-bytes" -> maxBytes = Integer.parseInt(args[++i]);
                case "--max-window-minutes" -> maxWindowMinutes = Integer.parseInt(args[++i]);
                case "--max-file-bytes" -> maxFileBytes = Long.parseLong(args[++i]);
                case "--max-lines" -> maxLines = Integer.parseInt(args[++i]);
                default -> {
                    if (arg.startsWith("--")) {
                        System.err.println("Unknown option: " + arg);
                        return 2;
                    }
                    files.add(Path.of(arg));
                }
            }
        }

        if (files.isEmpty()) {
            System.err.println("Error: at least one jstack dump file must be provided.");
            return 2;
        }

        ObjectMapper mapper = new ObjectMapper();
        JstackAnalyzer analyzer = new JstackAnalyzer(mapper);
        try {
            JstackReport report = analyzer.analyze(
                    files,
                    new JstackAnalyzer.Options(redact, maxBytes, maxWindowMinutes, maxFileBytes, maxLines)
            );
            System.out.println(mapper.writeValueAsString(report));
            return 0;
        } catch (Exception e) {
            System.err.println("Error: " + e.getMessage());
            return 1;
        }
    }
}
