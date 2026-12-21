package com.imagunity.directory;

import java.util.Locale;

/**
 * Code recopié à la main par une personne (empreinte courte, code d'enrôlement) : tirets, espaces et casse ne
 * comptent pas.
 */
final class TypedCode {

    private TypedCode() {
    }

    /** Code sans tirets ni espaces, en majuscules ; vide pour {@code null}. */
    static String compact(String code) {
        return code == null ? "" : code.replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT);
    }
}
