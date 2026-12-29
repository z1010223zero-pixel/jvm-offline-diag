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
 * Verifies DOT-005 / Issue #1 with explicit positive arrival controls:
 * 1. First runs with redaction disabled (redact=false) and asserts EVERY synthetic marker actually
 *    arrives in the serialized JSON surface (both full report and pruned reports), ruling out
 *    false passes where the parser or pruner dropped a marker before redaction ran.
 * 2. Then runs with default redaction enabled (redact=true) and asserts ZERO leakage of any
 *    synthetic marker across full and compact BUDGET_EXCEEDED pruned JSON outputs,
 *    while preserving normal Java frames, line numbers, timestamps, lock IDs, and SemanticValidator closure.
 */
class RedactionCompletenessTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final JstackAnalyzer analyzer = new JstackAnalyzer(mapper);
    private final SemanticValidator validator = new SemanticValidator(mapper);

    private static String jsonEscaped(String raw) {
        return raw.replace("\\", "\\\\").replace("\"", "\\\"");
    }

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

        List<String> allMarkers = List.of(
                markerIp, markerIpv6, markerEmail, markerUnixPath, markerWinPath,
                markerUrl, markerJdbc, "SynthPass99", markerSecret, markerBasic,
                markerApiKey, markerCookie1, markerCookie2, markerSetCookie,
                markerDigestNonce, markerDigestResp, markerAwsSig, markerOauthSig,
                markerQuotedPwd, markerSpringPwd, markerPemBody, markerJwt, markerGhToken
        );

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

                "worker-C:\\Users\\bob\\vault\\key.pem-2" #13 daemon prio=5 os_prio=0 tid=0x00007f0000002002 nid=0x202 waiting for monitor entry
                   java.lang.Thread.State: BLOCKED (on object monitor)
                \tat com.example.Billing.refund(Billing.java:88)
                \t- waiting to lock <0x0000000700000001> (a java.lang.Object)
                \t- locked <0x0000000700000002> (a java.lang.Object)
                \t// jwt=eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ0ZXN0In0.sig123456789 db=jdbc:postgresql://svc:SynthPass99@pg.internal:5432/ledger gh=ghp_SynthToken0123456789abcdef
                \t// Authorization: AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20261228/us-east-1/s3/aws4_request, SignedHeaders=host, Signature=synth_aws_sig_44
                \t// Authorization: OAuth oauth_consumer_key="ck", oauth_signature="synth_oauth_sig_33" password="synth_quoted_pwd_22"
                \t// spring.datasource.password=synth_spring_pwd_11 -----BEGIN PRIVATE KEY----- MIIEvgIBADANBgkqhkiG9w0BAQEFAASCBKgwggSk

                Found one Java-level deadlock:
                =============================
                "worker-10.240.12.99-ops-alert@internal-corp.example-Basic dXNlcjpzeW50aF9iYXNpY19wYXNz-1":
                  waiting to lock monitor 0x00007f0011110001 (object 0x0000000700000002, a java.lang.Object),
                  which is held by "worker-C:\\Users\\bob\\vault\\key.pem-2"
                "worker-C:\\Users\\bob\\vault\\key.pem-2":
                  waiting to lock monitor 0x00007f0011110002 (object 0x0000000700000001, a java.lang.Object),
                  which is held by "worker-10.240.12.99-ops-alert@internal-corp.example-Basic dXNlcjpzeW50aF9iYXNpY19wYXNz-1"

                Found 1 deadlock.
                """;

        Path dumpFile = tmp.resolve("synthetic_sensitive.txt");
        Files.writeString(dumpFile, dumpText, StandardCharsets.UTF_8);

        // 1. Positive arrival control (redact = false): prove ALL 23 synthetic markers reach the full JSON surface.
        JstackReport unredactedFull = analyzer.analyze(
                List.of(dumpFile),
                new JstackAnalyzer.Options(false, 24_576, 30, 50_000_000L, 500_000)
        );
        assertFalse(unredactedFull.redacted());
        assertTrue(validator.validate(unredactedFull, 24_576).isEmpty());
        String unredactedFullJson = mapper.writeValueAsString(unredactedFull);
        for (String marker : allMarkers) {
            assertTrue(
                    unredactedFullJson.contains(jsonEscaped(marker)),
                    "Positive arrival control failed: synthetic marker never reached unredacted full JSON: " + marker
            );
        }

        // 2. Redacted full report (redact = true): ZERO leakage of any marker, normal frames & evidence intact.
        JstackReport report = analyzer.analyze(List.of(dumpFile), JstackAnalyzer.Options.defaults());
        assertTrue(report.redacted());
        assertFalse(report.confirmedFacts().isEmpty());
        assertTrue(validator.validate(report, 12_288).isEmpty(), "Redacted report must preserve evidence closure");

        String fullJson = mapper.writeValueAsString(report);
        for (String marker : allMarkers) {
            assertFalse(fullJson.contains(marker) || fullJson.contains(jsonEscaped(marker)),
                    "Unredacted synthetic marker leaked into final JSON: " + marker);
        }

        // Normal Java frames, line numbers, timestamps, and lock IDs must remain intact
        assertTrue(fullJson.contains("com.example.Billing.charge(Billing.java:42)"));
        assertTrue(fullJson.contains("2026-12-28 10:00:00"));
        assertTrue(fullJson.contains("0x0000000700000001"));
        assertTrue(fullJson.contains("0x0000000700000002"));

        // 3. Positive arrival control + redaction verification on compact BUDGET_EXCEEDED pruned output (maxBytes=1400)
        //    where jvm_header markers survive pruning.
        List<String> headerMarkers = List.of(markerIp, markerIpv6, markerUrl);
        JstackReport unredactedPruned = analyzer.analyze(
                List.of(dumpFile),
                new JstackAnalyzer.Options(false, 1400, 30, 50_000_000L, 500_000)
        );
        assertTrue(unredactedPruned.budgetExceeded());
        assertTrue(validator.validate(unredactedPruned, 1400).isEmpty());
        String unredactedPrunedJson = mapper.writeValueAsString(unredactedPruned);
        for (String marker : headerMarkers) {
            assertTrue(
                    unredactedPrunedJson.contains(jsonEscaped(marker)),
                    "Positive arrival control failed: header marker did not survive into unredacted pruned JSON: " + marker
            );
        }

        JstackReport pruned = analyzer.analyze(
                List.of(dumpFile),
                new JstackAnalyzer.Options(true, 1400, 30, 50_000_000L, 500_000)
        );
        assertTrue(pruned.budgetExceeded());
        assertTrue(validator.validate(pruned, 1400).isEmpty());
        String prunedJson = mapper.writeValueAsString(pruned);
        for (String marker : headerMarkers) {
            assertFalse(prunedJson.contains(marker) || prunedJson.contains(jsonEscaped(marker)),
                    "Header marker leaked into pruned JSON: " + marker);
        }
    }

    @Test
    void structuredQuotedEscapedAndCompositeAuthRedactedInFullAndCompactCliOutputs(@TempDir Path tmp) throws Exception {
        String mJsonPwd = "synth_j_pwd_101";
        String mJsonApiKey = "synth_j_key_102";
        String mJsonDigestNonce = "synth_j_nonce_103";
        String mJsonDigestResp = "synth_j_resp_104";
        String mJsonCookieSid = "synth_j_sid_105";
        String mJsonCookieCsrf = "synth_j_csrf_106";
        String mEscSecret = "synth_esc_sec_107";
        String mEscAwsCred = "synth_esc_cred_108";
        String mEscAwsSig = "synth_esc_sig_109";
        String mSingleQuotedKey = "synth_sq_key_110";
        String mEscBearer = "synth_esc_bearer_111";
        String mEscBasic = "synth_esc_basic_112";
        String mOauthTok = "synth_oauth_tok_113";
        String mOauthSig = "synth_oauth_sig_114";
        String mHeaderAuth = "synth_hdr_tok_115";

        List<String> allMarkers = List.of(
                mJsonPwd, mJsonApiKey, mJsonDigestNonce, mJsonDigestResp,
                mJsonCookieSid, mJsonCookieCsrf, mEscSecret, mEscAwsCred,
                mEscAwsSig, mSingleQuotedKey, mEscBearer, mEscBasic,
                mOauthTok, mOauthSig, mHeaderAuth
        );

        String dumpText = """
                2026-12-29 02:00:00
                Full thread dump OpenJDK 64-Bit Server VM (17.0.21.1 {"authorization": "Bearer synth_hdr_tok_115", "status": "healthy"}):

                "Reference Handler" #2 daemon prio=10 os_prio=0 tid=0x00007f0000001001 nid=0x101 waiting on condition
                   java.lang.Thread.State: RUNNABLE
                \tat java.lang.ref.Reference.waitForReferencePendingList(Native Method)

                "struct-worker-1" #12 daemon prio=5 os_prio=0 tid=0x00007f0000002001 nid=0x201 waiting for monitor entry
                   java.lang.Thread.State: BLOCKED (on object monitor)
                \tat com.example.Billing.charge(Billing.java:42)
                \t- waiting to lock <0x0000000700000002> (a java.lang.Object)
                \t- locked <0x0000000700000001> (a java.lang.Object)
                \t// {"password": "synth_j_pwd_101", "api_key": "synth_j_key_102", "status": "healthy"}
                \t// {"authorization": "Digest username=\\\"u\\\", nonce=\\\"synth_j_nonce_103\\\", response=\\\"synth_j_resp_104\\\""}
                \t// {"cookie": "sid=synth_j_sid_105; csrf=synth_j_csrf_106"}

                "struct-worker-2" #13 daemon prio=5 os_prio=0 tid=0x00007f0000002002 nid=0x202 waiting for monitor entry
                   java.lang.Thread.State: BLOCKED (on object monitor)
                \tat com.example.Billing.refund(Billing.java:88)
                \t- waiting to lock <0x0000000700000001> (a java.lang.Object)
                \t- locked <0x0000000700000002> (a java.lang.Object)
                \t// {\\\"client_secret\\\": \\\"part1\\\\\\\"synth_esc_sec_107\\\", \\\"authorization\\\": \\\"AWS4-HMAC-SHA256 Credential=synth_esc_cred_108/20261229/us-east-1/s3/aws4_request, SignedHeaders=host, Signature=synth_esc_sig_109\\\"}
                \t// 'signing_key': 'synth_sq_key_110' Bearer \\\"synth_esc_bearer_111\\\" Basic \\\"synth_esc_basic_112\\\"
                \t// Authorization: OAuth oauth_token="synth_oauth_tok_113", oauth_signature="synth_oauth_sig_114"
                """;

        Path dumpFile = tmp.resolve("structured_auth_dump.txt");
        Files.writeString(dumpFile, dumpText, StandardCharsets.UTF_8);

        // 1. Real CLI bidirectional positive arrival control (--no-redact, full JSON)
        java.io.ByteArrayOutputStream unredactedOut = new java.io.ByteArrayOutputStream();
        java.io.ByteArrayOutputStream errOut = new java.io.ByteArrayOutputStream();
        int rcUnred = Main.run(
                new String[]{"jstack", "--no-redact", dumpFile.toString()},
                new java.io.PrintStream(unredactedOut, true, StandardCharsets.UTF_8),
                new java.io.PrintStream(errOut, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, rcUnred, "Unredacted CLI must succeed: " + errOut);
        String unredactedJson = unredactedOut.toString(StandardCharsets.UTF_8);
        for (String marker : allMarkers) {
            assertTrue(
                    unredactedJson.contains(marker) || unredactedJson.contains(jsonEscaped(marker)),
                    "Positive arrival control failed: marker did not reach unredacted CLI JSON: " + marker
            );
        }

        // 2. Real CLI default redaction (full JSON): zero marker leakage & zero half-replaced fragments
        java.io.ByteArrayOutputStream redactedOut = new java.io.ByteArrayOutputStream();
        errOut.reset();
        int rcRed = Main.run(
                new String[]{"jstack", dumpFile.toString()},
                new java.io.PrintStream(redactedOut, true, StandardCharsets.UTF_8),
                new java.io.PrintStream(errOut, true, StandardCharsets.UTF_8)
        );
        assertEquals(0, rcRed, "Redacted CLI must succeed: " + errOut);
        String redactedJson = redactedOut.toString(StandardCharsets.UTF_8);
        JstackReport fullReport = mapper.readValue(redactedJson, JstackReport.class);
        assertTrue(fullReport.redacted());
        assertFalse(fullReport.budgetExceeded());
        assertTrue(validator.validate(fullReport, 12_288).isEmpty());
        for (String marker : allMarkers) {
            assertFalse(
                    redactedJson.contains(marker) || redactedJson.contains(jsonEscaped(marker)),
                    "Marker leaked into redacted CLI JSON: " + marker
            );
        }
        // Assert no half-replaced composite fragments remain
        assertFalse(redactedJson.contains("part1"), "Escaped-quote prefix fragment leaked");
        assertFalse(redactedJson.contains("Signature="), "Composite AWS4 Signature fragment leaked");
        assertFalse(redactedJson.contains("oauth_signature="), "Composite OAuth fragment leaked");
        assertFalse(redactedJson.contains("nonce="), "Composite Digest nonce fragment leaked");
        assertFalse(redactedJson.contains("csrf="), "Composite Cookie csrf fragment leaked");
        // Assert normal non-secret content, Java frames, lock IDs, and line ranges are preserved
        assertTrue(redactedJson.contains("healthy"), "Non-secret structured value must be preserved");
        assertTrue(redactedJson.contains("Billing.java:42"));
        assertTrue(redactedJson.contains("0x0000000700000001"));
        assertEquals(1, fullReport.confirmedFacts().size());
        assertEquals("VERIFIED_LOCK_CYCLE", fullReport.confirmedFacts().get(0).code());

        // 3. Compact BUDGET_EXCEEDED CLI bidirectional control (header marker arrives unredacted, gone redacted)
        java.io.ByteArrayOutputStream compactUnredOut = new java.io.ByteArrayOutputStream();
        errOut.reset();
        assertEquals(0, Main.run(
                new String[]{"jstack", "--no-redact", "--max-bytes", "1400", dumpFile.toString()},
                new java.io.PrintStream(compactUnredOut, true, StandardCharsets.UTF_8),
                new java.io.PrintStream(errOut, true, StandardCharsets.UTF_8)
        ));
        String compactUnredJson = compactUnredOut.toString(StandardCharsets.UTF_8);
        assertTrue(compactUnredJson.contains(mHeaderAuth), "Header marker must reach compact unredacted CLI JSON");

        java.io.ByteArrayOutputStream compactRedOut = new java.io.ByteArrayOutputStream();
        errOut.reset();
        assertEquals(0, Main.run(
                new String[]{"jstack", "--max-bytes", "1400", dumpFile.toString()},
                new java.io.PrintStream(compactRedOut, true, StandardCharsets.UTF_8),
                new java.io.PrintStream(errOut, true, StandardCharsets.UTF_8)
        ));
        String compactRedJson = compactRedOut.toString(StandardCharsets.UTF_8);
        JstackReport compactReport = mapper.readValue(compactRedJson, JstackReport.class);
        assertTrue(compactReport.budgetExceeded());
        assertTrue(validator.validate(compactReport, 1400).isEmpty());
        for (String marker : allMarkers) {
            assertFalse(
                    compactRedJson.contains(marker) || compactRedJson.contains(jsonEscaped(marker)),
                    "Marker leaked into compact CLI JSON: " + marker
            );
        }
        assertTrue(compactRedJson.contains("healthy"));
    }

    @Test
    void compositeAuthCombinedWithUrlsEmailsTokensRedactedWithoutHalfReplacedFragmentsInCliOutputs(@TempDir Path tmp) throws Exception {
        String headerPayload =
                "Full thread dump OpenJDK 64-Bit Server VM (17.0.21) "
                        + "Authorization: Digest username=synuser@example.test, realm=synrealm, "
                        + "uri=https://syn-auth.example.test/v1/cb?api_key=SYNDIGKEY99, response=SYNDIGRESP88 | "
                        + "Authorization: AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7SYNTH99/20261229/us-east-1/s3/aws4_request, "
                        + "SignedHeaders=host;x-amz-date;x-amz-content-sha256, Signature=SYNAWSSIG77";
        String dump = "2026-12-29 12:00:00\n"
                + headerPayload + "\n\n"
                + "\"worker-auth-1 Cookie: session=ghp_SYNTHCOOKIE1234567890; user=synmail@example.test; "
                + "tenant=SYNTENANT66; next=https://syn-cb.example.test/done\" #21 prio=5 tid=0x00007f1000000001 nid=0x101 waiting for monitor entry\n"
                + "   java.lang.Thread.State: BLOCKED (on object monitor)\n"
                + "\tat com.example.order.AuthFilter.doFilter(AuthFilter.java:74)\n"
                + "\t- waiting to lock <0x000000070000aa01> (a java.lang.Object)\n"
                + "\t- locked <0x000000070000aa02> (a java.lang.Object)\n\n"
                + "\"worker-auth-2 Authorization: OAuth oauth_token=eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJzeW50aCJ9.SYNOAUTHJWT55, "
                + "oauth_signature=SYNOAUTHSIG44 | Authorization: Bearer ghp_SYNTHBEARER9876543210 | "
                + "https://syn-url.example.test/pay?api_key=SYNURLKEY33&token=SYNURLTOK22\" #22 prio=5 tid=0x00007f1000000002 nid=0x102 waiting for monitor entry\n"
                + "   java.lang.Thread.State: BLOCKED (on object monitor)\n"
                + "\tat com.example.order.AuthFilter.doFilter(AuthFilter.java:74)\n"
                + "\t- waiting to lock <0x000000070000aa02> (a java.lang.Object)\n"
                + "\t- locked <0x000000070000aa01> (a java.lang.Object)\n";

        Path dumpFile = tmp.resolve("composite_order_dump.txt");
        Files.writeString(dumpFile, dump, StandardCharsets.UTF_8);

        List<String> allSyntheticMarkers = List.of(
                "synuser@example.test", "synrealm", "SYNDIGKEY99", "SYNDIGRESP88",
                "AKIAIOSFODNN7SYNTH99", "aws4_request", "x-amz-content-sha256", "SYNAWSSIG77",
                "SYNTHCOOKIE1234567890", "synmail@example.test", "SYNTENANT66", "syn-cb.example.test",
                "SYNOAUTHJWT55", "SYNOAUTHSIG44", "SYNTHBEARER9876543210",
                "SYNURLKEY33", "SYNURLTOK22"
        );

        // 1. Positive arrival control: full CLI output with --no-redact
        java.io.ByteArrayOutputStream unredOut = new java.io.ByteArrayOutputStream();
        java.io.ByteArrayOutputStream errOut = new java.io.ByteArrayOutputStream();
        assertEquals(0, Main.run(
                new String[]{"jstack", "--no-redact", dumpFile.toString()},
                new java.io.PrintStream(unredOut, true, StandardCharsets.UTF_8),
                new java.io.PrintStream(errOut, true, StandardCharsets.UTF_8)
        ));
        String unredactedFull = unredOut.toString(StandardCharsets.UTF_8);
        for (String marker : allSyntheticMarkers) {
            assertTrue(unredactedFull.contains(marker),
                    "Positive arrival control failed in full CLI output for marker: " + marker);
        }

        // 2. Redacted full CLI output: zero marker leakage, zero half-replaced ']]' fragments, intact frames/line ranges
        java.io.ByteArrayOutputStream redOut = new java.io.ByteArrayOutputStream();
        errOut.reset();
        assertEquals(0, Main.run(
                new String[]{"jstack", dumpFile.toString()},
                new java.io.PrintStream(redOut, true, StandardCharsets.UTF_8),
                new java.io.PrintStream(errOut, true, StandardCharsets.UTF_8)
        ));
        String redactedFull = redOut.toString(StandardCharsets.UTF_8);
        JstackReport fullReport = mapper.readValue(redactedFull, JstackReport.class);
        assertTrue(fullReport.redacted());
        assertFalse(fullReport.budgetExceeded());
        assertTrue(validator.validate(fullReport, 12_288).isEmpty());
        for (String marker : allSyntheticMarkers) {
            assertFalse(redactedFull.contains(marker),
                    "Redacted full CLI output leaked marker: " + marker);
        }
        assertFalse(redactedFull.contains("[REDACTED_SECRET]]"), "Dangling ']' after [REDACTED_SECRET]: " + redactedFull);
        assertFalse(redactedFull.contains("[REDACTED_URL]]"), "Dangling ']' after [REDACTED_URL]: " + redactedFull);
        assertFalse(redactedFull.contains("[REDACTED_EMAIL]]"), "Dangling ']' after [REDACTED_EMAIL]: " + redactedFull);
        assertTrue(redactedFull.contains("com.example.order.AuthFilter.doFilter(AuthFilter.java:74)"),
                "Legitimate Java frame must be preserved");
        assertTrue(redactedFull.contains("\"raw_line_range\""), "Evidence raw_line_range must be preserved");

        // 3. Compact BUDGET_EXCEEDED CLI bidirectional control
        java.io.ByteArrayOutputStream compactUnredOut = new java.io.ByteArrayOutputStream();
        errOut.reset();
        assertEquals(0, Main.run(
                new String[]{"jstack", "--no-redact", "--max-bytes", "1800", dumpFile.toString()},
                new java.io.PrintStream(compactUnredOut, true, StandardCharsets.UTF_8),
                new java.io.PrintStream(errOut, true, StandardCharsets.UTF_8)
        ));
        String unredactedCompact = compactUnredOut.toString(StandardCharsets.UTF_8);
        for (String marker : List.of("synuser@example.test", "SYNDIGRESP88", "AKIAIOSFODNN7SYNTH99", "SYNAWSSIG77")) {
            assertTrue(unredactedCompact.contains(marker),
                    "Positive arrival control failed in compact CLI output for marker: " + marker);
        }

        java.io.ByteArrayOutputStream compactRedOut = new java.io.ByteArrayOutputStream();
        errOut.reset();
        assertEquals(0, Main.run(
                new String[]{"jstack", "--max-bytes", "1800", dumpFile.toString()},
                new java.io.PrintStream(compactRedOut, true, StandardCharsets.UTF_8),
                new java.io.PrintStream(errOut, true, StandardCharsets.UTF_8)
        ));
        String redactedCompact = compactRedOut.toString(StandardCharsets.UTF_8);
        JstackReport compactReport = mapper.readValue(redactedCompact, JstackReport.class);
        assertTrue(compactReport.budgetExceeded());
        assertTrue(validator.validate(compactReport, 1800).isEmpty());
        for (String marker : allSyntheticMarkers) {
            assertFalse(redactedCompact.contains(marker),
                    "Redacted compact CLI output leaked marker: " + marker);
        }
        assertFalse(redactedCompact.contains("[REDACTED_SECRET]]"), "Dangling ']' in compact output: " + redactedCompact);
    }

    @Test
    void quotedAndMultiMemberCookieAndSetCookieRedactedPreservingAdjacentNormalContent(@TempDir Path tmp) throws Exception {
        String headerPayload =
                "Full thread dump OpenJDK 64-Bit Server VM (17.0.21) "
                        + "Cookie: session=\"SYNCK_Q1\"; user=SYNCK_U1; next=\"SYNCK_Q2\" | health=nominal | "
                        + "Set-Cookie: sid=\"SYNSC_Q1\"; Path=/api; Expires=Wed, 29 Dec 2026 12:00:00 GMT; "
                        + "HttpOnly; Secure; tenant='SYNSC_T1' adjStatus=ok";
        String dump = "2026-12-29 13:00:00\n"
                + headerPayload + "\n\n"
                + "\"worker-ck-1 Cookie: a='SYNCK_SQ1'; role=SYNCK_R1; extra='SYNCK_SQ2' keepTag=alpha\" "
                + "#31 prio=5 tid=0x00007f2000000001 nid=0x301 waiting for monitor entry\n"
                + "   java.lang.Thread.State: BLOCKED (on object monitor)\n"
                + "\tat com.example.web.SessionFilter.apply(SessionFilter.java:88)\n"
                + "\t- waiting to lock <0x000000070000cc01> (a java.lang.Object)\n"
                + "\t- locked <0x000000070000cc02> (a java.lang.Object)\n\n"
                + "\"worker-ck-2 Set-Cookie: auth='SYNSC_SQ2'; Domain=syn.example.test; SameSite=Strict; "
                + "csrf=SYNSC_CSRF2 | keepTag=beta\" #32 prio=5 tid=0x00007f2000000002 nid=0x302 waiting for monitor entry\n"
                + "   java.lang.Thread.State: BLOCKED (on object monitor)\n"
                + "\tat com.example.web.SessionFilter.apply(SessionFilter.java:88)\n"
                + "\t- waiting to lock <0x000000070000cc02> (a java.lang.Object)\n"
                + "\t- locked <0x000000070000cc01> (a java.lang.Object)\n\n"
                + "Found one Java-level deadlock:\n"
                + "=============================\n"
                + "\"worker-ck-1 Cookie: a='SYNCK_SQ1'; role=SYNCK_R1; extra='SYNCK_SQ2' keepTag=alpha\":\n"
                + "  waiting to lock monitor 0x00007f000001 (object 0x000000070000cc01, a java.lang.Object),\n"
                + "  which is held by \"worker-ck-2 Set-Cookie: auth='SYNSC_SQ2'; Domain=syn.example.test; SameSite=Strict; csrf=SYNSC_CSRF2 | keepTag=beta\"\n"
                + "  Cookie: esc=\\\"SYNCK_ESCQ1\\\"; quoted=\"SYNCK_BODYQ1\"; tail=SYNCK_TAIL1 | bodyKeep=yes\n"
                + "\"worker-ck-2 Set-Cookie: auth='SYNSC_SQ2'; Domain=syn.example.test; SameSite=Strict; csrf=SYNSC_CSRF2 | keepTag=beta\":\n"
                + "  waiting to lock monitor 0x00007f000002 (object 0x000000070000cc02, a java.lang.Object),\n"
                + "  which is held by \"worker-ck-1 Cookie: a='SYNCK_SQ1'; role=SYNCK_R1; extra='SYNCK_SQ2' keepTag=alpha\"\n\n"
                + "Found 1 deadlock.\n";

        Path dumpFile = tmp.resolve("quoted_cookie_dump.txt");
        Files.writeString(dumpFile, dump, StandardCharsets.UTF_8);

        List<String> allCookieMarkers = List.of(
                "SYNCK_Q1", "SYNCK_U1", "SYNCK_Q2",
                "SYNSC_Q1", "SYNSC_T1",
                "SYNCK_SQ1", "SYNCK_R1", "SYNCK_SQ2",
                "SYNSC_SQ2", "syn.example.test", "SYNSC_CSRF2",
                "SYNCK_ESCQ1", "SYNCK_BODYQ1", "SYNCK_TAIL1"
        );
        List<String> headerCookieMarkers = List.of("SYNCK_Q1", "SYNCK_U1", "SYNCK_Q2", "SYNSC_Q1", "SYNSC_T1");

        // 1. Positive arrival control: full CLI output with --no-redact
        java.io.ByteArrayOutputStream unredOut = new java.io.ByteArrayOutputStream();
        java.io.ByteArrayOutputStream errOut = new java.io.ByteArrayOutputStream();
        assertEquals(0, Main.run(
                new String[]{"jstack", "--no-redact", dumpFile.toString()},
                new java.io.PrintStream(unredOut, true, StandardCharsets.UTF_8),
                new java.io.PrintStream(errOut, true, StandardCharsets.UTF_8)
        ));
        String unredactedFull = unredOut.toString(StandardCharsets.UTF_8);
        for (String marker : allCookieMarkers) {
            assertTrue(unredactedFull.contains(marker),
                    "Positive arrival control failed in full CLI output for cookie marker: " + marker);
        }

        // 2. Redacted full CLI output: zero marker leakage, adjacent normal content preserved
        java.io.ByteArrayOutputStream redOut = new java.io.ByteArrayOutputStream();
        errOut.reset();
        assertEquals(0, Main.run(
                new String[]{"jstack", dumpFile.toString()},
                new java.io.PrintStream(redOut, true, StandardCharsets.UTF_8),
                new java.io.PrintStream(errOut, true, StandardCharsets.UTF_8)
        ));
        String redactedFull = redOut.toString(StandardCharsets.UTF_8);
        JstackReport fullReport = mapper.readValue(redactedFull, JstackReport.class);
        assertTrue(fullReport.redacted());
        assertFalse(fullReport.budgetExceeded());
        assertTrue(validator.validate(fullReport, 12_288).isEmpty());
        for (String marker : allCookieMarkers) {
            assertFalse(redactedFull.contains(marker),
                    "Redacted full CLI output leaked cookie marker: " + marker);
        }
        assertFalse(redactedFull.contains("[REDACTED_SECRET]]"), "Dangling ']' in full output");
        assertTrue(redactedFull.contains("health=nominal"), "Adjacent header content 'health=nominal' must be preserved");
        assertTrue(redactedFull.contains("adjStatus=ok"), "Adjacent header content 'adjStatus=ok' must be preserved");
        assertTrue(redactedFull.contains("keepTag=alpha"), "Adjacent thread content 'keepTag=alpha' must be preserved");
        assertTrue(redactedFull.contains("keepTag=beta"), "Adjacent thread content 'keepTag=beta' must be preserved");
        assertTrue(redactedFull.contains("bodyKeep=yes"), "Adjacent body content 'bodyKeep=yes' must be preserved");
        assertTrue(redactedFull.contains("SessionFilter.java:88"), "Legitimate Java stack frame must be preserved");

        // 3. Compact BUDGET_EXCEEDED CLI bidirectional control
        java.io.ByteArrayOutputStream compactUnredOut = new java.io.ByteArrayOutputStream();
        errOut.reset();
        assertEquals(0, Main.run(
                new String[]{"jstack", "--no-redact", "--max-bytes", "1600", dumpFile.toString()},
                new java.io.PrintStream(compactUnredOut, true, StandardCharsets.UTF_8),
                new java.io.PrintStream(errOut, true, StandardCharsets.UTF_8)
        ));
        String unredactedCompact = compactUnredOut.toString(StandardCharsets.UTF_8);
        for (String marker : headerCookieMarkers) {
            assertTrue(unredactedCompact.contains(marker),
                    "Positive arrival control failed in compact CLI output for cookie marker: " + marker);
        }

        java.io.ByteArrayOutputStream compactRedOut = new java.io.ByteArrayOutputStream();
        errOut.reset();
        assertEquals(0, Main.run(
                new String[]{"jstack", "--max-bytes", "1600", dumpFile.toString()},
                new java.io.PrintStream(compactRedOut, true, StandardCharsets.UTF_8),
                new java.io.PrintStream(errOut, true, StandardCharsets.UTF_8)
        ));
        String redactedCompact = compactRedOut.toString(StandardCharsets.UTF_8);
        JstackReport compactReport = mapper.readValue(redactedCompact, JstackReport.class);
        assertTrue(compactReport.budgetExceeded());
        assertTrue(validator.validate(compactReport, 1600).isEmpty());
        for (String marker : allCookieMarkers) {
            assertFalse(redactedCompact.contains(marker),
                    "Redacted compact CLI output leaked cookie marker: " + marker);
        }
        assertTrue(redactedCompact.contains("health=nominal"), "Adjacent header content must survive in compact output");
        assertTrue(redactedCompact.contains("adjStatus=ok"), "Adjacent header content must survive in compact output");
    }

    @Test
    void compositeHeaderFiniteGrammarAndFailClosedPreservingAdjacentContext(@TempDir Path tmp) throws Exception {
        // Header carries both legal RFC 6265/9110 member names and fail-closed malformed composite headers
        // so both full and compact (BUDGET_EXCEEDED) CLI outputs can verify positive arrival and zero leakage.
        String headerPayload =
                "Full thread dump OpenJDK 64-Bit Server VM (17.0.21) "
                        + "Cookie: $Version=1; __Host-a+b=\"SYNRFC_Q1\"; x%20y=SYNRFC_U1; a~b=SYNRFC_U2; k!#&*^=SYNRFC_U3 rfcAdj=ok | "
                        + "Cookie: a=SYNFB_C1; b=\"SYNFB_UNCLOSED; c=SYNFB_TAIL1 | keepPipe1=ok | "
                        + "Digest calculation failed | OAuth flow started";

        String dump = "2026-12-29 14:00:00\n"
                + headerPayload + "\n\n"
                + "\"worker-fc-1 Set-Cookie: sid=SYNFB_SC1; @bad_member; token=SYNFB_TAIL2 | keepPipe2=ok\" "
                + "#41 prio=5 tid=0x00007f3000000001 nid=0x401 waiting for monitor entry\n"
                + "   java.lang.Thread.State: BLOCKED (on object monitor)\n"
                + "\tat com.example.web.AuthFilter.doFilter(AuthFilter.java:104)\n"
                + "\t- waiting to lock <0x000000070000dd01> (a java.lang.Object)\n"
                + "\t- locked <0x000000070000dd02> (a java.lang.Object)\n\n"
                + "\"worker-fc-2 Cookie: a=SYNFB_FL1; UnknownAttr; secret=SYNFB_TAIL3 | keepPipe3=ok\" "
                + "#42 prio=5 tid=0x00007f3000000002 nid=0x402 waiting for monitor entry\n"
                + "   java.lang.Thread.State: BLOCKED (on object monitor)\n"
                + "\tat com.example.web.AuthFilter.doFilter(AuthFilter.java:104)\n"
                + "\t- waiting to lock <0x000000070000dd02> (a java.lang.Object)\n"
                + "\t- locked <0x000000070000dd01> (a java.lang.Object)\n\n"
                + "Found one Java-level deadlock:\n"
                + "=============================\n"
                + "\"worker-fc-1 Set-Cookie: sid=SYNFB_SC1; @bad_member; token=SYNFB_TAIL2 | keepPipe2=ok\":\n"
                + "  waiting to lock monitor 0x00007f000011 (object 0x000000070000dd01, a java.lang.Object),\n"
                + "  which is held by \"worker-fc-2 Cookie: a=SYNFB_FL1; UnknownAttr; secret=SYNFB_TAIL3 | keepPipe3=ok\"\n"
                + "  Cookie: session=\"SYNRFC_SEMI; inner=SYNRFC_INNER\"; next=SYNRFC_NEXT | keepSemi=ok\n"
                + "  Digest username*=\"SYNRFC_DIG1\", realm=\"api\", response=\"SYNRFC_DIG2\" | keepDigRfc=ok\n"
                + "  Digest username=\"SYNFB_D1\", nonce=\"SYNFB_D_UNCLOSED, response=\"SYNFB_D2\" | keepPipe4=ok\n"
                + "  OAuth oauth_token=\"SYNFB_O1\", @@broken, oauth_signature=\"SYNFB_O2\" | keepPipe5=ok\n"
                + "\"worker-fc-2 Cookie: a=SYNFB_FL1; UnknownAttr; secret=SYNFB_TAIL3 | keepPipe3=ok\":\n"
                + "  waiting to lock monitor 0x00007f000012 (object 0x000000070000dd02, a java.lang.Object),\n"
                + "  which is held by \"worker-fc-1 Set-Cookie: sid=SYNFB_SC1; @bad_member; token=SYNFB_TAIL2 | keepPipe2=ok\"\n\n"
                + "Found 1 deadlock.\n";

        Path dumpFile = tmp.resolve("composite_failclosed_dump.txt");
        Files.writeString(dumpFile, dump, StandardCharsets.UTF_8);

        List<String> allMarkers = List.of(
                "SYNRFC_Q1", "SYNRFC_U1", "SYNRFC_U2", "SYNRFC_U3",
                "SYNFB_C1", "SYNFB_UNCLOSED", "SYNFB_TAIL1",
                "SYNFB_SC1", "SYNFB_TAIL2",
                "SYNFB_FL1", "SYNFB_TAIL3",
                "SYNRFC_SEMI", "SYNRFC_INNER", "SYNRFC_NEXT",
                "SYNRFC_DIG1", "SYNRFC_DIG2",
                "SYNFB_D1", "SYNFB_D_UNCLOSED", "SYNFB_D2",
                "SYNFB_O1", "SYNFB_O2"
        );
        List<String> headerMarkers = List.of(
                "SYNRFC_Q1", "SYNRFC_U1", "SYNRFC_U2", "SYNRFC_U3",
                "SYNFB_C1", "SYNFB_UNCLOSED", "SYNFB_TAIL1"
        );

        // 1. Positive arrival control: full CLI output with --no-redact
        java.io.ByteArrayOutputStream unredOut = new java.io.ByteArrayOutputStream();
        java.io.ByteArrayOutputStream errOut = new java.io.ByteArrayOutputStream();
        assertEquals(0, Main.run(
                new String[]{"jstack", "--no-redact", dumpFile.toString()},
                new java.io.PrintStream(unredOut, true, StandardCharsets.UTF_8),
                new java.io.PrintStream(errOut, true, StandardCharsets.UTF_8)
        ));
        String unredactedFull = unredOut.toString(StandardCharsets.UTF_8);
        for (String marker : allMarkers) {
            assertTrue(unredactedFull.contains(marker),
                    "Positive arrival control failed in full CLI output for marker: " + marker);
        }

        // 2. Redacted full CLI output: zero leakage, adjacent context & normal prose preserved
        java.io.ByteArrayOutputStream redOut = new java.io.ByteArrayOutputStream();
        errOut.reset();
        assertEquals(0, Main.run(
                new String[]{"jstack", dumpFile.toString()},
                new java.io.PrintStream(redOut, true, StandardCharsets.UTF_8),
                new java.io.PrintStream(errOut, true, StandardCharsets.UTF_8)
        ));
        String redactedFull = redOut.toString(StandardCharsets.UTF_8);
        JstackReport fullReport = mapper.readValue(redactedFull, JstackReport.class);
        assertTrue(fullReport.redacted());
        assertFalse(fullReport.budgetExceeded());
        assertTrue(validator.validate(fullReport, 12_288).isEmpty());
        for (String marker : allMarkers) {
            assertFalse(redactedFull.contains(marker),
                    "Redacted full CLI output leaked composite/fail-closed marker: " + marker);
        }
        assertFalse(redactedFull.contains("[REDACTED_SECRET]]"), "Dangling ']' in full output");
        assertTrue(redactedFull.contains("rfcAdj=ok"), "Adjacent header context 'rfcAdj=ok' must be preserved");
        assertTrue(redactedFull.contains("keepPipe1=ok"), "Context after fail-closed pipe boundary must be preserved");
        assertTrue(redactedFull.contains("keepPipe2=ok"), "Thread context after fail-closed pipe boundary must be preserved");
        assertTrue(redactedFull.contains("keepPipe3=ok"), "Thread context after unknown-flag fail-closed must be preserved");
        assertTrue(redactedFull.contains("keepSemi=ok"), "Context after quoted semicolon cookie must be preserved");
        assertTrue(redactedFull.contains("keepDigRfc=ok"), "Context after RFC 5987 Digest param must be preserved");
        assertTrue(redactedFull.contains("keepPipe4=ok"), "Context after broken Digest fail-closed must be preserved");
        assertTrue(redactedFull.contains("keepPipe5=ok"), "Context after broken OAuth fail-closed must be preserved");
        assertTrue(redactedFull.contains("Digest calculation failed"), "Normal prose containing 'Digest' must be preserved");
        assertTrue(redactedFull.contains("OAuth flow started"), "Normal prose containing 'OAuth' must be preserved");
        assertTrue(redactedFull.contains("AuthFilter.java:104"), "Legitimate Java stack frame must be preserved");

        // 3. Compact BUDGET_EXCEEDED CLI bidirectional control
        java.io.ByteArrayOutputStream compactUnredOut = new java.io.ByteArrayOutputStream();
        errOut.reset();
        assertEquals(0, Main.run(
                new String[]{"jstack", "--no-redact", "--max-bytes", "1600", dumpFile.toString()},
                new java.io.PrintStream(compactUnredOut, true, StandardCharsets.UTF_8),
                new java.io.PrintStream(errOut, true, StandardCharsets.UTF_8)
        ));
        String unredactedCompact = compactUnredOut.toString(StandardCharsets.UTF_8);
        for (String marker : headerMarkers) {
            assertTrue(unredactedCompact.contains(marker),
                    "Positive arrival control failed in compact CLI output for header marker: " + marker);
        }

        java.io.ByteArrayOutputStream compactRedOut = new java.io.ByteArrayOutputStream();
        errOut.reset();
        assertEquals(0, Main.run(
                new String[]{"jstack", "--max-bytes", "1600", dumpFile.toString()},
                new java.io.PrintStream(compactRedOut, true, StandardCharsets.UTF_8),
                new java.io.PrintStream(errOut, true, StandardCharsets.UTF_8)
        ));
        String redactedCompact = compactRedOut.toString(StandardCharsets.UTF_8);
        JstackReport compactReport = mapper.readValue(redactedCompact, JstackReport.class);
        assertTrue(compactReport.budgetExceeded());
        assertTrue(validator.validate(compactReport, 1600).isEmpty());
        for (String marker : allMarkers) {
            assertFalse(redactedCompact.contains(marker),
                    "Redacted compact CLI output leaked composite/fail-closed marker: " + marker);
        }
        assertTrue(redactedCompact.contains("rfcAdj=ok"), "Adjacent header context must survive in compact output");
        assertTrue(redactedCompact.contains("keepPipe1=ok"), "Fail-closed pipe-separated context must survive in compact output");
        assertTrue(redactedCompact.contains("Digest calculation failed"), "Normal prose must survive in compact output");
        assertTrue(redactedCompact.contains("OAuth flow started"), "Normal prose must survive in compact output");
    }

    @Test
    void compositeAuthBoundedCrossProductAndBoundaryControl(@TempDir Path tmp) throws Exception {
        // Part A: Explicit bounded finite cross-product matrix covering:
        //   (Cookie, Set-Cookie, Digest, OAuth, AWS4-HMAC-SHA256)
        // x (unquoted, double-quoted, single-quoted, escaped-quoted)
        // x (tight/spaced ',', tight/spaced ';', spaces around '=', empty value, internal list vs normal param)
        // x (clean adjacent boundary: whitespace, '|', ')', '}' & normal prose)
        // x (fail-closed malformed/unclosed cases: zero partial redaction, preserve post-boundary context).
        record MatrixCase(String name, String input, List<String> mustRedact, List<String> mustPreserve) {}

        List<MatrixCase> matrix = List.of(
                // 1. Cookie / Set-Cookie: tight & spaced ';', spaces around '=', internal comma list, empty value, all 4 quote forms
                new MatrixCase(
                        "cookie-tight-spaced-quotes-empty-internal-comma",
                        "Cookie: prefs=dark,compact;a=SYN_M01 ; b = \"SYN_M02;x\" ; c = 'SYN_M03;y' ; d = \\\"SYN_M04;z\\\" ; e = ; f=SYN_M05 adjWs=ok",
                        List.of("SYN_M01", "SYN_M02", "SYN_M03", "SYN_M04", "SYN_M05"),
                        List.of("adjWs=ok")),
                new MatrixCase(
                        "set-cookie-expires-flags-paren-boundary",
                        "(Set-Cookie: sid = \"SYN_M06\" ; Expires=Wed, 29 Dec 2026 12:00:00 GMT; HttpOnly; Secure; Partitioned; k=SYN_M07) adjParen=ok",
                        List.of("SYN_M06", "SYN_M07"),
                        List.of(") adjParen=ok")),

                // 2. Digest: tight/spaced ',', tight/spaced ';', empty value, all 4 quote forms
                new MatrixCase(
                        "digest-comma-tight-spaced-quotes-empty",
                        "Digest username=\"SYN_M08,a\",realm = 'SYN_M09,b' , nonce = , cnonce=\\\"SYN_M10,c\\\",response=SYN_M11 adjWs=ok",
                        List.of("SYN_M08", "SYN_M09", "SYN_M10", "SYN_M11"),
                        List.of("adjWs=ok")),
                new MatrixCase(
                        "digest-semicolon-tight-and-spaced",
                        "Digest realm=SYN_M12;nonce=SYN_M13; response = \"SYN_M14\" ; opaque='SYN_M15' | adjPipe=ok",
                        List.of("SYN_M12", "SYN_M13", "SYN_M14", "SYN_M15"),
                        List.of("| adjPipe=ok")),
                new MatrixCase(
                        "digest-semicolon-unquoted-space-after-semi",
                        "Digest username=SYN_M16; response=SYN_M17 adjWs=ok",
                        List.of("SYN_M16", "SYN_M17"),
                        List.of("adjWs=ok")),

                // 3. OAuth: tight/spaced ',', ';', single/double/escaped quotes, brace boundary
                new MatrixCase(
                        "oauth-comma-semi-quotes-brace-boundary",
                        "{OAuth oauth_consumer_key=SYN_M18, oauth_token = 'SYN_M19;t'; oauth_signature = \\\"SYN_M20,s\\\"} adjBrace=ok",
                        List.of("SYN_M18", "SYN_M19", "SYN_M20"),
                        List.of("} adjBrace=ok")),

                // 4. AWS4-HMAC-SHA256: internal semicolon list vs normal params & clean whitespace boundary
                new MatrixCase(
                        "aws4-internal-semicolon-list-then-normal-param",
                        "AWS4-HMAC-SHA256 Credential=SYN_M21/20261229/us-east-1/s3/aws4_request, SignedHeaders=host;x-amz-date;x-amz-content-sha256, Signature=SYN_M22 adjWs=ok",
                        List.of("SYN_M21", "SYN_M22", "x-amz-content-sha256"),
                        List.of("adjWs=ok")),
                new MatrixCase(
                        "aws4-internal-semicolon-list-end-at-whitespace",
                        "AWS4-HMAC-SHA256 Credential=SYN_M23/aws4_request, SignedHeaders=host;x-amz-date adjWs=ok",
                        List.of("SYN_M23", "x-amz-date"),
                        List.of("adjWs=ok")),

                // 5. Fail-closed negative cases (zero partial redaction; preserve post-boundary context)
                new MatrixCase(
                        "failclosed-digest-semi-malformed-member",
                        "Digest realm=\"SYN_M24\"; @bad_member; response=\"SYN_M25\" | adjPipe=ok",
                        List.of("SYN_M24", "SYN_M25"),
                        List.of("| adjPipe=ok")),
                new MatrixCase(
                        "failclosed-digest-abutted-quote",
                        "Digest nonce=\"SYN_M26\"tail_junk, response=\"SYN_M27\" | adjPipe=ok",
                        List.of("SYN_M26", "SYN_M27"),
                        List.of("| adjPipe=ok")),
                new MatrixCase(
                        "failclosed-digest-leading-unclosed-quote",
                        "Digest \"SYN_M28_UNCLOSED, response=\"SYN_M29\" | adjPipe=ok",
                        List.of("SYN_M28_UNCLOSED", "SYN_M29"),
                        List.of("| adjPipe=ok")),
                new MatrixCase(
                        "failclosed-oauth-unclosed-escaped-quote",
                        "OAuth oauth_token=\\\"SYN_M30_ESC_UNCLOSED, oauth_signature=\\\"SYN_M31\\\" ) adjParen=ok",
                        List.of("SYN_M30_ESC_UNCLOSED", "SYN_M31"),
                        List.of(") adjParen=ok")),
                new MatrixCase(
                        "failclosed-aws4-malformed-first-token",
                        "AWS4-HMAC-SHA256 broken_token, Signature=SYN_M32 | adjPipe=ok",
                        List.of("SYN_M32"),
                        List.of("| adjPipe=ok")),
                new MatrixCase(
                        "failclosed-cookie-unclosed-single-quote",
                        "Cookie: a=SYN_M33; b='SYN_M34_UNCLOSED; c=SYN_M35 } adjBrace=ok",
                        List.of("SYN_M33", "SYN_M34_UNCLOSED", "SYN_M35"),
                        List.of("} adjBrace=ok")),

                // 6. Normal prose negative-trigger control (must remain untouched)
                new MatrixCase(
                        "normal-prose-untouched",
                        "Digest calculation failed | OAuth flow started | Cookie policy enabled",
                        List.of(),
                        List.of("Digest calculation failed", "OAuth flow started", "Cookie policy enabled"))
        );

        for (MatrixCase tc : matrix) {
            String passthrough = io.github.zero.jvmdiag.redact.Redactor.redact(tc.input(), false);
            for (String secret : tc.mustRedact()) {
                assertTrue(passthrough.contains(secret), "Matrix positive arrival failed for " + tc.name() + ": " + secret);
            }
            String redacted = io.github.zero.jvmdiag.redact.Redactor.redact(tc.input(), true);
            for (String secret : tc.mustRedact()) {
                assertFalse(redacted.contains(secret), "Matrix leak in " + tc.name() + " for " + secret + " -> " + redacted);
            }
            assertFalse(redacted.contains("[REDACTED_SECRET]]"), "Dangling ']' in " + tc.name() + " -> " + redacted);
            for (String keep : tc.mustPreserve()) {
                assertTrue(redacted.contains(keep), "Matrix lost adjacent context '" + keep + "' in " + tc.name() + " -> " + redacted);
            }
        }

        // Part B: Real CLI (Main.run) full + compact (BUDGET_EXCEEDED 1600B) bidirectional control
        String headerPayload =
                "Full thread dump OpenJDK 64-Bit Server VM (17.0.21) "
                        + "Digest username=SYN_CLI01; response=SYN_CLI02 adjCliWs=ok | "
                        + "AWS4-HMAC-SHA256 Credential=SYN_CLI03/aws4_request, SignedHeaders=host;x-amz-date, Signature=SYN_CLI04 adjAwsWs=ok | "
                        + "Digest realm=\\\"SYN_CLI05\\\"; @bad; response=\\\"SYN_CLI06\\\" | adjCliPipe=ok";

        String dump = "2026-12-29 15:00:00\n"
                + headerPayload + "\n\n"
                + "\"gw-worker-1 Digest username='SYN_CLI07'; @broken; response='SYN_CLI08' | keepGw1=ok\" "
                + "#51 prio=5 tid=0x00007f4000000001 nid=0x501 waiting for monitor entry\n"
                + "   java.lang.Thread.State: BLOCKED (on object monitor)\n"
                + "\tat com.example.gw.GatewayFilter.handle(GatewayFilter.java:77)\n"
                + "\t- waiting to lock <0x000000070000ee01> (a java.lang.Object)\n"
                + "\t- locked <0x000000070000ee02> (a java.lang.Object)\n\n"
                + "\"gw-worker-2 OAuth oauth_token='SYN_CLI09;x'; oauth_signature='SYN_CLI10' keepGw2=ok\" "
                + "#52 prio=5 tid=0x00007f4000000002 nid=0x502 waiting for monitor entry\n"
                + "   java.lang.Thread.State: BLOCKED (on object monitor)\n"
                + "\tat com.example.gw.GatewayFilter.handle(GatewayFilter.java:77)\n"
                + "\t- waiting to lock <0x000000070000ee02> (a java.lang.Object)\n"
                + "\t- locked <0x000000070000ee01> (a java.lang.Object)\n\n"
                + "Found one Java-level deadlock:\n"
                + "=============================\n"
                + "\"gw-worker-1 Digest username='SYN_CLI07'; @broken; response='SYN_CLI08' | keepGw1=ok\":\n"
                + "  waiting to lock monitor 0x00007f000021 (object 0x000000070000ee01, a java.lang.Object),\n"
                + "  which is held by \"gw-worker-2 OAuth oauth_token='SYN_CLI09;x'; oauth_signature='SYN_CLI10' keepGw2=ok\"\n"
                + "  AWS4-HMAC-SHA256 broken_tok, Signature=SYN_CLI11 | keepAwsPipe=ok\n"
                + "  Digest \"SYN_CLI12_UNCLOSED, response=\"SYN_CLI13\" | keepDigPipe=ok\n"
                + "\"gw-worker-2 OAuth oauth_token='SYN_CLI09;x'; oauth_signature='SYN_CLI10' keepGw2=ok\":\n"
                + "  waiting to lock monitor 0x00007f000022 (object 0x000000070000ee02, a java.lang.Object),\n"
                + "  which is held by \"gw-worker-1 Digest username='SYN_CLI07'; @broken; response='SYN_CLI08' | keepGw1=ok\"\n\n"
                + "Found 1 deadlock.\n";

        Path dumpFile = tmp.resolve("composite_cross_product_dump.txt");
        Files.writeString(dumpFile, dump, StandardCharsets.UTF_8);

        List<String> allCliMarkers = List.of(
                "SYN_CLI01", "SYN_CLI02", "SYN_CLI03", "SYN_CLI04", "SYN_CLI05", "SYN_CLI06",
                "SYN_CLI07", "SYN_CLI08", "SYN_CLI09", "SYN_CLI10",
                "SYN_CLI11", "SYN_CLI12_UNCLOSED", "SYN_CLI13"
        );
        List<String> headerCliMarkers = List.of(
                "SYN_CLI01", "SYN_CLI02", "SYN_CLI03", "SYN_CLI04", "SYN_CLI05", "SYN_CLI06"
        );

        java.io.ByteArrayOutputStream unredOut = new java.io.ByteArrayOutputStream();
        java.io.ByteArrayOutputStream errOut = new java.io.ByteArrayOutputStream();
        assertEquals(0, Main.run(
                new String[]{"jstack", "--no-redact", dumpFile.toString()},
                new java.io.PrintStream(unredOut, true, StandardCharsets.UTF_8),
                new java.io.PrintStream(errOut, true, StandardCharsets.UTF_8)
        ));
        String unredactedFull = unredOut.toString(StandardCharsets.UTF_8);
        for (String marker : allCliMarkers) {
            assertTrue(unredactedFull.contains(marker), "Full CLI positive arrival failed: " + marker);
        }

        java.io.ByteArrayOutputStream redOut = new java.io.ByteArrayOutputStream();
        errOut.reset();
        assertEquals(0, Main.run(
                new String[]{"jstack", dumpFile.toString()},
                new java.io.PrintStream(redOut, true, StandardCharsets.UTF_8),
                new java.io.PrintStream(errOut, true, StandardCharsets.UTF_8)
        ));
        String redactedFull = redOut.toString(StandardCharsets.UTF_8);
        JstackReport fullReport = mapper.readValue(redactedFull, JstackReport.class);
        assertTrue(fullReport.redacted());
        assertFalse(fullReport.budgetExceeded());
        assertTrue(validator.validate(fullReport, 12_288).isEmpty());
        for (String marker : allCliMarkers) {
            assertFalse(redactedFull.contains(marker), "Full CLI leaked cross-product marker: " + marker);
        }
        assertTrue(redactedFull.contains("adjCliWs=ok"));
        assertTrue(redactedFull.contains("adjAwsWs=ok"));
        assertTrue(redactedFull.contains("adjCliPipe=ok"));
        assertTrue(redactedFull.contains("keepGw1=ok"));
        assertTrue(redactedFull.contains("keepGw2=ok"));
        assertTrue(redactedFull.contains("keepAwsPipe=ok"));
        assertTrue(redactedFull.contains("keepDigPipe=ok"));
        assertTrue(redactedFull.contains("GatewayFilter.java:77"));

        // Compact BUDGET_EXCEEDED bidirectional control
        java.io.ByteArrayOutputStream compactUnredOut = new java.io.ByteArrayOutputStream();
        errOut.reset();
        assertEquals(0, Main.run(
                new String[]{"jstack", "--no-redact", "--max-bytes", "1600", dumpFile.toString()},
                new java.io.PrintStream(compactUnredOut, true, StandardCharsets.UTF_8),
                new java.io.PrintStream(errOut, true, StandardCharsets.UTF_8)
        ));
        String unredactedCompact = compactUnredOut.toString(StandardCharsets.UTF_8);
        for (String marker : headerCliMarkers) {
            assertTrue(unredactedCompact.contains(marker), "Compact CLI positive arrival failed: " + marker);
        }

        java.io.ByteArrayOutputStream compactRedOut = new java.io.ByteArrayOutputStream();
        errOut.reset();
        assertEquals(0, Main.run(
                new String[]{"jstack", "--max-bytes", "1600", dumpFile.toString()},
                new java.io.PrintStream(compactRedOut, true, StandardCharsets.UTF_8),
                new java.io.PrintStream(errOut, true, StandardCharsets.UTF_8)
        ));
        String redactedCompact = compactRedOut.toString(StandardCharsets.UTF_8);
        JstackReport compactReport = mapper.readValue(redactedCompact, JstackReport.class);
        assertTrue(compactReport.budgetExceeded());
        assertTrue(validator.validate(compactReport, 1600).isEmpty());
        for (String marker : allCliMarkers) {
            assertFalse(redactedCompact.contains(marker), "Compact CLI leaked cross-product marker: " + marker);
        }
        assertTrue(redactedCompact.contains("adjCliWs=ok"));
        assertTrue(redactedCompact.contains("adjAwsWs=ok"));
        assertTrue(redactedCompact.contains("adjCliPipe=ok"));
    }
}
