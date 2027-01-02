package io.github.zero.jvmdiag.gc;

import io.github.zero.jvmdiag.model.GcReport.*;
import io.github.zero.jvmdiag.model.ParsedGcLog.*;
import java.math.BigDecimal;
import java.math.MathContext;
import java.util.*;

final class GcTrendAnalyzer {
    static final int MIN_GROWTH_SAMPLES = 4;
    static final double MIN_GROWTH_MB = 16, MIN_GROWTH_PCT = 20, MIN_MONOTONIC_RATIO = 0.75;
    static final String CODE = "SUSPECTED_SUSTAINED_GROWTH_REQUIRES_VERIFICATION";

    boolean eligible(List<Event> samples) {
        return samples.size() >= MIN_GROWTH_SAMPLES && samples.stream().allMatch(e ->
                e.after() != null && Double.isFinite(e.after()) && e.after() >= 0
                        && e.capacity() != null && Double.isFinite(e.capacity())
                        && e.capacity() > 0 && e.after() <= e.capacity());
    }

    Optional<Finding> detect(List<Event> samples, Map<String, EvidenceItem> evidence) {
        var type = samples.get(0).type();
        int n = samples.size();
        double first = samples.get(0).after(), last = samples.get(n - 1).after();
        // Compare the reported decimal endpoints before rounding the delta.
        var baseline = BigDecimal.valueOf(first);
        var delta = BigDecimal.valueOf(last).subtract(baseline);
        var scaled = delta.movePointRight(2);
        if (first <= 0 || delta.compareTo(BigDecimal.valueOf(MIN_GROWTH_MB)) < 0
                || scaled.compareTo(baseline.multiply(BigDecimal.valueOf(MIN_GROWTH_PCT))) < 0)
            return Optional.empty();
        double percent = scaled.divide(baseline, MathContext.DECIMAL128).doubleValue();
        if (!Double.isFinite(percent)) return Optional.empty();
        int rising = 0, nonDecreasing = 0;
        var pins = new TreeSet<Integer>();
        pins.add(0);
        pins.add(n - 1);
        for (int i = 1; i < n; i++) {
            double step = samples.get(i).after() - samples.get(i - 1).after();
            if (step > 0) rising++;
            if (step >= 0) nonDecreasing++;
            else {
                pins.add(i - 1);
                pins.add(i);
            }
        }
        double ratio = (double) nonDecreasing / (n - 1);
        if (ratio < MIN_MONOTONIC_RATIO || rising < 2) return Optional.empty();
        pins.add(n / 2);
        var ids = new ArrayList<String>();
        for (int i : pins) {
            var item = samples.get(i).evidence();
            evidence.put(item.evidenceId(), item);
            ids.add(item.evidenceId());
        }
        var details = new LinkedHashMap<String, Object>();
        details.put("collector", "G1");
        details.put("gc_event_type", type.name());
        details.put("sample_count", n);
        details.put("first_heap_after_mb", first);
        details.put("last_heap_after_mb", last);
        details.put("delta_mb", delta.doubleValue());
        details.put("delta_pct", percent);
        details.put("monotonic_step_ratio", ratio);
        details.put("baseline_series_limited", type == Type.G1_YOUNG_NORMAL);
        details.put("requires_verification", List.of("heap_histogram_or_hprof_dominator_tree",
                "traffic_and_cache_sizing_context"));
        details.put("leak_confirmed", false);
        String summary = "Suspected sustained post-GC occupancy growth. This does not confirm a memory leak. "
                + "Verify with a heap histogram, MAT retention analysis and workload data.";
        if (type == Type.G1_YOUNG_NORMAL) summary += " Young GC alone cannot isolate old-generation occupancy.";
        return Optional.of(new Finding(CODE, summary, details, ids));
    }
}
