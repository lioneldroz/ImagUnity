package com.imagunity.dicom;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.net.DimseRSP;
import org.dcm4che3.net.IncompatibleConnectionException;
import org.dcm4che3.net.NoPresentationContextException;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.pdu.AAssociateRJ;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.PresentationContext;

/**
 * Essai de connexion DICOM (C-ECHO) vers un appareil du site, comme le ferait un « ping » DICOM : l'appareil
 * répond-il, à cette adresse, sous cet AET, et accepte-t-il la box sous le sien ? Aucune donnée d'examen n'est envoyée.
 */
public final class DicomEcho {

    /** Délai par défaut de connexion, d'acceptation et de réponse. */
    public static final Duration TIMEOUT = Duration.ofSeconds(5);

    private static final String REFUSED = "connexion refusée (rien n'écoute à cette adresse et ce port)";
    private static final String NO_ANSWER = "pas de réponse dans le délai (adresse injoignable ou pare-feu)";
    private static final String REJECTED = "association refusée par l'appareil";
    private static final int MAX_MESSAGE = 200;

    private DicomEcho() {
    }

    /** Essai avec le délai par défaut {@link #TIMEOUT}. */
    public static Optional<String> echo(String host, int port, String calledAet, String callingAet) {
        return echo(host, port, calledAet, callingAet, TIMEOUT);
    }

    /**
     * @return vide si l'appareil a répondu avec succès ; sinon la raison de l'échec, en clair
     */
    public static Optional<String> echo(String host, int port, String calledAet, String callingAet, Duration timeout) {
        try (DicomScu scu = new DicomScu("echo", callingAet, DicomScu.Timeouts.uniform(timeout))) {
            DimseRSP rsp = scu.connect(host, port, verification(calledAet)).cecho();
            if (!rsp.next()) {
                return Optional.of("pas de réponse au C-ECHO");
            }
            int status = rsp.getCommand().getInt(Tag.Status, -1);
            if (status == Status.Success) {
                return Optional.empty();
            }
            return Optional.of(status == -1 ? "réponse C-ECHO sans statut"
                    : String.format("réponse C-ECHO en échec (statut %04X)", status));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.of("essai interrompu");
        } catch (IncompatibleConnectionException | GeneralSecurityException | IOException | RuntimeException e) {
            return Optional.of(reason(e));
        }
    }

    /** Vrai si l'appareil répond, même par un refus durable : il est en marche. */
    public static boolean answers(String host, int port, String calledAet, String callingAet) {
        return answers(host, port, calledAet, callingAet, TIMEOUT);
    }

    static boolean answers(String host, int port, String calledAet, String callingAet, Duration timeout) {
        try (DicomScu scu = new DicomScu("echo", callingAet, DicomScu.Timeouts.uniform(timeout))) {
            return scu.connect(host, port, verification(calledAet)).cecho().next();
        } catch (NoPresentationContextException e) {
            return true; // il a répondu, sans proposer le C-ECHO
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException | IncompatibleConnectionException | GeneralSecurityException | RuntimeException e) {
            return !unavailable(e);
        }
    }

    /** Vrai si cette erreur de connexion dit l'appareil absent ou débordé, faux s'il refuse durablement la box. */
    public static boolean unavailable(Exception e) {
        return e instanceof IOException
                && !(e instanceof AAssociateRJ rj && rj.getResult() == AAssociateRJ.RESULT_REJECTED_PERMANENT);
    }

    private static AAssociateRQ verification(String calledAet) {
        AAssociateRQ rq = new AAssociateRQ();
        rq.setCalledAET(calledAet);
        rq.addPresentationContext(new PresentationContext(1, UID.Verification, UID.ImplicitVRLittleEndian));
        return rq;
    }

    /** Raison de l'échec, en clair, pour l'exception levée par l'essai. */
    static String reason(Exception e) {
        String message = Objects.requireNonNullElse(e.getMessage(), e.getClass().getSimpleName());
        return switch (e) {
            case ConnectException c -> REFUSED;
            case SocketTimeoutException t -> NO_ANSWER;
            case UnknownHostException u -> "adresse introuvable : " + message;
            case AAssociateRJ rj -> REJECTED + " : " + rejectionDetail(rj);
            default -> fromMessage(message);
        };
    }

    /** Précise quel AET l'appareil n'a pas reconnu, quand il le dit. */
    private static String rejectionDetail(AAssociateRJ rj) {
        if (rj.getSource() != AAssociateRJ.SOURCE_SERVICE_USER) {
            return rj.getMessage();
        }
        return switch (rj.getReason()) {
            case AAssociateRJ.REASON_CALLING_AET_NOT_RECOGNIZED -> "il ne reconnaît pas l'AET de la box";
            case AAssociateRJ.REASON_CALLED_AET_NOT_RECOGNIZED -> "l'AET saisi pour l'appareil n'est pas le sien";
            default -> rj.getMessage();
        };
    }

    /** dcm4che signale certains refus et délais dépassés par une simple IOException : seul le texte les distingue. */
    private static String fromMessage(String message) {
        if (message.contains("Connection refused")) {
            return REFUSED;
        }
        if (message.contains("timed out")) {
            return NO_ANSWER;
        }
        return message.length() > MAX_MESSAGE ? message.substring(0, MAX_MESSAGE) : message;
    }
}
