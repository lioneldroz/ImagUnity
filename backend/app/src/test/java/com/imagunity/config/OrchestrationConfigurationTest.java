package com.imagunity.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.dicom.restore.DicomRestorer;
import java.time.Clock;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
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

    @Test
    void formerLocalPrioritySettingsAreReportedAsIgnored() {
        assertThat(OrchestrationConfiguration.leftoverPrioritySettings(new MockEnvironment())).isEmpty();

        var environment = new StandardEnvironment();
        String variables = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;
        environment.getPropertySources().replace(variables, new SystemEnvironmentPropertySource(variables, Map.of(
                        "IMAGUNITY_PRIORITY_DEFAULT", "4",
                        "IMAGUNITY_PRIORITY_FILE", "/etc/imagunity/priorite.json",
                        "IMAGUNITY_PRIORITY_RULES_0_NAME", "thorax",
                        "IMAGUNITY_PRIORITY_RULES_0_PRIORITY", "1")));
        ConfigurationPropertySources.attach(environment);

        assertThat(OrchestrationConfiguration.leftoverPrioritySettings(environment)).containsExactly(
                "IMAGUNITY_PRIORITY_DEFAULT", "imagunity.priority.file", "imagunity.priority.rules");
        assertThat(new OrchestrationConfiguration().seriesPriority(Clock.systemUTC(), environment)
                .snapshot().source()).as("ignorés : aucune règle tant que la configuration centrale n'en fixe pas")
                .isEqualTo("aucune règle centrale");
    }
}
