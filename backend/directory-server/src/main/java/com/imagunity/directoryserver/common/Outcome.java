package com.imagunity.directoryserver.common;

/** Résultat d'un dépôt accepté. */
public enum Outcome {
    /** Nouveau document publié. */
    PUBLISHED,
    /** Document déjà publié à l'identique. */
    UNCHANGED
}
