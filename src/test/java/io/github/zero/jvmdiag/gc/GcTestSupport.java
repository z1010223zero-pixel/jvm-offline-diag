package io.github.zero.jvmdiag.gc;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.model.GcReport;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

abstract class GcTestSupport {
    static final String HEADER = "[0.001s][info][gc] Using G1\n";
    static final String MIXED = "Young (Mixed)";
    final ObjectMapper mapper = new ObjectMapper();
    @TempDir Path dir;

    Path log(String text) throws IOException {
        return Files.writeString(Files.createTempFile(dir, "synthetic", ".log"), text);
    }

    static String pause(int id, String kind, int after) {
        return "[" + id + "s][info][gc] GC(" + id + ") Pause " + kind
                + " 100M->" + after + "M(128M) 2.5ms\n";
    }

    static String samples(String kind, int... values) {
        StringBuilder text = new StringBuilder(HEADER);
        for (int i = 0; i < values.length; i++) text.append(pause(i + 1, kind, values[i]));
        return text.toString();
    }

    GcReport analyze(String... texts) throws IOException {
        var files = new ArrayList<Path>();
        for (String text : texts) files.add(log(text));
        return new GcAnalyzer(mapper).analyze(files, GcAnalyzer.Options.defaults());
    }

    void refused(GcReport r, String code) {
        assertTrue(r.refusals().stream().anyMatch(f -> f.code().equals(code)), r.refusals().toString());
        assertTrue(r.signals().isEmpty());
    }
}
