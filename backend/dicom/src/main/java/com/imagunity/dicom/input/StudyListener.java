package com.imagunity.dicom.input;

import com.imagunity.domain.exam.ReceivedStudy;
import java.util.concurrent.CompletionStage;

/** Reçoit les études complètes, prêtes à être empaquetées. */
@FunctionalInterface
public interface StudyListener {

    /**
     * Appelé une fois par étude complète. Les fichiers restent dans le dossier de réception :
     * c'est au consommateur de les déplacer ou de les supprimer une fois pris en charge.
     *
     * <p>Livraison « au moins une fois » : après un redémarrage, une étude encore présente
     * dans le dossier de réception est signalée à nouveau.
     *
     * @return fin de la prise en charge ; en échec (ou exception levée ici), l'étude n'est pas prise en charge : ses
     *         fichiers encore présents sont signalés à nouveau après le délai d'inactivité
     */
    CompletionStage<?> studyReceived(ReceivedStudy study);
}
