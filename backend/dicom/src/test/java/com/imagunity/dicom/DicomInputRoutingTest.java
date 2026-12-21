package com.imagunity.dicom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.rules.RoutingRule;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Routage par règles dans la configuration de l'entrée DICOM. */
class DicomInputRoutingTest {

    @Test
    void configurationChecksTheRoutingDestination() {
        RoutingRule ct = new RoutingRule("ct", Map.of("Modality", "CT"), List.of("box-b"));
        RoutingRule all = new RoutingRule("reste", Map.of(), List.of("box-c"));
        DicomInputConfig config = new DicomInputConfig(null, 11112, Set.of("A"), Map.of("IU_TO_B", "box-b"), Path.of("x"),
                Duration.ofSeconds(1), 0, " IU_AUTO ", List.of(ct, all));

        assertThat(config.routingAet()).as("sans les espaces").isEqualTo("IU_AUTO");
        assertThat(config.destinationFor("IU_AUTO")).as("partenaire choisi par les règles, pas fixé").isEmpty();
        assertThat(config.isKnownCalledAet("IU_TO_B")).isTrue();
        assertThat(config.isKnownCalledAet("IU_AUTO ")).isTrue();
        assertThat(config.isKnownCalledAet("IU_TO_Z")).isFalse();
        assertThat(config.rules()).as("dans l'ordre : la première qui correspond s'applique").containsExactly(ct, all);

        assertThatThrownBy(() -> new DicomInputConfig(null, 11112, Set.of(), Map.of("IU_AUTO", "box-b"), Path.of("x"),
                Duration.ofSeconds(1), 0, "IU_AUTO", List.of(ct))).hasMessageContaining("à la fois");
        assertThatThrownBy(() -> new DicomInputConfig(null, 11112, Set.of(), Map.of(), Path.of("x"),
                Duration.ofSeconds(1), 0, "IU_AUTO", List.of())).hasMessageContaining("sans règle");
        assertThatThrownBy(() -> new DicomInputConfig(null, 11112, Set.of(), Map.of(), Path.of("x"),
                Duration.ofSeconds(1), 0, null, List.of(ct))).hasMessageContaining("routing-aet");
        assertThatThrownBy(() -> new DicomInputConfig(null, 11112, Set.of(), Map.of(), Path.of("x"),
                Duration.ofSeconds(1), 0, "IU AUTO", List.of(ct))).hasMessageContaining("routage invalide");
        assertThatThrownBy(() -> new DicomInputConfig(null, 11112, Set.of(), Map.of(), Path.of("x"),
                Duration.ofSeconds(1), 0, "IU_AUTO", List.of(ct, ct))).hasMessageContaining("même nom : ct");
        assertThatThrownBy(() -> new DicomInputConfig(null, 11112, Set.of(), Map.of("IU_TO_B", "box b"),
                Path.of("x"), Duration.ofSeconds(1), 0)).hasMessageContaining("partenaire invalide");
        assertThat(new DicomInputConfig(null, 11112, Set.of(), Map.of(), Path.of("x"), Duration.ofSeconds(1), 0, " ",
                null).routingAet()).isNull();
    }
}
