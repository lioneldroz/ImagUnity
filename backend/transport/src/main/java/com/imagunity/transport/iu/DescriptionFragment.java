package com.imagunity.transport.iu;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Fragment de la description d'un fichier, dans un message {@code iu.file} : une longue description est coupée pour
 * tenir dans des messages de taille limitée.
 *
 * @param transferId transfert décrit
 * @param part       rang du fragment
 * @param parts      nombre de fragments
 * @param data       morceau de la description (JSON)
 */
record DescriptionFragment(String transferId, int part, int parts, String data) {

    /** Taille d'un fragment envoyé : un message signé et chiffré reste sous 64 Kio. */
    static final int SIZE = 20_000;
    static final int MAX_PARTS = 2_000;
    /** Taille maximale des données d'un fragment reçu (les box en envoient de {@link #SIZE} caractères). */
    static final int MAX_DATA = 64 * 1024;
    private static final Pattern TRANSFER_ID = Pattern.compile("[A-Za-z0-9_-]{22}");

    /** Nombre de fragments d'une description de cette longueur. */
    static int count(int length, int size) {
        return (length + size - 1) / size;
    }

    /** Coupe une description en fragments d'au plus {@code size} caractères, dans l'ordre. */
    static List<DescriptionFragment> split(String transferId, String description, int size) {
        int parts = count(description.length(), size);
        List<DescriptionFragment> fragments = new ArrayList<>(parts);
        for (int i = 0; i < parts; i++) {
            fragments.add(new DescriptionFragment(transferId, i, parts,
                    description.substring(i * size, Math.min(description.length(), (i + 1) * size))));
        }
        return fragments;
    }

    /** Vrai si un fragment reçu respecte les limites ; sinon, il est à écarter. */
    boolean valid() {
        return transferId != null && TRANSFER_ID.matcher(transferId).matches() && data != null
                && data.length() <= MAX_DATA && parts >= 1 && parts <= MAX_PARTS && part >= 0 && part < parts;
    }
}
