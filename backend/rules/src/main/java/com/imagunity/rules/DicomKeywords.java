package com.imagunity.rules;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.dcm4che3.data.ElementDictionary;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.dcm4che3.util.TagUtils;

/** Mots-clés du dictionnaire DICOM ({@code Modality}, {@code SeriesDescription}…), sans tenir compte de la casse. */
final class DicomKeywords {

    /** Mot-clé en minuscules → étiquette. */
    private static final Map<String, Integer> TAGS = tags();
    /** Première étiquette d'un jeu de données ; avant : commandes réseau, en-tête de fichier, DICOMDIR. */
    private static final int FIRST_DATASET_TAG = 0x00080000;

    private DicomKeywords() {
    }

    private static Map<String, Integer> tags() {
        Map<String, Integer> tags = new HashMap<>();
        for (Field field : Tag.class.getFields()) { // uniquement des constantes
            if (field.getType() == int.class) {
                try {
                    tags.putIfAbsent(field.getName().toLowerCase(Locale.ROOT), field.getInt(null));
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
        return Map.copyOf(tags);
    }

    /**
     * Étiquette d'un mot-clé.
     *
     * @param context début du message d'erreur, par exemple « Route sortante scanner »
     * @throws IllegalArgumentException si le mot-clé est inconnu
     */
    static int tagOf(String keyword, String context) {
        Integer tag = keyword == null ? null : TAGS.get(keyword.strip().toLowerCase(Locale.ROOT));
        if (tag == null) {
            throw new IllegalArgumentException(context + " : mot-clé DICOM inconnu « " + keyword
                    + " » (par exemple Modality, InstitutionName, SeriesDescription)");
        }
        return tag;
    }

    /**
     * Refuse un champ que la box ne trouve pas, ou ne sait pas comparer, dans l'en-tête qu'elle évalue : en-tête de
     * fichier et commandes réseau (groupes avant 0008, comme {@code TransferSyntaxUID}), séquences, et données
     * binaires, dont les pixels.
     */
    static void requireUsable(int tag, String keyword, String context) {
        VR vr = ElementDictionary.vrOf(tag, null);
        String kind = Integer.compareUnsigned(tag, FIRST_DATASET_TAG) < 0 || TagUtils.isItem(tag)
                ? "hors du jeu de données" : vr == VR.SQ ? "séquence" : vr.isInlineBinary() ? "données binaires" : null;
        if (kind != null) {
            throw new IllegalArgumentException(context + " : champ " + keyword + " inutilisable (" + kind
                    + ") : la box ne sait pas l'évaluer");
        }
    }
}
