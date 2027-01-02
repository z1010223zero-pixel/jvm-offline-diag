package io.github.zero.jvmdiag.bundle;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import io.github.zero.jvmdiag.gc.GcAnalyzer;
import io.github.zero.jvmdiag.jstack.*;
import io.github.zero.jvmdiag.profile.ProfileAnalyzer;
import java.io.IOException;
import java.nio.file.Path;
import java.security.NoSuchAlgorithmException;
import java.util.*;

public final class BundleAnalyzer {
    private static final String IDENTIFIER = "\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*+";
    private static final java.util.regex.Pattern CLASS_NAME =
            java.util.regex.Pattern.compile(IDENTIFIER + "(?:\\." + IDENTIFIER + ")*+");
    // Supported Java leaf method names: standard identifier or <init>/<clinit> (optional _[j]/_[i] stripped first).
    private static final java.util.regex.Pattern JAVA_LEAF_METHOD =
            java.util.regex.Pattern.compile("<init>|<clinit>|" + IDENTIFIER);
    private final ObjectMapper mapper;

    public BundleAnalyzer(ObjectMapper mapper) { this.mapper = mapper; }

    public ObjectNode analyze(Map<String, List<Path>> groups, String event, String unit,
                              boolean redact, int cap, long fileLimit, int lines)
            throws IOException, NoSuchAlgorithmException {
        return analyze(groups, event, unit, redact, cap, fileLimit, lines, null);
    }

    /** Package-private overload allowing deterministic tests between provenance capture and sub-analysis. */
    ObjectNode analyze(Map<String, List<Path>> groups, String event, String unit,
                       boolean redact, int cap, long fileLimit, int lines, Runnable betweenPhases)
            throws IOException, NoSuchAlgorithmException {
        var root = mapper.createObjectNode().put("schema_version", "1.0.0").put("tool_version", "0.2.0")
                .put("source_type", "bundle").put("redacted", redact).put("leak_confirmed", false)
                .put("budget_exceeded", false);
        root.putArray("confirmed_facts");
        var signals = root.putArray("signals");
        var refusals = root.putArray("refusals");
        var reports = root.putArray("reports");
        var gate = new Provenance();
        int window = ComparabilityChecker.DEFAULT_MAX_WINDOW_MINUTES;
        // Even tiny outer budgets need the original comparability decisions.
        int inner = Math.max(cap, BudgetPruner.DEFAULT_MAX_BYTES);

        // Capture provenance snapshots in a single bounded pass per file before sub-analysis.
        var snapshotsByKind = new LinkedHashMap<String, List<Provenance.Snapshot>>();
        for (var entry : groups.entrySet()) {
            String kind = entry.getKey();
            if (!Set.of("jstack", "gc", "flame", "histo").contains(kind)) {
                throw new IllegalArgumentException("Unknown artifact");
            }
            var snaps = new ArrayList<Provenance.Snapshot>();
            for (Path path : entry.getValue()) {
                snaps.add(Provenance.capture(path, kind, fileLimit, lines));
            }
            snapshotsByKind.put(kind, snaps);
        }

        if (betweenPhases != null) {
            betweenPhases.run();
        }

        for (var entry : groups.entrySet()) {
            String kind = entry.getKey();
            var files = entry.getValue();
            var snaps = snapshotsByKind.get(kind);
            switch (kind) {
                case "jstack" -> add(reports, gate, snaps, new JstackAnalyzer(mapper).analyze(files,
                        new JstackAnalyzer.Options(redact, inner, window, fileLimit, lines)));
                case "gc" -> add(reports, gate, snaps, new GcAnalyzer(mapper).analyze(files,
                        new GcAnalyzer.Options(redact, inner, window, fileLimit, lines)));
                case "flame", "histo" -> {
                    boolean flame = kind.equals("flame");
                    for (int i = 0; i < files.size(); i++) {
                        Path path = files.get(i);
                        var analyzed = new ProfileAnalyzer(mapper).analyzeWithMetadata(path,
                                flame ? event : null, flame ? unit : null, 10, redact, inner,
                                fileLimit, lines, i, Provenance::header);
                        add(reports, gate, List.of(snaps.get(i)), analyzed.report(), analyzed.observedPid());
                    }
                }
                default -> throw new IllegalArgumentException("Unknown artifact");
            }
        }
        String status = gate.status();
        root.putObject("comparability").put("status", status);
        if (status.equals("INCOMPARABLE")) {
            refusal(refusals, "CROSS_ARTIFACT_INCOMPARABLE");
        } else if (!status.equals("SINGLE_TYPE")) {
            var ids = new LinkedHashMap<String, String>();
            for (var report : reports) {
                String id = observation(report);
                if (id != null) ids.putIfAbsent(report.get("source_type").asText(), id);
            }
            if (ids.size() >= 2) {
                var signal = signals.addObject().put("code", status.equals("COMPARABLE")
                        ? "CO_OBSERVED_ARTIFACTS" : "UNVERIFIED_CORRELATION");
                signal.put("basis", matchClass(reports, ids) ? "SHARED_PROFILE_CLASS" : "ARTIFACT_SET");
                var links = signal.putArray("evidence_ids");
                ids.values().forEach(links::add);
            } else refusal(refusals, "INSUFFICIENT_EVIDENCE");
        }
        root.putNull("truncation_summary");
        BundleBudgetPruner.fit(mapper, root, cap);
        BundleSemanticValidator.validate(mapper, root, cap);
        return root;
    }

    private void add(ArrayNode reports, Provenance gate, List<Provenance.Snapshot> snaps, Object report) {
        add(reports, gate, snaps, report, null);
    }

    private void add(ArrayNode reports, Provenance gate, List<Provenance.Snapshot> snaps, Object report, String observedPid) {
        JsonNode tree = mapper.valueToTree(report);
        gate.add(tree, snaps, observedPid);
        reports.add(tree);
    }

    static void refusal(ArrayNode refusals, String code) {
        refusals.addObject().put("code", code).putArray("evidence_ids");
    }

    // A Java leaf and a shallow histogram can share a class name. This does
    // not identify an allocation site, object instance, class loader or cause.
    static boolean matchClass(JsonNode reports, Map<String, String> ids) {
        var classes = new HashMap<String, String>();
        for (var report : reports) {
            if (observation(report) == null) continue;
            for (var row : report.at("/summary/top_classes")) {
                String name = row.get("class_name").asText();
                if (CLASS_NAME.matcher(name).matches())
                    classes.putIfAbsent(name, row.get("evidence_id").asText());
            }
        }
        for (var report : reports) {
            if (observation(report) == null) continue;
            for (var frame : report.at("/summary/top_self")) {
                String raw = frame.get("frame").asText();
                int method = raw.lastIndexOf('.');
                if (method < 1 || method == raw.length() - 1) continue;
                String className = raw.substring(0, method).replace('/', '.');
                String methodName = raw.substring(method + 1);
                if (methodName.endsWith("_[j]") || methodName.endsWith("_[i]")) {
                    methodName = methodName.substring(0, methodName.length() - 4);
                }
                if (!JAVA_LEAF_METHOD.matcher(methodName).matches()) continue;
                String row = classes.get(className);
                if (row != null) {
                    ids.put("flame", frame.get("evidence_id").asText());
                    ids.put("histo", row);
                    return true;
                }
            }
        }
        return false;
    }

    // Select an actual observed event or ranked row per artifact type; never link metadata/banners alone.
    static String observation(JsonNode report) {
        for (var reason : report.path("refusals")) {
            switch (reason.path("code").asText()) {
                case "RETENTION_UNSUPPORTED", "INSUFFICIENT_EVIDENCE" -> {}
                default -> { return null; }
            }
        }
        String kind = report.path("source_type").asText();
        return switch (kind) {
            case "flame" -> firstTextual(report, "/summary/top_self/0/evidence_id", "/summary/top_inclusive/0/evidence_id");
            case "histo" -> firstTextual(report, "/summary/top_classes/0/evidence_id");
            case "gc" -> {
                if (report.at("/summary/complete_events").asInt(0) <= 0) yield null;
                String primary = firstTextual(report,
                        "/confirmed_facts/0/evidence_ids/0",
                        "/signals/0/evidence_ids/0",
                        "/summary/series/0/sample_evidence_ids/0");
                if (primary != null && isGcEventEvidence(report, primary)) yield primary;
                var fields = report.path("evidence").fields();
                while (fields.hasNext()) {
                    var entry = fields.next();
                    if (isGcEventEvidence(report, entry.getKey())) yield entry.getKey();
                }
                yield null;
            }
            case "jstack" -> {
                int totalThreads = 0;
                var counts = report.at("/summary/total_threads_per_dump");
                if (counts.isObject()) {
                    var it = counts.elements();
                    while (it.hasNext()) totalThreads += it.next().asInt(0);
                }
                if (totalThreads <= 0) yield null;
                String primary = firstTextual(report,
                        "/confirmed_facts/0/evidence_ids/0",
                        "/signals/0/evidence_ids/0",
                        "/summary/lock_contention_top/0/evidence_id",
                        "/summary/thread_groups_top/0/evidence_id");
                if (primary != null) yield primary;
                var keys = report.path("evidence").fieldNames();
                yield keys.hasNext() ? keys.next() : null;
            }
            default -> null;
        };
    }

    static boolean isGcEventEvidence(JsonNode report, String evidenceId) {
        JsonNode ev = report.path("evidence").path(evidenceId);
        return ev.isObject() && ev.path("gc_event_type").isTextual()
                && !ev.path("gc_event_type").asText().isBlank();
    }

    private static String firstTextual(JsonNode report, String... pointers) {
        for (String pointer : pointers) {
            JsonNode node = report.at(pointer);
            if (node.isTextual() && !node.asText().isBlank()) return node.asText();
        }
        return null;
    }
}
