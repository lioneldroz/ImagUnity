package com.imagunity.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.dcm4che3.data.Tag;
import org.junit.jupiter.api.Test;

/** Règles de la configuration centralisée : compilation et essai sur un en-tête synthétique. */
class RuleSetTest {

    private static final List<RuleSet.Spec> PRIORITY = List.of(
            new RuleSet.Spec("thorax", 1, Map.of("Modality", "CT", "SeriesDescription", "*THORAX*"), null),
            new RuleSet.Spec("localisateurs", 9, null, Map.of("ImageType", "*LOCALIZER*")));

    @Test
    void rulesAreCompiledAndTriedOnASyntheticHeader() {
        RuleSet rules = RuleSet.compile(4, PRIORITY);
        assertThat(rules.priority().defaultPriority()).isEqualTo(4);
        assertThat(rules.trial(RuleSet.dataset(Map.of("Modality", "CT", "SeriesDescription", "THORAX 1.25"))))
                .isEqualTo(new RuleSet.Trial(1, "thorax"));
        assertThat(rules.trial(RuleSet.dataset(Map.of("ImageType", "ORIGINAL\\PRIMARY\\LOCALIZER"))))
                .isEqualTo(new RuleSet.Trial(9, "localisateurs"));
        assertThat(rules.trial(RuleSet.dataset(Map.of("Modality", "MR")))).as("par défaut")
                .isEqualTo(new RuleSet.Trial(4, null));

        RuleSet none = RuleSet.compile(null, null);
        assertThat(none.priority()).isNull();
        assertThat(none.trial(RuleSet.dataset(Map.of()))).isEqualTo(new RuleSet.Trial(0, null));
        assertThat(RuleSet.compile(null, List.of()).priority().defaultPriority()).isEqualTo(5);
    }

    @Test
    void invalidRulesAreRefusedWithTheReason() {
        assertThatThrownBy(() -> RuleSet.compile(null, List.of(new RuleSet.Spec("x", null, null, null))))
                .hasMessageContaining("sans priorité");
        assertThatThrownBy(() -> RuleSet.compile(null, List.of(new RuleSet.Spec("x", 1, Map.of("Modalite", "CT"),
                null)))).hasMessageContaining("inconnu");
        assertThatThrownBy(() -> RuleSet.dataset(Map.of("Inconnu", "x"))).hasMessageContaining("inconnu");
        assertThatThrownBy(() -> RuleSet.dataset(Map.of("ReferencedSeriesSequence", "x")))
                .hasMessageContaining("séquence");
        assertThatThrownBy(() -> RuleSet.dataset(Map.of("TransferSyntaxUID", "1.2.840.10008.1.2")))
                .as("l'essai annoncerait une règle qui n'agit jamais sur la box").hasMessageContaining("inutilisable");
        assertThat(RuleSet.dataset(java.util.Collections.singletonMap("PatientID", null)).getString(
                Tag.PatientID)).isNull();
    }

    @Test
    void aTrialValueOfTheWrongTypeIsRefusedWithTheFieldName() {
        assertThatThrownBy(() -> RuleSet.dataset(Map.of("Rows", "abc"))).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Rows").hasMessageContaining("« abc »");
        assertThatThrownBy(() -> RuleSet.dataset(Map.of("DiffusionBValue", "1000\\x")))
                .hasMessageContaining("DiffusionBValue");
        assertThat(RuleSet.dataset(Map.of("Rows", "512")).getInt(Tag.Rows, 0)).isEqualTo(512);
        assertThat(RuleSet.dataset(Map.of("Rows", "")).getString(Tag.Rows)).as("champ vide").isNull();
    }
}
