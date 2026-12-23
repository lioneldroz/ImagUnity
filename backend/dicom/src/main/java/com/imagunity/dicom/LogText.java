package com.imagunity.dicom;

/** Textes venus du réseau, à écrire dans les journaux et les messages. */
public final class LogText {

    private LogText() {
    }

    /** AET venu du réseau, rendu sûr pour les journaux (pas de retour à la ligne ni de caractère de contrôle). */
    public static String printable(String aet) {
        if (aet == null) {
            return null;
        }
        String cleaned = aet.replaceAll("[^\\x20-\\x7E]", "?");
        return cleaned.length() > 64 ? cleaned.substring(0, 64) + "…" : cleaned;
    }
}
