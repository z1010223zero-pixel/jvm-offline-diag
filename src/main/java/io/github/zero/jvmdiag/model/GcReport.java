package io.github.zero.jvmdiag.model;

import com.fasterxml.jackson.databind.PropertyNamingStrategies.SnakeCaseStrategy;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.util.List;
import java.util.Map;

@JsonNaming(SnakeCaseStrategy.class)
public record GcReport(String schemaVersion, String toolVersion, String sourceType, boolean redacted,
                       boolean budgetExceeded, TruncationSummary truncationSummary, List<InputFileMeta> inputs,
                       Comparability comparability, List<Finding> confirmedFacts, List<Finding> signals,
                       List<Refusal> refusals, Summary summary, Map<String, EvidenceItem> evidence,
                       List<String> parseWarnings) {
    public static final String SCHEMA_VERSION = "1.0.0";
    public static final String TOOL_VERSION = "0.1.0-SNAPSHOT";
    public static final String SOURCE_TYPE = "gc";

    @JsonNaming(SnakeCaseStrategy.class)
    public record TruncationSummary(int maxBytes, int actualBytes, List<String> prunedSections) {}

    @JsonNaming(SnakeCaseStrategy.class)
    public record InputFileMeta(String sourceFileId, String fileHashSha256, String detectedLogFormat,
                                String detectedCollector, String collectorProvenance, String firstTimestamp,
                                String lastTimestamp, String pid, int lineCount, long byteSize) {}

    @JsonNaming(SnakeCaseStrategy.class)
    public record Comparability(String status, String collectorStatus, String identityProvenance,
                                List<Check> checks, String reason) {}

    public record Check(String check, boolean passed, String detail) {}

    @JsonNaming(SnakeCaseStrategy.class)
    public record Finding(String code, String summary, Map<String, Object> details, List<String> evidenceIds) {}

    @JsonNaming(SnakeCaseStrategy.class)
    public record Refusal(String code, String reason, List<String> missingEvidence, List<String> evidenceIds) {
        public Refusal(String code, String reason) {
            this(code, reason, List.of(), List.of());
        }
    }

    @JsonNaming(SnakeCaseStrategy.class)
    public record EvidenceItem(String evidenceId, String sourceFileId, String eventTimestamp,
                               List<Integer> rawLineRange, Integer gcId, String gcEventType, String excerpt) {}

    public record Cause(String cause, int count) {}

    @JsonNaming(SnakeCaseStrategy.class)
    public record OverallStw(Double nonGcPauseTimeRatio) {}

    @JsonNaming(SnakeCaseStrategy.class)
    public record Summary(int totalEventsParsed, int completeEvents, int incompleteEvents,
                          Double observationWindowMs, String windowSource, String windowStatus,
                          double stwPauseTotalMs, Double nonGcPauseTimeRatio, List<Series> series,
                          List<Cause> gcCausesTop) {
        @com.fasterxml.jackson.annotation.JsonProperty("overall_stw")
        public OverallStw overallStw() { return new OverallStw(nonGcPauseTimeRatio); }

        public Summary prune(boolean dropSamples) {
            return new Summary(totalEventsParsed, completeEvents, incompleteEvents, observationWindowMs,
                    windowSource, windowStatus, stwPauseTotalMs, nonGcPauseTimeRatio,
                    dropSamples ? series.stream().map(Series::withoutSamples).toList() : series, List.of());
        }
    }

    @JsonNaming(SnakeCaseStrategy.class)
    public record Series(String collector, String gcEventType, boolean isStwPause, int eventCount,
                         Double pauseMsMin, Double pauseMsP50, Double pauseMsP95, Double pauseMsMax,
                         Double pauseMsTotal, Double heapAfterMbFirst, Double heapAfterMbLast,
                         Double heapAfterMbMax, Double heapCapacityMbMax, Double observationWindowMs,
                         Double pauseShareOfWindow, List<String> sampleEvidenceIds) {
        Series withoutSamples() {
            return new Series(collector, gcEventType, isStwPause, eventCount, pauseMsMin, pauseMsP50,
                    pauseMsP95, pauseMsMax, pauseMsTotal, heapAfterMbFirst, heapAfterMbLast, heapAfterMbMax,
                    heapCapacityMbMax, observationWindowMs, pauseShareOfWindow, List.of());
        }
    }
}
