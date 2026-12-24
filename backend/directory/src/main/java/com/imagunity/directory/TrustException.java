package com.imagunity.directory;

/**
 * Pièce à laquelle on ne peut pas se fier : signature fausse, clé altérée, autre organisation, retour en arrière, format
 * illisible, annuaire qui ne répond pas… Commune à la cryptographie et à l'annuaire : un refus se traite de la même façon
 * d'où qu'il vienne, et aucun ne peut échapper à qui les intercepte.
 */
public class TrustException extends RuntimeException {

    public TrustException(String message) {
        super(message);
    }

    public TrustException(String message, Throwable cause) {
        super(message, cause);
    }
}
