package io.github.zero.jvmdiag.profile;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import static io.github.zero.jvmdiag.profile.ProfileReport.*;

public final class ProfileAnalyzer {
    static final Refusal RETENTION = new Refusal("RETENTION_UNSUPPORTED",
            "No GC roots, dominator tree or confirmed leak from shallow sizes. Use Eclipse MAT or Jifa for .hprof retention analysis.");
    private static final Refusal LIMIT = new Refusal("INPUT_LIMIT_EXCEEDED", "Check --max-file-bytes and --max-lines");
    private final ObjectMapper mapper;

    public ProfileAnalyzer(ObjectMapper mapper) { this.mapper = mapper; }

    public ProfileReport analyze(Path path, String event, String unit, int top, boolean redact,
                                 int cap, long maxBytes, int maxLines) throws IOException, NoSuchAlgorithmException {
        return analyze(path, event, unit, top, redact, cap, maxBytes, maxLines, 0, line -> false);
    }

    public record AnalyzedProfile(ProfileReport report, String observedPid) {}

    public ProfileReport analyze(Path path, String event, String unit, int top, boolean redact,
                                 int cap, long maxBytes, int maxLines, int index,
                                 java.util.function.Predicate<String> header) throws IOException, NoSuchAlgorithmException {
        return analyzeWithMetadata(path, event, unit, top, redact, cap, maxBytes, maxLines, index, header).report();
    }

    public AnalyzedProfile analyzeWithMetadata(Path path, String event, String unit, int top, boolean redact,
                                               int cap, long maxBytes, int maxLines, int index,
                                               java.util.function.Predicate<String> header) throws IOException, NoSuchAlgorithmException {
        boolean leading = true;
        boolean flame = event != null;
        String source = (flame ? "f" : "h") + index;
        var evidence = new EvidenceIndex(source);
        var refusals = new ArrayList<Refusal>();
        if (!flame) refusals.add(RETENTION);
        long size = Files.size(path);
        int lines = 0;
        String hash = null;
        Summary summary = null;
        String observedPid = null;
        if (size > maxBytes) {
            refusals.add(LIMIT);
        } else {
            var digest = MessageDigest.getInstance("SHA-256");
            var stacks = new FoldedStacks();
            var histogram = new Histogram();
            try (var stream = new DigestInputStream(Files.newInputStream(path), digest);
                 var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8.newDecoder()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (lines == maxLines) {
                        refusals.add(LIMIT);
                        break;
                    }
                    lines++;
                    if (line.indexOf('\0') >= 0) throw new IllegalArgumentException();
                    if (line.isBlank()) continue;
                    if (leading && header.test(line.strip())) continue;
                    leading = false;
                    if (flame) stacks.accept(line.strip(), lines);
                    else histogram.accept(line.strip(), lines, top, redact, evidence);
                }
                if (line == null) {
                    hash = HexFormat.of().formatHex(digest.digest());
                    summary = flame ? stacks.summarize(event, unit, top, redact, evidence)
                            : histogram.summarize(evidence);
                    if (!flame) observedPid = histogram.nativePid();
                    if (summary instanceof Histo h && !h.totals_reconciled()) {
                        refusals.add(new Refusal("TOTAL_MISMATCH", "Row sums differ from Total. Verify capture completeness."));
                    }
                }
            } catch (IllegalArgumentException | ArithmeticException | java.nio.charset.CharacterCodingException ex) {
                refusals.add(new Refusal("INVALID_INPUT", "Malformed or incomplete input at or near line " + lines));
            }
        }
        var input = new Input(source, hash, lines, size);
        var report = new ProfileReport(flame ? "flame" : "histo", redact, false, List.of(input),
                refusals, summary, evidence.retain(summary), null, flame ? null : false);
        var result = fit(report, evidence, cap);
        ProfileSemanticValidator.validate(result, cap, length(result));
        return new AnalyzedProfile(result, summary != null ? observedPid : null);
    }

    private int length(ProfileReport report) throws IOException {
        return mapper.writeValueAsString(report).getBytes(StandardCharsets.UTF_8).length;
    }

    // Keep the longest fitting prefix, rebuilding the evidence closure at each step.
    private ProfileReport fit(ProfileReport report, EvidenceIndex evidence, int cap) throws IOException {
        var summary = report.summary();
        int size = summary == null ? 0 : summary.size();
        if (size <= cap / 32 && length(report) <= cap) return report;
        int low = 1, high = Math.min(size - 1, cap / 32);
        ProfileReport best = null;
        while (low <= high) {
            int n = (low + high) >>> 1;
            var candidate = measure(report, evidence, summary.prefix(n), cap);
            if (candidate == null) high = n - 1;
            else {
                best = candidate;
                low = n + 1;
            }
        }
        if (best != null) return best;
        var compact = measure(report, evidence, null, cap);
        if (compact == null) throw new BudgetTooSmallException();
        return compact;
    }

    private ProfileReport measure(ProfileReport r, EvidenceIndex index, Summary summary, int cap) throws IOException {
        boolean compact = summary == null;
        var reasons = new ArrayList<>(r.refusals());
        if (compact) reasons.add(new Refusal("BUDGET_EXCEEDED", "Increase --max-bytes"));
        var kept = index.retain(summary);
        int actual = 0;
        for (int i = 0; i < 8; i++) {
            var truncation = new Truncation(cap, actual, List.of(compact ? "analysis" : "ranking_tail"));
            var candidate = new ProfileReport(r.source_type(), r.redacted(), compact, r.inputs(), reasons,
                    summary, kept, truncation, r.confirmed_leak());
            int measured = length(candidate);
            if (measured > cap) return null;
            if (actual == measured) return candidate;
            actual = measured;
        }
        throw new IllegalStateException("Profile byte count did not converge");
    }

    public static final class BudgetTooSmallException extends IllegalArgumentException {
        BudgetTooSmallException() { super("--max-bytes cannot hold the minimal profile refusal"); }
    }
}
