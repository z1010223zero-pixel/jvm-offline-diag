package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.jstack.JstackAnalyzer;
import io.github.zero.jvmdiag.model.JstackReport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies DOT-005: default redaction (--redact) must scrub synthetic sensitive markers
 * across EVERY exported field of the final serialized JSON report.
 */
class RedactionCompletenessTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final JstackAnalyzer analyzer = new JstackAnalyzer(mapper);

    @Test
    void syntheticSensitiveMarkersDoNotLeakInAnyExportedReportField(@TempDir Path tmp) throws Exception {
        String markerIp = "10.240.12.99";
        String markerEmail = "ops-alert@internal-corp.example";
        String markerUnixPath = "/home/alice/secrets/prod.conf";
        String markerWinPath = "C:\\Users\\bob\\vault\\key.pem";
        String markerUrl = "https://db-prod-01.internal.corp:8443/api";
        String markerSecret = "super_secret_val_999";
        String markerJwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ0ZXN0In0.sig123456789";

        String dumpText = """
                2026-12-28 10:00:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1 host=10.240.12.99 url=https://db-prod-01.internal.corp:8443/api):

                "Reference Handler" #2 daemon prio=10 os_prio=0 tid=0x00007f0000001001 nid=0x101 waiting on condition
                   java.lang.Thread.State: RUNNABLE
                \tat java.lang.ref.Reference.waitForReferencePendingList(Native Method)

                "Finalizer" #3 daemon prio=8 os_prio=0 tid=0x00007f0000001002 nid=0x102 in Object.wait()
                   java.lang.Thread.State: WAITING (on object monitor)
                \tat java.lang.Object.wait(Native Method)

                "worker-10.240.12.99-ops-alert@internal-corp.example-1" #12 daemon prio=5 os_prio=0 tid=0x00007f0000002001 nid=0x201 waiting for monitor entry
                   java.lang.Thread.State: BLOCKED (on object monitor)
                \tat com.example.Billing.charge(Billing.java:42)
                \t- waiting to lock <0x0000000700000002> (a java.lang.Object)
                \t- locked <0x0000000700000001> (a java.lang.Object)
                \t// path=/home/alice/secrets/prod.conf token=super_secret_val_999

                "worker-C:\\Users\\bob\\vault\\key.pem-2" #13 daemon prio=5 os_prio=0 tid=0x00007f0000002002 nid=0x202 waiting for monitor entry
                   java.lang.Thread.State: BLOCKED (on object monitor)
                \tat com.example.Billing.refund(Billing.java:88)
                \t- waiting to lock <0x0000000700000001> (a java.lang.Object)
                \t- locked <0x0000000700000002> (a java.lang.Object)
                \t// jwt=eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ0ZXN0In0.sig123456789

                Found one Java-level deadlock:
                =============================
                "worker-10.240.12.99-ops-alert@internal-corp.example-1":
                  waiting to lock monitor 0x0000000700000002,
                  which is held by "worker-C:\\Users\\bob\\vault\\key.pem-2"
                "worker-C:\\Users\\bob\\vault\\key.pem-2":
                  waiting to lock monitor 0x0000000700000001,
                  which is held by "worker-10.240.12.99-ops-alert@internal-corp.example-1"

                Found 1 deadlock.
                """;

        Path dumpFile = tmp.resolve("synthetic_sensitive.txt");
        Files.writeString(dumpFile, dumpText, StandardCharsets.UTF_8);

        JstackReport report = analyzer.analyze(List.of(dumpFile), JstackAnalyzer.Options.defaults());
        assertTrue(report.redacted());
        assertFalse(report.confirmedFacts().isEmpty());

        String fullJson = mapper.writeValueAsString(report);
        for (String marker : List.of(
                markerIp, markerEmail, markerUnixPath, markerWinPath,
                markerUrl, markerSecret, markerJwt
        )) {
            assertFalse(fullJson.contains(marker),
                    "Unredacted synthetic marker leaked into final JSON: " + marker);
        }
    }
}
