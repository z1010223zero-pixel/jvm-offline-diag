package io.github.zero.jvmdiag.gc;

import io.github.zero.jvmdiag.model.GcReport;
import io.github.zero.jvmdiag.model.GcReport.*;
import io.github.zero.jvmdiag.model.ParsedGcLog;
import io.github.zero.jvmdiag.model.ParsedGcLog.*;
import java.math.BigDecimal;
import java.math.MathContext;
import java.util.*;

final class GcSeriesAnalyzer {
    private final Map<String, EvidenceItem> evidence = new LinkedHashMap<>();
    private final List<Finding> facts = new ArrayList<>();
    private final List<Finding> signals = new ArrayList<>();
    private final GcTrendAnalyzer trend = new GcTrendAnalyzer();

    GcReport analyze(List<ParsedGcLog> logs, GcAnalyzer.Options options) {
        // Assign IDs in CLI order, then order whole files on a shared clock. Never
        // sort individual lines or events: reversals within a file must still fail.
        var inputs = logs.stream().map(ParsedGcLog::input).toList();
        boolean wall = logs.stream().allMatch(l -> l.first().wallExact() != null);
        boolean uptime = logs.stream().allMatch(l -> l.first().uptimeExact() != null);
        if (logs.size() > 1 && (wall || uptime)) {
            Comparator<ParsedGcLog> order = Comparator.comparing(l -> l.first().valueExact(wall));
            if (wall && uptime) order = order.thenComparing(l -> l.first().uptimeExact());
            logs = logs.stream().sorted(order.thenComparing(l -> l.last().valueExact(wall))
                    .thenComparing(l -> l.input().fileHashSha256())).toList();
        }
        var warnings = new ArrayList<String>();
        for (int i = 0; i < logs.size(); i++) {
            var current = logs.get(i);
            warnings.addAll(current.warnings());
            if (i == 0 || !(wall || uptime)) continue;
            var previous = logs.get(i - 1);
            BigDecimal gap = current.first().valueExact(wall).subtract(previous.last().valueExact(wall));
            if (gap.signum() > 0) warnings.add("Timestamp gap between " + previous.input().sourceFileId()
                    + " and " + current.input().sourceFileId() + " (" + gap.doubleValue() + " ms, "
                    + (wall ? "wall clock" : "uptime") + "); missing events cannot be inferred.");
        }
        var events = logs.stream().flatMap(l -> l.events().stream()).toList();
        var result = new GcComparabilityChecker().check(logs, events, options.maxWindowMinutes());
        var comparison = result.comparison();
        var window = result.window();
        var refusals = result.refusals();
        for (var log : logs) {
            if (log.banner() != null) pin(log.banner());
            log.incomplete().stream().limit(3).forEach(this::pin);
        }
        int incomplete = logs.stream().mapToInt(l -> l.incomplete().size()).sum();
        boolean usable = comparison.collectorStatus().equals("G1_ONLY")
                && !comparison.status().equals("INCOMPARABLE") && incomplete == 0
                && logs.stream().allMatch(l -> l.input().detectedLogFormat().equals("UNIFIED_XLOG_GC"));
        // Only G1 crosses this gate. EnumMap provides deterministic order and exact event-type separation.
        var groups = new EnumMap<Type, List<Event>>(Type.class);
        var causes = new TreeMap<String, Integer>();
        if (usable) {
            for (Event event : events) {
                groups.computeIfAbsent(event.type(), ignored -> new ArrayList<>()).add(event);
                causes.merge(event.cause(), 1, Integer::sum);
                if (event.type() == Type.G1_FULL)
                    fact("JVM_REPORTED_FULL_GC", "HotSpot reported a Full GC", event.evidence());
                for (var marker : event.markers()) {
                    if (marker.excerpt().stripTrailing().toLowerCase(Locale.ROOT).endsWith("to-space exhausted"))
                        fact("JVM_REPORTED_TO_SPACE_EXHAUSTED", "HotSpot reported To-space exhausted", marker);
                    else fact("JVM_REPORTED_EVACUATION_FAILURE", "HotSpot reported Evacuation Failure", marker);
                }
            }
            if (window.ratio() != null) analyzeGrowth(groups, refusals);
            if (events.stream().anyMatch(e -> e.type().stw() && e.after() == null)
                    && refusals.stream().noneMatch(f -> f.code().equals("INSUFFICIENT_EVIDENCE"))) {
                refusals.add(new Refusal("INSUFFICIENT_EVIDENCE", "Missing heap sizes in a pause summary",
                        List.of("post_gc_heap_and_capacity"), List.of()));
            }
        }
        var series = groups.values().stream().map(group -> summarize(group, window)).toList();
        var top = causes.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(5).map(e -> new Cause(e.getKey(), e.getValue())).toList();
        var summary = new Summary(events.size() + incomplete, events.size(), incomplete, window.ms(),
                window.source(), window.status(), usable ? result.total() : 0, window.ratio(), series, top);
        return new GcReport(GcReport.SCHEMA_VERSION, GcReport.TOOL_VERSION, GcReport.SOURCE_TYPE,
                options.redact(), false, null, inputs, comparison,
                facts, signals, refusals, summary, evidence, warnings);
    }

    private void analyzeGrowth(Map<Type, List<Event>> groups, List<Refusal> refusals) {
        boolean eligible = false;
        for (Type type : List.of(Type.G1_FULL, Type.G1_YOUNG_MIXED, Type.G1_YOUNG_NORMAL)) {
            if (eligible && type == Type.G1_YOUNG_NORMAL) break;
            var group = groups.getOrDefault(type, List.of());
            if (trend.eligible(group) && group.get(0).after() > 0) {
                eligible = true;
                trend.detect(group, evidence).ifPresent(signals::add);
            }
        }
        if (!eligible && refusals.isEmpty()) refusals.add(new Refusal("INSUFFICIENT_EVIDENCE",
                "Growth requires four comparable heap samples with a positive baseline",
                List.of("post_gc_heap_and_capacity"), List.of()));
    }

    private void fact(String code, String message, EvidenceItem item) {
        facts.add(new Finding(code, message, Map.of("gc_id", item.gcId()), List.of(pin(item))));
    }

    private String pin(EvidenceItem item) {
        evidence.put(item.evidenceId(), item);
        return item.evidenceId();
    }

    private Series summarize(List<Event> group, GcComparabilityChecker.Window window) {
        int n = group.size();
        var first = group.get(0);
        var last = group.get(n - 1);
        var samples = n == 1 ? List.of(pin(first.evidence())) : List.of(pin(first.evidence()), pin(last.evidence()));
        boolean stw = first.type().stw();
        double[] times = group.stream().mapToDouble(Event::duration).sorted().toArray();
        BigDecimal totalExact = stw
                ? group.stream().map(Event::durationExact).reduce(BigDecimal.ZERO, BigDecimal::add)
                : null;
        Double total = totalExact == null ? null : totalExact.doubleValue();
        Double share = stw && window.ratio() != null && window.exactMs() != null && window.exactMs().signum() > 0
                ? totalExact.divide(window.exactMs(), MathContext.DECIMAL128).doubleValue()
                : null;
        return new Series("G1", first.type().name(), stw, n, stw ? times[0] : null,
                stw ? times[(n - 1) / 2] : null, stw ? times[(int) Math.ceil(n * 0.95) - 1] : null,
                stw ? times[n - 1] : null, total, first.after(), last.after(),
                group.stream().map(Event::after).filter(Objects::nonNull).max(Double::compare).orElse(null),
                group.stream().map(Event::capacity).filter(Objects::nonNull).max(Double::compare).orElse(null),
                window.ms(), share, samples);
    }
}
