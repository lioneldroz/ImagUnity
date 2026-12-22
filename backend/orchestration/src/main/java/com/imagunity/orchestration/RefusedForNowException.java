package com.imagunity.orchestration;

/**
 * Partenaire refusé pour un moment : pas encore vérifié, ou annuaire à relire. Rendue au transport, elle lui fait
 * remettre plus tard le message ou le fichier. Sans pile d'appels : elle se répète à chaque essai.
 */
final class RefusedForNowException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    RefusedForNowException(String reason) {
        super(reason, null, false, false);
    }
}
