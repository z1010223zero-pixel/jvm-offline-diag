package io.github.zero.jvmdiag.jstack;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.model.JstackReport;
import io.github.zero.jvmdiag.model.JstackReport.Comparability;
import io.github.zero.jvmdiag.model.JstackReport.EvidenceItem;
import io.github.zero.jvmdiag.model.JstackReport.InputFileMeta;
import io.github.zero.jvmdiag.model.JstackReport.Refusal;
import io.github.zero.jvmdiag.model.JstackReport.Summary;
import io.github.zero.jvmdiag.model.ParsedDump;
import io.github.zero.jvmdiag.redact.Redactor;
import io.github.zero.jvmdiag.validate.SemanticValidator;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * End-to-end orchestrator for Phase 1 jstack analysis:
 * parse -> comparability gate -> single-dump lock analysis -> pool/cross-dump analysis
 * -> item-level budget pruning -> post-prune semantic validation.
 */
public final class JstackAnalyzer {

    public record Options(
            boolean redact,
            int maxBytes,
            int maxWindowMinutes,
            long maxFileBytes,
            int maxLines
    ) {
        public static Options defaults() {
            return new Options(
                    true,
                    BudgetPruner.DEFAULT_MAX_BYTES,
                    ComparabilityChecker.DEFAULT_MAX_WINDOW_MINUTES,
                    JstackParser.DEFAULT_MAX_FILE_BYTES,
                    JstackParser.DEFAULT_MAX_LINES
            );
        }
    }

    private final ObjectMapper mapper;
    private final JstackParser parser = new JstackParser();
    private final ComparabilityChecker comparabilityChecker = new ComparabilityChecker();
    private final LockAnalyzer lockAnalyzer = new LockAnalyzer();
    private final ThreadPoolAnalyzer poolAnalyzer = new ThreadPoolAnalyzer();
    private final BudgetPruner budgetPruner;
    private final SemanticValidator semanticValidator;

    public JstackAnalyzer(ObjectMapper mapper) {
        this.mapper = mapper;
        this.budgetPruner = new BudgetPruner(mapper);
        this.semanticValidator = new SemanticValidator(mapper);
    }

    public JstackReport analyze(List<Path> files, Options options) throws IOException {
        if (files == null || files.isEmpty()) {
            throw new IllegalArgumentException("At least one jstack file is required");
        }

        List<ParsedDump> dumps = new ArrayList<>();
        List<InputFileMeta> inputMetas = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        for (int i = 0; i < files.size(); i++) {
            String srcId = "d" + (i + 1);
            ParsedDump parsed = parser.parse(files.get(i), srcId, options.maxFileBytes(), options.maxLines());
            dumps.add(parsed);
            inputMetas.add(new InputFileMeta(
                    parsed.sourceFileId(),
                    parsed.fileHashSha256(),
                    parsed.dumpTimestampRaw(),
                    Redactor.redact(parsed.jvmHeader(), options.redact()),
                    parsed.lineCount(),
                    parsed.byteSize()
            ));
            warnings.addAll(parsed.parseWarnings());
        }

        Comparability comparability = comparabilityChecker.check(dumps, options.maxWindowMinutes());

        // Lock analysis runs per-dump regardless of cross-dump comparability (DOT-002)
        LockAnalyzer.LockAnalysisResult lockRes = lockAnalyzer.analyze(dumps, options.redact());
        Map<String, EvidenceItem> evidence = new LinkedHashMap<>(lockRes.evidence());

        ThreadPoolAnalyzer.PoolAnalysisResult poolRes = poolAnalyzer.analyze(
                dumps,
                comparability.status(),
                !lockRes.confirmedFacts().isEmpty(),
                !lockRes.lockContentionTop().isEmpty(),
                options.redact(),
                evidence
        );

        List<Refusal> refusals = new ArrayList<>();
        if ("INCOMPARABLE".equals(comparability.status())) {
            refusals.add(new Refusal(
                    "INCOMPARABLE_DUMPS",
                    comparability.reason(),
                    List.of("same_jvm_process_dumps", "strictly_increasing_timestamps_within_window", "distinct_sample_files"),
                    List.of()
            ));
        }
        refusals.addAll(poolRes.refusals());

        Summary summary = new Summary(
                poolRes.totalThreadsPerDump(),
                poolRes.threadStatesLatest(),
                poolRes.threadPools(),
                lockRes.lockContentionTop()
        );

        JstackReport rawReport = new JstackReport(
                JstackReport.SCHEMA_VERSION,
                JstackReport.TOOL_VERSION,
                JstackReport.SOURCE_TYPE,
                options.redact(),
                false,
                null,
                inputMetas,
                comparability,
                lockRes.confirmedFacts(),
                poolRes.signals(),
                refusals,
                summary,
                evidence,
                warnings
        );

        JstackReport finalReport = budgetPruner.enforceBudget(rawReport, options.maxBytes());

        List<String> violations = semanticValidator.validate(finalReport, options.maxBytes());
        if (!violations.isEmpty()) {
            throw new IllegalStateException("Internal semantic contract violation: " + String.join("; ", violations));
        }
        return finalReport;
    }
}
