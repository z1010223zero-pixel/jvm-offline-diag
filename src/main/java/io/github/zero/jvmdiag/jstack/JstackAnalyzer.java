package io.github.zero.jvmdiag.jstack;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.model.JstackReport;
import io.github.zero.jvmdiag.model.JstackReport.Comparability;
import io.github.zero.jvmdiag.model.JstackReport.ComparabilityCheck;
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
 * parse (with machine-readable INPUT_LIMIT_EXCEEDED refusal per DOT-006)
 * -> comparability gate -> single-dump lock analysis -> pool/cross-dump analysis
 * -> full default redaction (DOT-005) -> item-level budget pruning (DOT-003)
 * -> post-prune semantic validation (DOT-001).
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
            try {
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
                warnings.addAll(Redactor.redactList(parsed.parseWarnings(), options.redact()));
            } catch (JstackParser.InputLimitExceededException limitEx) {
                // DOT-006: emit machine-readable INPUT_LIMIT_EXCEEDED refusal JSON with zero fabricated evidence
                inputMetas.add(new InputFileMeta(
                        limitEx.sourceFileId(),
                        limitEx.fileHashSha256(),
                        null,
                        null,
                        limitEx.lineCount(),
                        limitEx.byteSize()
                ));
                String safeReason = Redactor.redact(limitEx.getMessage(), options.redact());
                boolean multiFile = files.size() > 1;
                Comparability comp = multiFile
                        ? new Comparability("INCOMPARABLE", ComparabilityChecker.PROVENANCE_UNVERIFIED, List.of(),
                                "Input limit exceeded before multi-dump comparison could run")
                        : new Comparability("SINGLE_DUMP", ComparabilityChecker.PROVENANCE_SINGLE_DUMP, List.of(), null);
                List<Refusal> refusals = new ArrayList<>();
                refusals.add(new Refusal(
                        "INPUT_LIMIT_EXCEEDED",
                        safeReason,
                        List.of("smaller_dump_or_raise_max_file_bytes_and_max_lines"),
                        List.of()
                ));
                if (multiFile) {
                    refusals.add(new Refusal(
                            "INCOMPARABLE_DUMPS",
                            "Cross-dump comparison aborted because an input exceeded resource limits.",
                            List.of("all_inputs_within_resource_limits"),
                            List.of()
                    ));
                }
                JstackReport limitReport = new JstackReport(
                        JstackReport.SCHEMA_VERSION,
                        JstackReport.TOOL_VERSION,
                        JstackReport.SOURCE_TYPE,
                        options.redact(),
                        false,
                        null,
                        inputMetas,
                        comp,
                        List.of(),
                        List.of(),
                        refusals,
                        new Summary(Map.of(), Map.of(), List.of(), List.of()),
                        Map.of(),
                        warnings
                );
                return finalizeAndValidate(limitReport, options.maxBytes());
            }
        }

        Comparability rawComp = comparabilityChecker.check(dumps, options.maxWindowMinutes());
        Comparability comparability = redactComparability(rawComp, options.redact());

        // Lock analysis runs per-dump regardless of cross-dump comparability (DOT-002)
        LockAnalyzer.LockAnalysisResult lockRes = lockAnalyzer.analyze(dumps, options.redact());
        Map<String, EvidenceItem> evidence = new LinkedHashMap<>(lockRes.evidence());

        ThreadPoolAnalyzer.PoolAnalysisResult poolRes = poolAnalyzer.analyze(
                dumps,
                comparability.status(),
                comparability.identityProvenance(),
                !lockRes.confirmedFacts().isEmpty(),
                !lockRes.lockContentionTop().isEmpty(),
                options.redact(),
                evidence
        );

        List<Refusal> refusals = new ArrayList<>();
        if ("INCOMPARABLE".equals(comparability.status())) {
            refusals.add(new Refusal(
                    "INCOMPARABLE_DUMPS",
                    Redactor.redact(comparability.reason(), options.redact()),
                    List.of("same_jvm_process_dumps", "strictly_increasing_timestamps_within_window", "distinct_sample_files"),
                    List.of()
            ));
        }
        for (ParsedDump dump : dumps) {
            if (dump.virtualThreadMarkers()) {
                refusals.add(new Refusal("INSUFFICIENT_EVIDENCE",
                        dump.sourceFileId() + ": Cannot infer virtual-thread locks, deadlocks or pinning "
                                + "from a platform-thread dump.",
                        List.of("virtual_thread_lock_ownership"), List.of()));
            }
        }
        refusals.addAll(lockRes.refusals());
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

        return finalizeAndValidate(rawReport, options.maxBytes());
    }

    private JstackReport finalizeAndValidate(JstackReport rawReport, int maxBytes) throws IOException {
        JstackReport finalReport = budgetPruner.enforceBudget(rawReport, maxBytes);
        List<String> violations = semanticValidator.validate(finalReport, maxBytes);
        if (!violations.isEmpty()) {
            throw new IllegalStateException("Internal semantic contract violation: " + String.join("; ", violations));
        }
        return finalReport;
    }

    private static Comparability redactComparability(Comparability comp, boolean redact) {
        if (!redact || comp == null) {
            return comp;
        }
        List<ComparabilityCheck> safeChecks = new ArrayList<>(comp.checks().size());
        for (ComparabilityCheck c : comp.checks()) {
            safeChecks.add(new ComparabilityCheck(c.check(), c.passed(), Redactor.redact(c.detail(), true)));
        }
        return new Comparability(comp.status(), comp.identityProvenance(), safeChecks, Redactor.redact(comp.reason(), true));
    }
}
