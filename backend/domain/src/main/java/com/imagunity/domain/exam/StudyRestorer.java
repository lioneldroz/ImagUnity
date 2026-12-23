package com.imagunity.domain.exam;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

/**
 * Restitution d'une étude reçue au PACS local (port ; implémenté par le module dicom).
 *
 * <p>L'implémentation doit valider chaque instance avant tout envoi : les fichiers viennent d'un
 * partenaire et ne doivent pas pouvoir exploiter une faille du PACS local.
 */
public interface StudyRestorer {

    /**
     * Instance à restituer, avec les identifiants attendus d'après le manifeste du paquet.
     *
     * @param seriesInstanceUid série attendue
     * @param sopInstanceUid    instance attendue
     * @param file              fichier DICOM (Part 10) extrait du paquet
     */
    record Instance(String seriesInstanceUid, String sopInstanceUid, Path file) {
    }

    /**
     * Valide puis transmet toutes les instances de l'étude au PACS local. Appelable de plusieurs fils : un même PACS ne
     * reçoit qu'une étude à la fois.
     *
     * @param origin box émettrice, dont peuvent dépendre les routes entrantes de la configuration centralisée ;
     *               {@code null} si elle n'est pas connue
     * @throws PacsBusyException si un PACS reçoit déjà une autre étude : rien n'est envoyé
     * @throws PacsUnavailableException si un PACS est injoignable ou ne répond plus : à réessayer plus tard
     * @throws IOException si une instance est invalide ou si le PACS la refuse ; aucune instance n'est envoyée si la
     *                     validation échoue
     */
    void restore(UUID origin, String studyInstanceUid, List<Instance> instances) throws IOException;

    /**
     * Vrai s'il vaut la peine de réessayer : ce PACS répond de nouveau, ou n'est plus une destination.
     *
     * @param pacs PACS en cause, d'après {@link PacsUnavailableException#pacs()}
     */
    default boolean reachable(String pacs) {
        return true;
    }
}
