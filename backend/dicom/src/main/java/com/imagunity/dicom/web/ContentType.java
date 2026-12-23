package com.imagunity.dicom.web;

import java.util.ArrayList;
import java.util.List;

/**
 * Type de contenu HTTP ou MIME, par exemple {@code multipart/related; type="application/dicom"; boundary=abc}.
 *
 * @param value valeur de l'en-tête {@code Content-Type}, ou {@code null} s'il est absent
 */
record ContentType(String value) {

    /** Vrai pour ce type, sans tenir compte de la casse ni des paramètres ; faux si l'en-tête est absent. */
    boolean is(String mediaType) {
        return value != null && splitOutsideQuotes(value).getFirst().strip().equalsIgnoreCase(mediaType);
    }

    /**
     * Paramètre, par exemple {@code boundary}, sans ses guillemets ; {@code null} s'il est absent. Les valeurs entre
     * guillemets peuvent contenir {@code ;} et {@code =} (RFC 9110, {@code quoted-string}) : elles ne sont pas
     * découpées.
     */
    String parameter(String name) {
        if (value == null) {
            return null;
        }
        for (String part : splitOutsideQuotes(value)) {
            int eq = part.indexOf('=');
            if (eq > 0 && part.substring(0, eq).strip().equalsIgnoreCase(name)) {
                return unquote(part.substring(eq + 1).strip());
            }
        }
        return null;
    }

    /** Découpe sur {@code ;} hors des chaînes entre guillemets, où {@code \} échappe le caractère suivant. */
    private static List<String> splitOutsideQuotes(String value) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (quoted && c == '\\' && i + 1 < value.length()) {
                current.append(c).append(value.charAt(++i));
            } else if (c == ';' && !quoted) {
                parts.add(current.toString());
                current.setLength(0);
            } else {
                if (c == '"') {
                    quoted = !quoted;
                }
                current.append(c);
            }
        }
        parts.add(current.toString());
        return parts;
    }

    /** Valeur sans ses guillemets ni ses échappements ; telle quelle si elle n'est pas entre guillemets. */
    private static String unquote(String value) {
        if (value.length() < 2 || !value.startsWith("\"") || !value.endsWith("\"")) {
            return value;
        }
        StringBuilder unquoted = new StringBuilder();
        for (int i = 1; i < value.length() - 1; i++) {
            char c = value.charAt(i);
            if (c == '\\' && i + 1 < value.length() - 1) {
                c = value.charAt(++i);
            }
            unquoted.append(c);
        }
        return unquoted.toString();
    }
}
