package io.github.zero.jvmdiag;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zero.jvmdiag.jstack.JstackAnalyzer;
import io.github.zero.jvmdiag.model.JstackReport;
import io.github.zero.jvmdiag.validate.SemanticValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies DOT-005 / Issue #1: default redaction (--redact) must scrub synthetic sensitive markers
 * across composite auth headers, quoted/compound secret key-values, truncated PEM blocks, and EVERY
 * exported field of the final serialized JSON report (normal and budget-pruned), while preserving
 * normal Java frames, line numbers, lock IDs, and evidence reference closure.
 */
class RedactionCompletenessTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final JstackAnalyzer analyzer = new JstackAnalyzer(mapper);
    private final SemanticValidator validator = new SemanticValidator(mapper);

    @Test
    void syntheticSensitiveMarkersDoNotLeakInAnyExportedReportField(@TempDir Path tmp) throws Exception {
        String markerIp = "10.240.12.99";
        String markerIpv6 = "2001:db8::dead:beef";
        String markerEmail = "ops-alert@internal-corp.example";
        String markerUnixPath = "/home/alice/secrets/prod.conf";
        String markerWinPath = "C:\\Users\\bob\\vault\\key.pem";
        String markerUrl = "https://db-prod-01.internal.corp:8443/api";
        String markerJdbc = "jdbc:postgresql://svc:SynthPass99@pg.internal:5432/ledger";
        String markerSecret = "super_secret_val_999";
        String markerBasic = "dXNlcjpzeW50aF9iYXNpY19wYXNz";
        String markerApiKey = "ak_synth_9876543210xyz";
        String markerCookie1 = "synth_cookie_sess_99";
        String markerCookie2 = "synth_csrf_val_77";
        String markerSetCookie = "synth_set_cookie_88";
        String markerDigestNonce = "synth_nonce_55";
        String markerDigestResp = "synth_digest_resp_66";
        String markerAwsSig = "synth_aws_sig_44";
        String markerOauthSig = "synth_oauth_sig_33";
        String markerQuotedPwd = "synth_quoted_pwd_22";
        String markerSpringPwd = "synth_spring_pwd_11";
        String markerPemBody = "MIIEvgIBADANBgkqhkiG9w0BAQEFAASCBKgwggSk";
        String markerJwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ0ZXN0In0.sig123456789";
        String markerGhToken = "ghp_SynthToken0123456789abcdef";

        String dumpText = """
                # jvm_instance_id=sess-host-10.240.12.99
                2026-12-28 10:00:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1 host=10.240.12.99 ipv6=2001:db8::dead:beef url=https://db-prod-01.internal.corp:8443/api):

                "Reference Handler" #2 daemon prio=10 os_prio=0 tid=0x00007f0000001001 nid=0x101 waiting on condition
                   java.lang.Thread.State: RUNNABLE
                \tat java.lang.ref.Reference.waitForReferencePendingList(Native Method)

                "Finalizer" #3 daemon prio=8 os_prio=0 tid=0x00007f0000001002 nid=0x102 in Object.wait()
                   java.lang.Thread.State: WAITING (on object monitor)
                \tat java.lang.Object.wait(Native Method)

                "Signal Dispatcher" #4 daemon prio=9 os_prio=0 tid=0x00007f0000001003 nid=0x103 waiting on condition
                   java.lang.Thread.State: RUNNABLE

                "worker-10.240.12.99-ops-alert@internal-corp.example-Basic dXNlcjpzeW50aF9iYXNpY19wYXNz-1" #12 daemon prio=5 os_prio=0 tid=0x00007f0000002001 nid=0x201 waiting for monitor entry
                   java.lang.Thread.State: BLOCKED (on object monitor)
                \tat com.example.Billing.charge(Billing.java:42)
                \t- waiting to lock <0x0000000700000002> (a java.lang.Object)
                \t- locked <0x0000000700000001> (a java.lang.Object)
                \t// path=/home/alice/secrets/prod.conf token=super_secret_val_999 X-Api-Key: ak_synth_9876543210xyz
                \t// Cookie: theme=dark; session_id=synth_cookie_sess_99; csrf_token=synth_csrf_val_77
                \t// Set-Cookie: sid=synth_set_cookie_88; Path=/; HttpOnly
                \t// Authorization: Digest username="ops", realm="prod", nonce="synth_nonce_55", response="synth_digest_resp_66"

                "worker-C:\\Users\\bob\\vault\\key.pem-password=\\"synth_quoted_pwd_22\\"-2" #13 daemon prio=5 os_prio=0 tid=0x00007f0000002002 nid=0x202 waiting for monitor entry
                   java.lang.Thread.State: BLOCKED (on object monitor)
                \tat com.example.Billing.refund(Billing.java:88)
                \t- waiting to lock <0x0000000700000001> (a java.lang.Object)
                \t- locked <0x0000000700000002> (a java.lang.Object)
                \t// jwt=eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ0ZXN0In0.sig123456789 db=jdbc:postgresql://svc:SynthPass99@pg.internal:5432/ledger gh=ghp_SynthToken0123456789abcdef
                \t// Authorization: AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20261228/us-east-1/s3/aws4_request, SignedHeaders=host, Signature=synth_aws_sig_44
                \t// Authorization: OAuth oauth_consumer_key="ck", oauth_signature="synth_oauth_sig_33"
                \t// spring.datasource.password=synth_spring_pwd_11 -----BEGIN PRIVATE KEY----- MIIEvgIBADANBgkqhkiG9w0BAQEFAASCBKgwggSk

                Found one Java-level deadlock:
                =============================
                "worker-10.240.12.99-ops-alert@internal-corp.example-Basic dXNlcjpzeW50aF9iYXNpY19wYXNz-1":
                  waiting to lock monitor 0x00007f0011110001 (object 0x0000000700000002, a java.lang.Object),
                  which is held by "worker-C:\\Users\\bob\\vault\\key.pem-password=\\"synth_quoted_pwd_22\\"-2"
                "worker-C:\\Users\\bob\\vault\\key.pem-password=\\"synth_quoted_pwd_22\\"-2":
                  waiting to lock monitor 0x00007f0011110002 (object 0x0000000700000001, a java.lang.Object),
                  which is held by "worker-10.240.12.99-ops-alert@internal-corp.example-Basic dXNlcjpzeW50aF9iYXNpY19wYXNz-1"

                Found 1 deadlock.
                """;

        Path dumpFile = tmp.resolve("synthetic_sensitive.txt");
        Files.writeString(dumpFile, dumpText, StandardCharsets.UTF_8);

        JstackReport report = analyzer.analyze(List.of(dumpFile), JstackAnalyzer.Options.defaults());
        assertTrue(report.redacted());
        assertFalse(report.confirmedFacts().isEmpty());
        assertTrue(validator.validate(report, 12_288).isEmpty(), "Redacted report must preserve evidence closure");

        String fullJson = mapper.writeValueAsString(report);
        for (String marker : List.of(
                markerIp, markerIpv6, markerEmail, markerUnixPath, markerWinPath,
                markerUrl, markerJdbc, "SynthPass99", markerSecret, markerBasic,
                markerApiKey, markerCookie1, markerCookie2, markerSetCookie,
                markerDigestNonce, markerDigestResp, markerAwsSig, markerOauthSig,
                markerQuotedPwd, markerSpringPwd, markerPemBody, markerJwt, markerGhToken
        )) {
            assertFalse(fullJson.contains(marker),
                    "Unredacted synthetic marker leaked into final JSON: " + marker);
        }

        // Normal Java frames, line numbers, timestamps, and lock IDs must remain intact
        assertTrue(fullJson.contains("com.example.Billing.charge(Billing.java:42)"));
        assertTrue(fullJson.contains("2026-12-28 10:00:00"));
        assertTrue(fullJson.contains("0x0000000700000001"));
        assertTrue(fullJson.contains("0x0000000700000002"));

        // Also verify budget-pruned compact output leaks zero synthetic secrets
        JstackReport pruned = analyzer.analyze(List.of(dumpFile),
                new JstackAnalyzer.Options(true, 1200, 30, 50_000_000L, 500_000));
        assertTrue(validator.validate(pruned, 1200).isEmpty());
        String prunedJson = mapper.writeValueAsString(pruned);
        for (String marker : List.of(
                markerIp, markerIpv6, markerUrl, markerBasic, markerSecret,
                markerCookie1, markerDigestResp, markerAwsSig, markerOauthSig,
                markerQuotedPwd, markerSpringPwd, markerPemBody
        )) {
            assertFalse(prunedJson.contains(marker), "Leaked into pruned JSON: " + marker);
        }
    }
}
