package com.imagunity.dicom;

import com.imagunity.domain.exam.DicomUids;
import java.io.IOException;
import java.io.InputStream;
import java.lang.System.Logger.Level;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.dcm4che3.data.Tag;
import org.dcm4che3.net.Status;
import org.dcm4che3.util.TagUtils;

/**
 * Réception STOW-RS (DICOMweb, PS3.18 § 10.5) : dépôt d'instances par HTTP, en plus du C-STORE.
 *
 * <p>La requête porte des instances au format DICOM Part 10, en {@code multipart/related;
 * type="application/dicom"}. Chacune suit le même chemin qu'une instance reçue par C-STORE : contrôles, routage (routes
 * sortantes de la configuration centralisée), rattachement à son étude. La destination DICOM est désignée par l'URL
 * ({@code /dicomweb/<AET>/studies}).
 *
 * <p>Réponse : DICOM JSON avec les instances acceptées (Referenced SOP Sequence) et refusées (Failed SOP Sequence,
 * avec la cause) ; code HTTP 200 si tout est accepté, 202 si une partie seulement, 409 si rien, ou 503 (à réessayer)
 * si rien n'est accepté et qu'une instance au moins manquait de ressources (disque plein). Une destination inconnue est
 * refusée d'emblée (404), sans lire les instances ; une entrée que la configuration centrale ne décrit pas encore aussi
 * (503, à réessayer).
 *
 * <p>Le DICOM JSON est écrit directement : il ne contient que des UID déjà validés et des nombres.
 */
public final class StowService {

    private static final System.Logger LOG = System.getLogger(StowService.class.getName());
    static final String DICOM = "application/dicom";

    private static final String FAILED_SOP_SEQUENCE = TagUtils.toHexString(Tag.FailedSOPSequence);
    private static final String REFERENCED_SOP_SEQUENCE = TagUtils.toHexString(Tag.ReferencedSOPSequence);
    private static final String REFERENCED_SOP_CLASS_UID = TagUtils.toHexString(Tag.ReferencedSOPClassUID);
    private static final String REFERENCED_SOP_INSTANCE_UID = TagUtils.toHexString(Tag.ReferencedSOPInstanceUID);
    private static final String FAILURE_REASON = TagUtils.toHexString(Tag.FailureReason);

    private final DicomStoreScp scp;

    public StowService(DicomStoreScp scp) {
        this.scp = scp;
    }

    /**
     * Réponse STOW-RS.
     *
     * @param status      code HTTP
     * @param contentType type de contenu
     * @param body        corps (DICOM JSON, ou message d'erreur)
     */
    public record Response(int status, String contentType, String body) {
    }

    /**
     * Traite une requête STOW-RS.
     *
     * @param source      émetteur (compte DICOMweb), pour les journaux et le suivi
     * @param calledAet   destination DICOM désignée par l'URL
     * @param studyUid    étude imposée par l'URL ({@code /studies/<UID>}), ou {@code null}
     * @param contentType type de contenu de la requête
     */
    public Response store(String source, String calledAet, String studyUid, String contentType, InputStream body)
            throws IOException {
        if (contentType == null || !mediaType(contentType).equals("multipart/related")) {
            return error(415, "Type de contenu attendu : multipart/related; type=\"application/dicom\"");
        }
        String type = MultipartRelatedReader.parameter(contentType, "type");
        if (type != null && !type.equalsIgnoreCase(DICOM)) {
            return error(415, "Seules les instances DICOM Part 10 (application/dicom) sont acceptées, pas " + type);
        }
        String boundary = MultipartRelatedReader.parameter(contentType, "boundary");
        if (boundary == null || boundary.isEmpty()) {
            return error(400, "Délimiteur multipart (boundary) absent");
        }
        if (studyUid != null && !DicomUids.isValid(studyUid)) {
            return error(400, "Study Instance UID de l'URL invalide");
        }
        if (!scp.accepting()) {
            // Requête bien formée, mais démarrage ou arrêt de la box : le serveur web répond avant que l'entrée DICOM
            // soit prête, et encore après sa fermeture. Rien n'est lu ni écrit ; le PACS réessaiera.
            return error(503, "Entrée DICOM non démarrée (démarrage ou arrêt de la box) : réessayer dans quelques "
                    + "instants");
        }
        if (!scp.configured()) {
            // Pas encore de configuration centrale de l'entrée DICOM : le PACS réessaiera quand elle sera arrivée.
            return error(503, "Entrée DICOM pas encore décrite par la configuration centrale : réessayer plus tard");
        }
        if (!scp.knowsDestination(calledAet)) {
            // Adresse erronée côté PACS : dit une fois, au lieu d'un refus par instance.
            LOG.log(Level.WARNING, "STOW-RS de {0} vers une destination inconnue : {1}",
                    LogText.printable(source), LogText.printable(calledAet));
            return error(404, "Destination DICOM inconnue : " + LogText.printable(calledAet));
        }
        MultipartRelatedReader reader;
        try {
            reader = new MultipartRelatedReader(body, boundary);
        } catch (IllegalArgumentException e) {
            return error(400, e.getMessage());
        }
        List<String> referenced = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        boolean outOfResources = false;
        try {
            while (reader.next()) {
                String partType = reader.headers().get("content-type");
                if (partType != null && !mediaType(partType).equals(DICOM)) {
                    failed.add(failed(null, null, Status.CannotUnderstand));
                    continue;
                }
                try {
                    AcceptedInstance accepted = scp.storePart10(source, calledAet, reader.body(), studyUid);
                    referenced.add(referenced(accepted.sopClassUid(), accepted.sopInstanceUid()));
                } catch (RefusedInstanceException e) {
                    failed.add(failed(e.sopClassUid(), e.sopInstanceUid(), e.getStatus()));
                    outOfResources |= e.getStatus() == Status.OutOfResources;
                }
            }
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Requête STOW-RS de {0} interrompue : {1}", LogText.printable(source),
                    e.getMessage());
            if (referenced.isEmpty() && failed.isEmpty()) {
                return error(400, "Corps multipart illisible : " + e.getMessage());
            }
            if (!reader.insidePart()) {
                // Coupée entre deux parties : la suivante est perdue. Au milieu d'une partie, celle-ci est déjà
                // refusée.
                failed.add(failed(null, null, Status.ProcessingFailure));
            }
        }
        if (referenced.isEmpty() && failed.isEmpty()) {
            return error(400, "Aucune instance dans la requête");
        }
        LOG.log(Level.INFO, "STOW-RS de {0} vers {1} : {2} instance(s) acceptée(s), {3} refusée(s)",
                LogText.printable(source), LogText.printable(calledAet), referenced.size(), failed.size());
        return new Response(status(!referenced.isEmpty(), !failed.isEmpty(), outOfResources), "application/dicom+json",
                responseBody(referenced, failed));
    }

    /** Code HTTP selon le sort des instances ; {@code outOfResources} : l'une au moins est à réessayer. */
    private static int status(boolean someAccepted, boolean someFailed, boolean outOfResources) {
        if (someAccepted) {
            return someFailed ? 202 : 200;
        }
        return outOfResources ? 503 : 409;
    }

    /** Type sans ses paramètres, en minuscules : {@code application/dicom; x=y} → {@code application/dicom}. */
    private static String mediaType(String contentType) {
        int semicolon = contentType.indexOf(';');
        return (semicolon < 0 ? contentType : contentType.substring(0, semicolon)).strip().toLowerCase(Locale.ROOT);
    }

    /** Corps DICOM JSON : séquence des instances refusées, puis celle des instances acceptées, si non vides. */
    private static String responseBody(List<String> referenced, List<String> failed) {
        List<String> sequences = new ArrayList<>();
        if (!failed.isEmpty()) {
            sequences.add(element(FAILED_SOP_SEQUENCE, "SQ", String.join(",", failed)));
        }
        if (!referenced.isEmpty()) {
            sequences.add(element(REFERENCED_SOP_SEQUENCE, "SQ", String.join(",", referenced)));
        }
        return "{" + String.join(",", sequences) + "}";
    }

    /** Instance acceptée : classe et instance SOP. */
    private static String referenced(String sopClassUid, String sopInstanceUid) {
        return item(sopClassUid, sopInstanceUid, null);
    }

    /** Instance refusée : classe et instance SOP si elles ont pu être lues, et la cause. */
    private static String failed(String sopClassUid, String sopInstanceUid, int failureReason) {
        return item(sopClassUid, sopInstanceUid, failureReason);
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

    private static Response error(int status, String message) {
        return new Response(status, "text/plain;charset=UTF-8", message);
    }
}
