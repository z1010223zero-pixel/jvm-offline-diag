package io.github.zero.jvmdiag.bundle;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

import static io.github.zero.jvmdiag.jstack.ComparabilityChecker.DEFAULT_MAX_WINDOW_MINUTES;

/** Compare raw declarations privately. Only the decision leaves this gate. */
final class Provenance {
    private static final Pattern HEADER = Pattern.compile(
            "^#\\s*(jvm_instance_id|capture_session|host|hostname|host_id|pid|timestamp|capture_timestamp)\\s*=\\s*(\\S+)\\s*$");
    private final Map<String, String> identities = new HashMap<>();
    private final Set<String> kinds = new HashSet<>();
    private LocalDateTime earliest, latest;
    private final Set<ZoneOffset> offsets = new HashSet<>();
    private final List<LocalDateTime> local = new ArrayList<>();
    private boolean conflict, missing;

    static boolean header(String line) {
        return HEADER.matcher(line).matches();
    }

    void add(JsonNode report, List<Path> files) throws IOException {
        String kind = report.path("source_type").asText();
        kinds.add(kind);
        conflict |= "INCOMPARABLE".equals(report.at("/comparability/status").asText());
        int index = 0;
        for (var input : report.path("inputs")) {
            Path path = files.get(index++);
            // A strict header re-read can turn a corrupt GC child's refusal into a
            // bundle I/O error depending on where the decoder encounters bad bytes.
            if (!input.path("file_hash_sha256").isTextual()
                    || kind.equals("gc") && input.path("detected_log_format").asText().equals("UNKNOWN")) {
                missing = true;
                continue;
            }
            Set<String> present = new HashSet<>();
            try (var reader = Files.newBufferedReader(path)) {
                for (int i = 0; i < input.path("line_count").asInt(); i++) {
                    String line = reader.readLine();
                    if (line == null) break;
                    line = line.strip();
                    if (line.isEmpty()) continue;
                    if (!line.startsWith("#")) {
                        if (kind.equals("jstack") && !line.startsWith("\"")) continue;
                        break;
                    }
                    var match = HEADER.matcher(line);
                    if (!match.matches()) continue;
                    String key = match.group(1), value = match.group(2);
                    if (key.equals("timestamp") || key.equals("capture_timestamp")) {
                        clock(value, present);
                    } else {
                        if (key.equals("hostname") || key.equals("host_id")) key = "host";
                        identity(key, value, present);
                    }
                }
            }
            if (input.hasNonNull("pid")) identity("pid", input.get("pid").asText(), present);
            for (String key : List.of("dump_timestamp", "first_timestamp", "last_timestamp"))
                if (input.hasNonNull(key)) clock(input.get(key).asText(), present);
            missing |= !present.containsAll(List.of("host", "jvm_instance_id", "time"));
        }
        missing |= index != files.size();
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
