package io.github.zero.jvmdiag.gc;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.model.GcReport;
import io.github.zero.jvmdiag.model.GcReport.*;
import io.github.zero.jvmdiag.model.ParsedGcLog;
import io.github.zero.jvmdiag.validate.GcSemanticValidator;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

public final class GcAnalyzer {
    public record Options(boolean redact, int maxBytes, int maxWindowMinutes, long maxFileBytes, int maxLines,
                          GcLogParser.NumericDecoratorLayout numericDecoratorLayout) {
        public Options(boolean redact, int maxBytes, int maxWindowMinutes, long maxFileBytes, int maxLines) {
            this(redact, maxBytes, maxWindowMinutes, maxFileBytes, maxLines, GcLogParser.NumericDecoratorLayout.AUTO);
        }

        public static Options defaults() {
            return new Options(true, GcBudgetPruner.DEFAULT_MAX_BYTES, 30,
                    GcLogParser.DEFAULT_MAX_FILE_BYTES, GcLogParser.DEFAULT_MAX_LINES,
                    GcLogParser.NumericDecoratorLayout.AUTO);
        }
    }

    private final GcBudgetPruner pruner;
    private final GcSemanticValidator validator;

    public GcAnalyzer(ObjectMapper mapper) {
        pruner = new GcBudgetPruner(mapper);
        validator = new GcSemanticValidator(mapper);
    }

    public GcReport analyze(List<Path> files, Options options) throws IOException {
        if (files.isEmpty()) throw new IllegalArgumentException("At least one GC log is required");
        var logs = new ArrayList<ParsedGcLog>();
        var parser = new GcLogParser();
        GcReport raw;
        try {
            for (Path file : files) {
                logs.add(parser.parse(file, "g" + (logs.size() + 1), options.maxFileBytes(),
                        options.maxLines(), options.redact(), options.numericDecoratorLayout()));
            }
            raw = new GcSeriesAnalyzer().analyze(logs, options);
        } catch (GcLogParser.InputLimitExceededException ex) {
            boolean multi = files.size() > 1;
            var inputs = new ArrayList<InputFileMeta>();
            logs.forEach(l -> inputs.add(l.input()));
            inputs.add(ex.input);
            var refusals = new ArrayList<Refusal>();
            refusals.add(new Refusal("INPUT_LIMIT_EXCEEDED", ex.getMessage()));
            if (multi) refusals.add(new Refusal("INCOMPARABLE_LOGS", "Input comparison aborted"));
            raw = new GcReport(GcReport.SCHEMA_VERSION, GcReport.TOOL_VERSION, GcReport.SOURCE_TYPE,
                    options.redact(), false, null, inputs, new Comparability(multi ? "INCOMPARABLE" : "SINGLE_FILE",
                    "UNKNOWN", multi ? "UNVERIFIED" : "SINGLE_FILE", List.of(), null), List.of(), List.of(),
                    refusals, new Summary(0, 0, 0, null, "NONE", "INCOMPARABLE", 0, null, List.of(), List.of()),
                    Map.of(), List.of());
        }
        var report = pruner.enforceBudget(raw, options.maxBytes());
        var errors = validator.validate(report, options.maxBytes());
        if (!errors.isEmpty()) throw new IllegalStateException(String.join("; ", errors));
        return report;
    }
}
