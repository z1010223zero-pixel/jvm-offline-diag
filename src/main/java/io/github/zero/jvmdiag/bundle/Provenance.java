package io.github.zero.jvmdiag.bundle;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HexFormat;
import java.util.regex.Pattern;

import static io.github.zero.jvmdiag.jstack.ComparabilityChecker.DEFAULT_MAX_WINDOW_MINUTES;

/** Compare raw declarations privately, cryptographically bound to the exact analyzed bytes. */
final class Provenance {
    private static final Pattern HEADER = Pattern.compile(
            "^#\\s*(jvm_instance_id|capture_session|host|hostname|host_id|pid|timestamp|capture_timestamp)\\s*=\\s*(\\S+)\\s*$");
    private final Map<String, String> identities = new HashMap<>();
    private final Set<String> kinds = new HashSet<>();
    private LocalDateTime earliest, latest;
    private final Set<ZoneOffset> offsets = new HashSet<>();
    private final List<LocalDateTime> local = new ArrayList<>();
    private boolean conflict, missing;

    record Snapshot(String sha256, long byteSize, int lineCount, boolean limitExceeded,
                    List<Map.Entry<String, String>> identityHeaders, List<String> timestampHeaders,
                    String nativePid) {}

    static boolean header(String line) {
        return HEADER.matcher(line).matches();
    }

    /** Single bounded read capturing full SHA-256, exact byte/line counts, and leading provenance headers. */
    static Snapshot capture(Path path, String kind, long maxFileBytes, int maxLines) throws IOException {
        long statSize = Files.size(path);
        if (statSize > maxFileBytes) {
            return new Snapshot(null, statSize, 0, true, List.of(), List.of(), null);
        }
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        var idHeaders = new ArrayList<Map.Entry<String, String>>();
        var tsHeaders = new ArrayList<String>();
        long totalBytes = 0;
        int lineCount = 0;
        boolean inHeader = true;
        String nativePid = null;
        try (var raw = new DigestInputStream(Files.newInputStream(path), digest) {
            long count;
            boolean overflow;
            @Override public int read(byte[] b, int off, int len) throws IOException {
                int n = super.read(b, off, len);
                if (n > 0) {
                    count += n;
                    if (count > maxFileBytes) {
                        overflow = true;
                        return -1;
                    }
                }
                return n;
            }
            @Override public int read() throws IOException {
                int b = super.read();
                if (b >= 0) {
                    count++;
                    if (count > maxFileBytes) {
                        overflow = true;
                        return -1;
                    }
                }
                return b;
            }
        }; var reader = new BufferedReader(new InputStreamReader(raw, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                lineCount++;
                if (raw.overflow || lineCount > maxLines) {
                    return new Snapshot(null, raw.count, lineCount - 1, true, List.of(), List.of(), null);
                }
                if (inHeader) {
                    String trimmed = line.strip();
                    if (trimmed.isEmpty()) continue;
                    if (!trimmed.startsWith("#")) {
                        if (kind.equals("jstack") && !trimmed.startsWith("\"")) continue;
                        if (kind.equals("histo") && trimmed.matches("[1-9]\\d{0,9}:")) {
                            nativePid = trimmed.substring(0, trimmed.length() - 1);
                        }
                        inHeader = false;
                        continue;
                    }
                    var match = HEADER.matcher(trimmed);
                    if (!match.matches()) continue;
                    String key = match.group(1), value = match.group(2);
                    if (key.equals("timestamp") || key.equals("capture_timestamp")) {
                        tsHeaders.add(value);
                    } else {
                        if (key.equals("hostname") || key.equals("host_id")) key = "host";
                        idHeaders.add(Map.entry(key, value));
                    }
                }
            }
            if (raw.overflow) {
                return new Snapshot(null, raw.count, lineCount, true, List.of(), List.of(), null);
            }
            totalBytes = raw.count;
        }
        String sha256 = HexFormat.of().formatHex(digest.digest());
        return new Snapshot(sha256, totalBytes, lineCount, false, List.copyOf(idHeaders), List.copyOf(tsHeaders), nativePid);
    }

    void add(JsonNode report, List<Snapshot> snapshots) {
        add(report, snapshots, null);
    }

    void add(JsonNode report, List<Snapshot> snapshots, String observedPid) {
        String kind = report.path("source_type").asText();
        kinds.add(kind);
        conflict |= "INCOMPARABLE".equals(report.at("/comparability/status").asText());
        boolean reportHitLimit = false;
        boolean reportRefusedForCorrelation = false;
        for (var ref : report.path("refusals")) {
            String code = ref.path("code").asText();
            if ("INPUT_LIMIT_EXCEEDED".equals(code)) reportHitLimit = true;
            if (code.equals("INPUT_LIMIT_EXCEEDED") || code.equals("UNSUPPORTED_FORMAT")
                    || code.equals("UNSUPPORTED_COLLECTOR") || code.equals("INVALID_INPUT")) {
                reportRefusedForCorrelation = true;
            }
        }
        int index = 0;
        for (var input : report.path("inputs")) {
            if (index >= snapshots.size()) {
                conflict = true;
                break;
            }
            Snapshot snap = snapshots.get(index++);
            if (!input.path("file_hash_sha256").isTextual()) {
                if (snap.limitExceeded() && reportHitLimit) {
                    missing = true;
                } else {
                    conflict = true;
                }
                continue;
            }
            String analyzedHash = input.get("file_hash_sha256").asText();
            long analyzedBytes = input.path("byte_size").asLong(-1L);
            int analyzedLines = input.path("line_count").asInt(-1);
            if (snap.limitExceeded()
                    || snap.sha256() == null
                    || !snap.sha256().equals(analyzedHash)
                    || snap.byteSize() != analyzedBytes
                    || snap.lineCount() != analyzedLines) {
                conflict = true;
                continue;
            }
            if (reportRefusedForCorrelation
                    || (kind.equals("gc") && !"UNIFIED_XLOG_GC".equals(input.path("detected_log_format").asText()))) {
                missing = true;
                continue;
            }
            Set<String> present = new HashSet<>();
            for (var h : snap.identityHeaders()) {
                identity(h.getKey(), h.getValue(), present);
            }
            for (var ts : snap.timestampHeaders()) {
                clock(ts, present);
            }
            if (snap.nativePid() != null && observedPid != null && !snap.nativePid().equals(observedPid)) {
                conflict = true;
            }
            String nativeId = observedPid != null ? observedPid : snap.nativePid();
            if (nativeId != null) identity("pid", nativeId, present);
            if (input.hasNonNull("pid")) identity("pid", input.get("pid").asText(), present);
            for (String key : List.of("dump_timestamp", "first_timestamp", "last_timestamp"))
                if (input.hasNonNull(key)) clock(input.get(key).asText(), present);
            missing |= !present.containsAll(List.of("host", "jvm_instance_id", "time"));
        }
        if (index != snapshots.size()) {
            if (reportHitLimit) missing = true;
            else conflict = true;
        }
    }

    private void identity(String key, String value, Set<String> present) {
        String prior = identities.putIfAbsent(key, value);
        conflict |= prior != null && !prior.equals(value);
        present.add(key);
    }


    private void clock(String value, Set<String> present) {
        try {
            if (value.matches("[0-9]{12,}ms")) {
                value = Instant.ofEpochMilli(Long.parseLong(value.substring(0, value.length() - 2))).toString();
            } else if (value.endsWith("s")) return; // JVM uptime is not an epoch
            String iso = value.replace(' ', 'T').replaceFirst("([+-]\\d\\d)(\\d\\d)$", "$1:$2");
            var time = java.time.format.DateTimeFormatter.ISO_DATE_TIME.parseBest(
                    iso, OffsetDateTime::from, LocalDateTime::from);
            if (time instanceof OffsetDateTime t) {
                offsets.add(t.getOffset());
                include(t.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime());
            } else local.add((LocalDateTime) time);
            present.add("time");
        } catch (DateTimeException | NumberFormatException invalid) {
            missing = true;
        }
    }

    private void include(LocalDateTime time) {
        if (earliest == null || time.isBefore(earliest)) earliest = time;
        if (latest == null || time.isAfter(latest)) latest = time;
    }

    String status() {
        if (kinds.size() < 2) return "SINGLE_TYPE";
        // Never choose an offset based on command-line ordering.
        if (offsets.size() > 1 && !local.isEmpty()) conflict = true;
        ZoneOffset offset = offsets.size() == 1 ? offsets.iterator().next() : ZoneOffset.UTC;
        for (var time : local) include(time.minusSeconds(offset.getTotalSeconds()));
        if (conflict || earliest != null && Duration.between(earliest, latest)
                .compareTo(Duration.ofMinutes(DEFAULT_MAX_WINDOW_MINUTES)) > 0) return "INCOMPARABLE";
        return missing ? "UNVERIFIED" : "COMPARABLE";
    }
}
