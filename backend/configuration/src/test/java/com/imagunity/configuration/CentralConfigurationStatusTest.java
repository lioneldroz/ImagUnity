package com.imagunity.configuration;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Vue de la configuration centralisée appliquée, pour la console. */
class CentralConfigurationStatusTest {

    @Test
    void shorterViewsHaveNoDevicesAndAnEmptyDicomList() {
        CentralConfigurationStatus.View none = CentralConfigurationStatus.View.disabled();
        assertThat(none.enabled()).isFalse();
        assertThat(none.sequence()).isZero();
        assertThat(none.dicom()).isEmpty();
        assertThat(none.devices()).isNull();

        CentralConfigurationStatus.View applied = new CentralConfigurationStatus.View(true, 4, null, "responsable",
                null, null, true, false, List.of(), 0, null, null, null, List.of("urgences"), null);
        assertThat(applied.dicom()).as("liste absente : vide").isEmpty();
        assertThat(applied.devices()).isNull();
        assertThat(applied.groups()).containsExactly("urgences");
    }
}
