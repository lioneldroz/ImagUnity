package com.imagunity.api.box;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.configuration.CentralConfigurationStatus;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Configuration centralisée appliquée, en lecture seule. */
class CentralConfigurationControllerTest {

    @Test
    void showsTheAppliedVersion() {
        Instant at = Instant.parse("2026-11-13T10:00:00Z");
        CentralConfigurationStatus.View applied = new CentralConfigurationStatus.View(7, at, "responsable",
                "thorax d'abord", at, true, true, List.of("chu → box-b"), 8, "mot-clé inconnu", at, null,
                List.of("imagerie-nord"), null, null);
        assertThat(new CentralConfigurationController(() -> applied).configuration()).isEqualTo(applied);
    }
}
