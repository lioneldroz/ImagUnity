package com.imagunity.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Collections;
import java.util.Map;
import org.dcm4che3.data.Tag;
import org.junit.jupiter.api.Test;

/** En-tête fictif : champs admis, valeurs multiples ou vides, erreurs expliquées. */
class SampleHeaderTest {

    @Test
    void severalValuesAreSeparatedByABackslash() {
        assertThat(SampleHeader.of(Map.of("ImageType", "ORIGINAL\\PRIMARY\\LOCALIZER")).getStrings(Tag.ImageType))
                .containsExactly("ORIGINAL", "PRIMARY", "LOCALIZER");
    }

    @Test
    void aFieldTheBoxCannotEvaluateIsRefused() {
        assertThatThrownBy(() -> SampleHeader.of(Map.of("Inconnu", "x"))).hasMessageContaining("inconnu");
        assertThatThrownBy(() -> SampleHeader.of(Map.of("ReferencedSeriesSequence", "x")))
                .hasMessageContaining("séquence");
        assertThatThrownBy(() -> SampleHeader.of(Map.of("TransferSyntaxUID", "1.2.840.10008.1.2")))
                .as("l'essai annoncerait une règle qui n'agit jamais sur la box").hasMessageContaining("inutilisable");
        assertThat(SampleHeader.of(Collections.singletonMap("PatientID", null)).getString(
                Tag.PatientID)).isNull();
    }

    @Test
    void aTrialValueOfTheWrongTypeIsRefusedWithTheFieldName() {
        assertThatThrownBy(() -> SampleHeader.of(Map.of("Rows", "abc"))).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Rows").hasMessageContaining("« abc »");
        assertThatThrownBy(() -> SampleHeader.of(Map.of("DiffusionBValue", "1000\\x")))
                .hasMessageContaining("DiffusionBValue");
        assertThat(SampleHeader.of(Map.of("Rows", "512")).getInt(Tag.Rows, 0)).isEqualTo(512);
        assertThat(SampleHeader.of(Map.of("Rows", "")).getString(Tag.Rows)).as("champ vide").isNull();
    }
}
