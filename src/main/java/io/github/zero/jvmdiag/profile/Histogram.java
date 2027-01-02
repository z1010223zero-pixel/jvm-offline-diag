package io.github.zero.jvmdiag.profile;

import io.github.zero.jvmdiag.redact.Redactor;
import java.util.*;
import java.util.regex.Pattern;
import static io.github.zero.jvmdiag.profile.ProfileReport.*;

final class Histogram {
    private static final Pattern HEADER = Pattern.compile("num\\s+#instances\\s+#bytes\\s+class name(?:\\s+\\(module\\))?");
    private static final Pattern ROW = Pattern.compile("(\\d+):\\s+(\\d+)\\s+(\\d+)\\s+(\\S+)(?:\\s+\\([^)]*\\))?");
    private static final Pattern TOTAL = Pattern.compile("Total\\s+(\\d+)\\s+(\\d+)");
    private static final Pattern ARRAY = Pattern.compile("\\[{1,255}(?:[BCDFIJSZ]|L[^\\[;./]++(?:[./][^\\[;./]++)*+;)");
    private static final Pattern BRACKETED_ENDPOINT = Pattern.compile("\\[[0-9a-fA-F.]*:[0-9a-fA-F.:]+\\](?::\\d+)?");
    private final List<Row> rows = new ArrayList<>();
    private long instances, bytes, previousBytes = Long.MAX_VALUE;
    private int totalLine, rowCount;
    private boolean matched, header, pidSeen;
    private String nativePid;

    void accept(String line, int number, int top, boolean redact, EvidenceIndex evidence) {
        if (totalLine != 0) throw new IllegalArgumentException();
        if (!header) {
            // jcmd GC.class_histogram prints the target PID before the table.
            if (!pidSeen && line.matches("[1-9]\\d{0,9}:")) {
                pidSeen = true;
                nativePid = line.substring(0, line.length() - 1);
                return;
            }
            if (!HEADER.matcher(line).matches()) throw new IllegalArgumentException();
            header = true;
            return;
        }
        if (rows.isEmpty() && line.matches("-+")) return;
        var total = TOTAL.matcher(line);
        if (total.matches()) {
            totalLine = number;
            long expectedInstances = Long.parseLong(total.group(1));
            long expectedBytes = Long.parseLong(total.group(2));
            matched = expectedInstances == instances && expectedBytes == bytes;
            return;
        }
        var row = ROW.matcher(line);
        if (!row.matches()) throw new IllegalArgumentException();
        String className = row.group(4);
        // Check descriptors even beyond the retained ranking. Hidden class names can contain '/'.
        // Bracketed network endpoints are opaque input for the redactor, not JVM descriptors.
        if (className.startsWith("[") && !ARRAY.matcher(className).matches()
                && !BRACKETED_ENDPOINT.matcher(className).matches()) {
            throw new IllegalArgumentException();
        }
        int rank = Integer.parseInt(row.group(1));
        rowCount++;
        if (rank != rowCount) throw new IllegalArgumentException();
        long count = Long.parseLong(row.group(2));
        long size = Long.parseLong(row.group(3));
        if (size > previousBytes) throw new IllegalArgumentException();
        previousBytes = size;
        instances = Math.addExact(instances, count);
        bytes = Math.addExact(bytes, size);
        if (rank <= top) rows.add(new Row(rank, count, size, Redactor.redact(className, redact),
                evidence.range(number, number)));
    }

    String nativePid() {
        return nativePid;
    }

    Histo summarize(EvidenceIndex evidence) {
        if (rows.isEmpty() || totalLine == 0) throw new IllegalArgumentException();
        return new Histo(instances, bytes, matched, evidence.range(totalLine, totalLine), rows);
    }
}
