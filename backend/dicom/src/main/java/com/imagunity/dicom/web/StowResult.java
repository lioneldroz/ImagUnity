package com.imagunity.dicom.web;

import java.util.ArrayList;
import java.util.List;
import org.dcm4che3.data.Tag;
import org.dcm4che3.net.Status;
import org.dcm4che3.util.TagUtils;

/**
 * Sort des instances d'une requête STOW-RS, et la réponse qui en découle (PS3.18 § 10.5.3) : code HTTP et corps DICOM
 * JSON. Le JSON est écrit directement : il ne contient que des UID déjà validés et des nombres.
 */
final class StowResult {

    private static final String FAILED_SOP_SEQUENCE = TagUtils.toHexString(Tag.FailedSOPSequence);
    private static final String REFERENCED_SOP_SEQUENCE = TagUtils.toHexString(Tag.ReferencedSOPSequence);
    private static final String REFERENCED_SOP_CLASS_UID = TagUtils.toHexString(Tag.ReferencedSOPClassUID);
    private static final String REFERENCED_SOP_INSTANCE_UID = TagUtils.toHexString(Tag.ReferencedSOPInstanceUID);
    private static final String FAILURE_REASON = TagUtils.toHexString(Tag.FailureReason);

    /** Éléments DICOM JSON des instances acceptées, puis refusées. */
    private final List<String> accepted = new ArrayList<>();
    private final List<String> refused = new ArrayList<>();
    /** Une instance au moins a manqué de ressources (disque plein, démarrage) : à réessayer. */
    private boolean outOfResources;

    void accepted(String sopClassUid, String sopInstanceUid) {
        accepted.add(item(sopClassUid, sopInstanceUid, null));
    }

    /** Instance refusée : classe et instance SOP si elles ont pu être lues (sinon {@code null}), et la cause. */
    void refused(String sopClassUid, String sopInstanceUid, int failureReason) {
        refused.add(item(sopClassUid, sopInstanceUid, failureReason));
        outOfResources |= failureReason == Status.OutOfResources;
    }

    /** Vrai si aucune instance n'a été trouvée dans la requête. */
    boolean isEmpty() {
        return accepted.isEmpty() && refused.isEmpty();
    }

    int acceptedCount() {
        return accepted.size();
    }

    int refusedCount() {
        return refused.size();
    }

    /** Code HTTP : 200 tout accepté, 202 en partie, 409 rien, ou 503 si l'une au moins est à réessayer. */
    int httpStatus() {
        if (!accepted.isEmpty()) {
            return refused.isEmpty() ? 200 : 202;
        }
        return outOfResources ? 503 : 409;
    }

    /** Corps DICOM JSON : séquence des instances refusées, puis celle des instances acceptées, si non vides. */
    String json() {
        List<String> sequences = new ArrayList<>();
        if (!refused.isEmpty()) {
            sequences.add(element(FAILED_SOP_SEQUENCE, "SQ", String.join(",", refused)));
        }
        if (!accepted.isEmpty()) {
            sequences.add(element(REFERENCED_SOP_SEQUENCE, "SQ", String.join(",", accepted)));
        }
        return "{" + String.join(",", sequences) + "}";
    }

    private static String item(String sopClassUid, String sopInstanceUid, Integer failureReason) {
        List<String> fields = new ArrayList<>();
        if (sopClassUid != null) {
            fields.add(element(REFERENCED_SOP_CLASS_UID, "UI", "\"" + sopClassUid + "\""));
        }
        if (sopInstanceUid != null) {
            fields.add(element(REFERENCED_SOP_INSTANCE_UID, "UI", "\"" + sopInstanceUid + "\""));
        }
        if (failureReason != null) {
            fields.add(element(FAILURE_REASON, "US", failureReason.toString()));
        }
        return "{" + String.join(",", fields) + "}";
    }

    /** Élément DICOM JSON : {@code "ggggeeee":{"vr":"VR","Value":[valeurs]}}. */
    private static String element(String tag, String vr, String values) {
        return "\"" + tag + "\":{\"vr\":\"" + vr + "\",\"Value\":[" + values + "]}";
    }
}
