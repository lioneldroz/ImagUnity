package com.imagunity.config.directory;

import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuration centralisée ({@code imagunity.central-configuration.*},
 * docs/reference/configuration-centralisee.md) : priorités et bloc DICOM publiés par le service d'annuaire, signés par
 * le responsable, toujours appliqués.
 *
 * @param file document appliqué, gardé pour le redémarrage
 */
@ConfigurationProperties("imagunity.central-configuration")
public record CentralConfigurationProperties(
        @DefaultValue("./data/configuration-centrale.json") Path file) {
}
