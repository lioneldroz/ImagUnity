package com.imagunity.config.dicom;

import com.imagunity.dicom.input.DicomInputConfig;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

/**
 * Réglages locaux de l'entrée DICOM ({@code imagunity.dicom.*}) : écoute et réception. Émetteurs, AET appelés et
 * routes viennent de la configuration centrale ; sans elle, l'entrée refuse tout.
 *
 * @param enabled          ouvre l'entrée DICOM au démarrage
 * @param bindAddress      adresse d'écoute (vide : toutes les interfaces)
 * @param port             port DICOM
 * @param storageDir       dossier de réception
 * @param studyIdleTimeout délai d'inactivité au-delà duquel une étude est complète
 * @param minFreeSpace     espace disque minimal à conserver
 */
@ConfigurationProperties("imagunity.dicom")
public record DicomProperties(
        @DefaultValue("true") boolean enabled,
        String bindAddress,
        @DefaultValue("11112") int port,
        @DefaultValue("./data/incoming") Path storageDir,
        @DefaultValue("30s") Duration studyIdleTimeout,
        @DefaultValue("1GB") DataSize minFreeSpace) {

    DicomInputConfig toConfig() {
        return new DicomInputConfig(bindAddress, port, storageDir, studyIdleTimeout, minFreeSpace.toBytes());
    }
}
