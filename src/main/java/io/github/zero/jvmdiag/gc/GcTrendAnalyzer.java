package io.github.zero.jvmdiag.gc;

import io.github.zero.jvmdiag.model.GcReport.*;
import io.github.zero.jvmdiag.model.ParsedGcLog.*;
import java.math.BigDecimal;
import java.math.MathContext;
import java.util.*;

final class GcTrendAnalyzer {
    static final int MIN_GROWTH_SAMPLES = 4;
    static final double MIN_GROWTH_MB = 16, MIN_GROWTH_PCT = 20, MIN_MONOTONIC_RATIO = 0.75;
    static final BigDecimal BYTES_PER_MIB = BigDecimal.valueOf(1024L * 1024L);
    static final BigDecimal MIN_GROWTH_BYTES = BigDecimal.valueOf(16L * 1024L * 1024L);
    static final BigDecimal MIN_GROWTH_PCT_DEC = BigDecimal.valueOf(20);
    static final String CODE = "SUSPECTED_SUSTAINED_GROWTH_REQUIRES_VERIFICATION";

    boolean eligible(List<Event> samples) {
        return samples.size() >= MIN_GROWTH_SAMPLES && samples.stream().allMatch(e ->
                e.after() != null && Double.isFinite(e.after()) && e.after() >= 0
                        && e.capacity() != null && Double.isFinite(e.capacity()) && e.capacity() > 0
                        && e.afterBytesExact() != null && e.afterBytesExact().signum() >= 0
                        && e.capacityBytesExact() != null && e.capacityBytesExact().signum() > 0
                        && e.afterBytesExact().compareTo(e.capacityBytesExact()) <= 0);
    }

    Optional<Finding> detect(List<Event> samples, Map<String, EvidenceItem> evidence) {
        var type = samples.get(0).type();
        int n = samples.size();
        double first = samples.get(0).after(), last = samples.get(n - 1).after();
        // Compare exact raw-unit byte endpoints so B/K/M/G/T/P conversions never drift at thresholds.
        BigDecimal firstBytes = samples.get(0).afterBytesExact();
        BigDecimal lastBytes = samples.get(n - 1).afterBytesExact();
        BigDecimal deltaBytes = lastBytes.subtract(firstBytes);
        BigDecimal scaled = deltaBytes.movePointRight(2);
        if (firstBytes.signum() <= 0
                || deltaBytes.compareTo(MIN_GROWTH_BYTES) < 0
                || scaled.compareTo(firstBytes.multiply(MIN_GROWTH_PCT_DEC)) < 0)
            return Optional.empty();
        double deltaMb = deltaBytes.divide(BYTES_PER_MIB, MathContext.DECIMAL128).doubleValue();
        double percent = scaled.divide(firstBytes, MathContext.DECIMAL128).doubleValue();
        if (!Double.isFinite(deltaMb) || !Double.isFinite(percent)) return Optional.empty();
        int rising = 0, nonDecreasing = 0;
        var pins = new TreeSet<Integer>();
        pins.add(0);
        pins.add(n - 1);
        for (int i = 1; i < n; i++) {
            int cmp = samples.get(i).afterBytesExact().compareTo(samples.get(i - 1).afterBytesExact());
            if (cmp > 0) rising++;
            if (cmp >= 0) nonDecreasing++;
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
        details.put("delta_mb", deltaMb);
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
