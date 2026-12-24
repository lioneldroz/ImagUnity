package com.imagunity.directory;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.crypto.HybridKeyPair;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** État des appareils d'un site, porté par le compte rendu signé de la box. */
class NodeCheckTest {

    private static final Instant NOW = Instant.parse("2026-11-17T10:00:00Z");

    @Test
    void theStateFollowsTheChecksAndNotTheirDates() {
        NodeCheck ok = new NodeCheck("pacs", NOW, null, null, null, null);
        NodeCheck failed = new NodeCheck("pacs", NOW, "x".repeat(300), null, null, null);
        NodeCheck source = new NodeCheck("ct", null, null, NOW, NOW, "10.0.0.9");

        assertThat(ok.echoOk()).isTrue();
        assertThat(ok.echoOkAt()).isEqualTo(NOW);
        assertThat(ok.state()).isEqualTo("pacs:ok:-:-")
                .isEqualTo(new NodeCheck("pacs", NOW.plusSeconds(60), null, null, null, null).state());
        assertThat(failed.echoOk()).isFalse();
        assertThat(failed.echoOkAt()).isNull();
        assertThat(failed.echoError()).hasSize(200);
        assertThat(failed.state()).isEqualTo("pacs:ko:-:-");
        assertThat(source.echoOk()).as("pas une destination").isFalse();
        assertThat(source.state()).isEqualTo("ct:-:r:x");
    }

    @Test
    void theSignedReportCarriesTheStateAndTheAnsweredRequest() {
        HybridKeyPair box = HybridKeyPair.generate();
        UUID boxId = UUID.randomUUID();
        List<NodeCheck> checks = List.of(new NodeCheck("pacs", NOW, null, null, null, null));

        ConfigurationReport read = ConfigurationReport.verify(ConfigurationReport.of(boxId, 3, NOW, 0, null, NOW)
                .withNodes(checks).withAnswered("d".repeat(70)).sign(box), id -> Optional.of(box.publicKey()));

        assertThat(read.nodes()).isEqualTo(checks);
        assertThat(read.answered()).hasSize(64);
        assertThat(read.applied()).isEqualTo(3);
    }
}
