package com.imagunity.dicom.input;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;

/**
 * Réglages locaux de l'entrée DICOM : écoute et réception. Les sources admises, les AET appelés et les routes viennent
 * de la configuration centrale ({@link CentralInput}) ; sans elle, l'entrée refuse tout.
 *
 * @param bindAddress      adresse d'écoute ({@code null} ou vide : toutes les interfaces du réseau local)
 * @param port             port DICOM (11112 par convention)
 * @param storageDir       dossier de réception des instances
 * @param studyIdleTimeout délai sans nouvelle instance au-delà duquel une étude est considérée complète
 * @param minFreeSpace     espace disque minimal à conserver, en octets ; en dessous, les instances sont refusées
 */
public record DicomInputConfig(
        String bindAddress,
        int port,
        Path storageDir,
        Duration studyIdleTimeout,
        long minFreeSpace) {

    public DicomInputConfig {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Port DICOM invalide : " + port);
        }
        Objects.requireNonNull(storageDir, "storageDir");
        Objects.requireNonNull(studyIdleTimeout, "studyIdleTimeout");
        if (studyIdleTimeout.isNegative() || studyIdleTimeout.isZero()) {
            throw new IllegalArgumentException("Le délai d'inactivité d'une étude doit être positif");
        }
        if (minFreeSpace < 0) {
            throw new IllegalArgumentException("Espace disque minimal négatif : " + minFreeSpace);
        }
        bindAddress = bindAddress == null || bindAddress.isBlank() ? null : bindAddress.strip();
    }
}
