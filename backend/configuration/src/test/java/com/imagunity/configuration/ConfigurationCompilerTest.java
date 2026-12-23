package com.imagunity.configuration;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.directory.CentralConfiguration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Filtres sans l'effet attendu : refusés avant une publication, mais toujours compilés par une box. */
class ConfigurationCompilerTest {

    private static final Map<String, String> VALID = Map.of("Modality", "!MR|CT");
    private static final Map<String, String> MISPLACED = Map.of("Modality", "!MR|!CT");

    private static CentralConfiguration configuration(Map<String, String> priority, Map<String, String> outgoing,
                                                      Map<String, String> incoming) {
        String box = UUID.randomUUID().toString();
        return CentralConfiguration.draft("chu-exemple", CentralConfiguration.Target.everyone(), 1, Instant.now(), null,
                null, new CentralConfiguration.Priority(5, List.of(
                        new CentralConfiguration.Rule("regle", 1, priority, null, null))), null,
                new CentralConfiguration.Dicom("IMAGUNITY",
                        List.of(new CentralConfiguration.Node("pacs", "PACS", "10.0.0.1", 104, true, true)),
                        List.of(new CentralConfiguration.Route("sortie", List.of(), null, null, outgoing,
                                List.of(box))),
                        List.of(new CentralConfiguration.Route("entree", List.of(), null, incoming, null,
                                List.of("pacs")))));
    }

    private static void assertRefused(CentralConfiguration configuration, String rule) {
        assertThatThrownBy(() -> ConfigurationCompiler.requireEffectiveFilters(configuration))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(rule);
        assertThatCode(() -> ConfigurationCompiler.compile(configuration)).doesNotThrowAnyException();
    }

    @Test
    void everyFilterIsCheckedAndTheRuleIsNamed() {
        assertRefused(configuration(MISPLACED, VALID, VALID), "Règle de priorité regle");
        assertRefused(configuration(VALID, MISPLACED, VALID), "Route sortante sortie");
        assertRefused(configuration(VALID, VALID, MISPLACED), "Route entrante entree");
        assertThatCode(() -> ConfigurationCompiler.requireEffectiveFilters(configuration(VALID, VALID, VALID)))
                .doesNotThrowAnyException();
    }

    @Test
    void aDocumentWithoutPriorityOrRoutesHasNoFilterToCheck() {
        CentralConfiguration.Dicom dicom = new CentralConfiguration.Dicom("IMAGUNITY", List.of(), List.of(), List.of());
        assertThatCode(() -> ConfigurationCompiler.requireEffectiveFilters(CentralConfiguration.draft("chu-exemple",
                CentralConfiguration.Target.everyone(), 1, Instant.now(), null, null, null, null, dicom)))
                .doesNotThrowAnyException();
    }
}
