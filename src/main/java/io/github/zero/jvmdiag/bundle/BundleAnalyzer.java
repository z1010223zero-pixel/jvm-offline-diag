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
    private final ObjectMapper mapper;

    public BundleAnalyzer(ObjectMapper mapper) { this.mapper = mapper; }

    public ObjectNode analyze(Map<String, List<Path>> groups, String event, String unit,
                              boolean redact, int cap, long fileLimit, int lines)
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
        for (var entry : groups.entrySet()) {
            var files = entry.getValue();
            switch (entry.getKey()) {
                case "jstack" -> add(reports, gate, files, new JstackAnalyzer(mapper).analyze(files,
                        new JstackAnalyzer.Options(redact, inner, window, fileLimit, lines)));
                case "gc" -> add(reports, gate, files, new GcAnalyzer(mapper).analyze(files,
                        new GcAnalyzer.Options(redact, inner, window, fileLimit, lines)));
                case "flame", "histo" -> {
                    boolean flame = entry.getKey().equals("flame");
                    for (int i = 0; i < files.size(); i++) {
                        Path path = files.get(i);
                        add(reports, gate, List.of(path), new ProfileAnalyzer(mapper).analyze(path,
                                flame ? event : null, flame ? unit : null, 10, redact, inner,
                                fileLimit, lines, i, Provenance::header));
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

    private void add(ArrayNode reports, Provenance gate, List<Path> files, Object report) throws IOException {
        JsonNode tree = mapper.valueToTree(report);
        gate.add(tree, files);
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
                String name = frame.get("frame").asText().replace('/', '.');
                int method = name.lastIndexOf('.');
                if (method < 1) continue;
                String row = classes.get(name.substring(0, method));
                if (row != null) {
                    ids.put("flame", frame.get("evidence_id").asText());
                    ids.put("histo", row);
                    return true;
                }
            }
        }
        return false;
    }

    // Prefer an observed event or ranked row over a header or histogram Total.
    static String observation(JsonNode report) {
        for (var reason : report.path("refusals")) {
            switch (reason.path("code").asText()) {
                case "RETENTION_UNSUPPORTED", "INSUFFICIENT_EVIDENCE" -> {}
                default -> { return null; }
            }
        }
        for (String pointer : List.of("/summary/top_self/0/evidence_id", "/summary/top_classes/0/evidence_id",
                "/confirmed_facts/0/evidence_ids/0", "/signals/0/evidence_ids/0")) {
            if (report.at(pointer).isTextual()) return report.at(pointer).asText();
        }
        var keys = report.path("evidence").fieldNames();
        return keys.hasNext() ? keys.next() : null;
    }
}
