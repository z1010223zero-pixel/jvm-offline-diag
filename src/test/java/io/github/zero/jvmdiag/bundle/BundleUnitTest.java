package io.github.zero.jvmdiag.bundle;

import com.fasterxml.jackson.databind.node.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static io.github.zero.jvmdiag.bundle.BundleBlindTest.*;
import static org.junit.jupiter.api.Assertions.*;

class BundleUnitTest {
    private void rejects(Consumer<ObjectNode> mutation) throws Exception {
        var root = report(INCIDENT);
        mutation.accept(root);
        assertThrows(IllegalStateException.class, () -> BundleSemanticValidator.validate(JSON, root, 12288));
    }

    @Test void danglingAndCrossScopeReferences() throws Exception {
        rejects(r -> ((ArrayNode) r.at("/signals/0/evidence_ids")).add("ev-f9-1-1"));
        rejects(r -> ((ObjectNode) r.at("/reports/2/summary/top_self/0")).put("evidence_id", "ev-d1-t0"));
        rejects(r -> ((ObjectNode) r.at("/reports/0/evidence")).remove("ev-d1-t0"));
        rejects(r -> ((ArrayNode) r.at("/reports/0/evidence/ev-d1-t0/raw_line_range")).add(999));
    }

    @Test void inconsistentClaims() throws Exception {
        rejects(r -> ((ObjectNode) r.at("/reports/3/summary/top_classes/0")).put("class_name", "Unrelated"));
        rejects(r -> r.put("leak_confirmed", true));
        rejects(r -> r.withArray("confirmed_facts").addObject());
        rejects(r -> ((ObjectNode) r.get("comparability")).put("status", "UNVERIFIED"));
        rejects(r -> ((ObjectNode) r.at("/reports/2")).put("redacted", false));
        rejects(r -> ((ObjectNode) r.at("/reports/3/inputs/0")).put("source_file_id", "f0"));
    }

    @Test void compactSizeCannotBeForged() throws Exception {
        var root = report(INCIDENT + " --max-bytes 800");
        ((ObjectNode) root.get("truncation_summary")).put("actual_bytes", 1);
        assertThrows(IllegalStateException.class, () -> BundleSemanticValidator.validate(JSON, root, 800));
    }
}
