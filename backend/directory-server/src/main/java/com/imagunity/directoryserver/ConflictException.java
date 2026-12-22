package com.imagunity.directoryserver;

/** Dépôt refusé : retour en arrière, autre document sous le même numéro, ou demande qui n'a plus lieu d'être. */
public final class ConflictException extends RuntimeException {

    public ConflictException(String message) {
        super(message);
    }
}
