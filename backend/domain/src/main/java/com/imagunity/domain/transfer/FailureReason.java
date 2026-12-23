package com.imagunity.domain.transfer;

/** Cause d'un échec, telle qu'un transfert (envoyé ou reçu) la garde. */
public final class FailureReason {

    /** La colonne de la base en admet le double : trop long, un motif empêcherait d'enregistrer l'échec. */
    private static final int MAX_LENGTH = 1000;

    private FailureReason() {
    }

    /** Motif de longueur bornée, sans couper un caractère en son milieu ; {@code null} s'il n'y en a pas. */
    public static String bounded(String reason) {
        if (reason == null || reason.length() <= MAX_LENGTH) {
            return reason;
        }
        int end = Character.isHighSurrogate(reason.charAt(MAX_LENGTH - 1)) ? MAX_LENGTH - 1 : MAX_LENGTH;
        return reason.substring(0, end) + "…";
    }
}
