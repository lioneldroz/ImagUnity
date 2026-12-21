package com.imagunity.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.dicom.DicomRestorer;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** Câblage de la restitution, sans contexte Spring. */
class OrchestrationConfigurationTest {

    @Test
    void formerLocalRestoreSettingsAreReportedAsIgnored() {
        assertThat(OrchestrationConfiguration.leftoverRestoreSettings(new MockEnvironment())).isEmpty();
        assertThat(OrchestrationConfiguration.leftoverRestoreSettings(new MockEnvironment()
                .withProperty("IMAGUNITY_PACS_HOST", " "))).as("vide : rien à retirer").isEmpty();

        MockEnvironment former = new MockEnvironment()
                .withProperty("IMAGUNITY_PACS_HOST", "192.168.1.10")
                .withProperty("IMAGUNITY_BOX_AET", "IMAGUNITY_A")
                .withProperty("imagunity.restore.pacs-aet", "PACS_SITE_A");

        assertThat(OrchestrationConfiguration.leftoverRestoreSettings(former))
                .containsExactly("IMAGUNITY_PACS_HOST", "IMAGUNITY_BOX_AET", "imagunity.restore.pacs-aet");
        assertThat(new OrchestrationConfiguration().studyRestorer(former))
                .as("ignorés : restitution par la configuration centrale").isInstanceOf(DicomRestorer.class);
    }
}
