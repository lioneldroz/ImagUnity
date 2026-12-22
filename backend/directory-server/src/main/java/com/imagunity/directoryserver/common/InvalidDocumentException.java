package com.imagunity.directoryserver.common;

/** Dépôt refusé : document illisible, mal signé, d'une autre organisation, ou hors limites. */
public final class InvalidDocumentException extends RuntimeException {

    public InvalidDocumentException(String message) {
        super(message);
    }
}
