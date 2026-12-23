package com.imagunity.domain.transfer;

import java.time.LocalTime;
import java.util.Objects;

/**
 * Conservation de l'historique des transferts terminés.
 *
 * @param keepDays jours de conservation après la dernière mise à jour du transfert
 * @param purgeAt  heure de la purge quotidienne, heure locale de la box
 */
public record HistoryPolicy(int keepDays, LocalTime purgeAt) {

    /** Un an, purge à 3 h : ce qui vaut sans autre décision du responsable. */
    public static final HistoryPolicy DEFAULT = new HistoryPolicy(365, LocalTime.of(3, 0));

    public HistoryPolicy {
        if (keepDays < 1) {
            throw new IllegalArgumentException("Conservation d'au moins un jour : " + keepDays);
        }
        Objects.requireNonNull(purgeAt, "purgeAt");
    }
}
