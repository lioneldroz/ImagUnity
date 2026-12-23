package com.imagunity.rules;

import java.util.Map;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.ElementDictionary;
import org.dcm4che3.data.VR;

/** En-tête DICOM fictif, saisi par le responsable pour essayer ses règles avant de les publier. */
public final class SampleHeader {

    private SampleHeader() {
    }

    /**
     * En-tête DICOM d'essai à partir de mots-clés : {@code Modality=CT} ; plusieurs valeurs séparées par {@code \}.
     *
     * @throws IllegalArgumentException si un mot-clé est inconnu, ou désigne un champ inutilisable,
     *                                  ou si une valeur n'est pas du type du champ (un nombre pour {@code Rows})
     */
    public static Attributes of(Map<String, String> fields) {
        Attributes dataset = new Attributes();
        fields.forEach((keyword, value) -> {
            int tag = DicomCondition.tagOf(keyword, "En-tête d'essai");
            DicomCondition.requireUsable(tag, keyword, "En-tête d'essai");
            VR vr = ElementDictionary.vrOf(tag, null);
            if (value == null || value.isEmpty()) {
                dataset.setNull(tag, vr);
                return;
            }
            try {
                dataset.setString(tag, vr, value.split("\\\\", -1));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("En-tête d'essai : valeur « " + value + " » invalide pour "
                        + keyword, e);
            }
        });
        return dataset;
    }
}
