package com.imagunity.dicom.web;

import com.imagunity.dicom.LogText;
import com.imagunity.dicom.input.AcceptedInstance;
import com.imagunity.dicom.input.DicomStoreScp;
import com.imagunity.dicom.input.RefusedInstanceException;
import com.imagunity.domain.exam.DicomUids;
import java.io.IOException;
import java.io.InputStream;
import java.lang.System.Logger.Level;
import org.dcm4che3.net.Status;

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
 */
public final class StowService {

    private static final System.Logger LOG = System.getLogger(StowService.class.getName());
    static final String DICOM = "application/dicom";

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
        ContentType requestType = new ContentType(contentType);
        String boundary = requestType.parameter("boundary");
        Response refusal = refusal(requestType, boundary, source, calledAet, studyUid);
        if (refusal != null) {
            return refusal;
        }
        MultipartRelatedReader reader;
        try {
            reader = new MultipartRelatedReader(body, boundary);
        } catch (IllegalArgumentException e) {
            return error(400, e.getMessage());
        }
        StowResult result = new StowResult();
        try {
            while (reader.next()) {
                storePart(source, calledAet, studyUid, reader, result);
            }
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Requête STOW-RS de {0} interrompue : {1}", LogText.printable(source),
                    e.getMessage());
            if (result.isEmpty()) {
                return error(400, "Corps multipart illisible : " + e.getMessage());
            }
            if (!reader.insidePart()) {
                // Coupée entre deux parties : la suivante est perdue. Au milieu d'une partie, celle-ci est déjà
                // refusée.
                result.refused(null, null, Status.ProcessingFailure);
            }
        }
        if (result.isEmpty()) {
            return error(400, "Aucune instance dans la requête");
        }
        LOG.log(Level.INFO, "STOW-RS de {0} vers {1} : {2} instance(s) acceptée(s), {3} refusée(s)",
                LogText.printable(source), LogText.printable(calledAet), result.acceptedCount(),
                result.refusedCount());
        return new Response(result.httpStatus(), "application/dicom+json", result.json());
    }

    /** Range l'instance de la partie en cours ; son sort est ajouté au résultat. */
    private void storePart(String source, String calledAet, String studyUid, MultipartRelatedReader reader,
                           StowResult result) {
        String partType = reader.headers().get("content-type");
        if (partType != null && !new ContentType(partType).is(DICOM)) {
            result.refused(null, null, Status.CannotUnderstand);
            return;
        }
        try {
            AcceptedInstance accepted = scp.storePart10(source, calledAet, reader.body(), studyUid);
            result.accepted(accepted.sopClassUid(), accepted.sopInstanceUid());
        } catch (RefusedInstanceException e) {
            result.refused(e.sopClassUid(), e.sopInstanceUid(), e.getStatus());
        }
    }

    /** Refus de la requête entière, avant d'en lire le corps ; {@code null} si elle peut être traitée. */
    private Response refusal(ContentType requestType, String boundary, String source, String calledAet,
                             String studyUid) {
        if (!requestType.is("multipart/related")) {
            return error(415, "Type de contenu attendu : multipart/related; type=\"application/dicom\"");
        }
        String type = requestType.parameter("type");
        if (type != null && !type.equalsIgnoreCase(DICOM)) {
            return error(415, "Seules les instances DICOM Part 10 (application/dicom) sont acceptées, pas " + type);
        }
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
        return null;
    }

    private static Response error(int status, String message) {
        return new Response(status, "text/plain;charset=UTF-8", message);
    }
}
