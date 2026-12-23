package com.imagunity.config.directory;

import com.imagunity.api.directory.EnrollmentProgress;
import com.imagunity.directory.DirectoryClient;
import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.EnrollmentCode;
import com.imagunity.directory.EnrollmentSubmission;
import com.imagunity.directory.LocalDirectory;
import com.imagunity.orchestration.BoxIdentity;
import com.imagunity.transport.TransportException;
import com.imagunity.transport.TransportPort;
import java.time.Clock;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Envoi automatique de la demande d'enrôlement : tant que la box n'est pas dans l'annuaire, elle y dépose sa demande
 * signée, à chaque lecture de l'annuaire, avec la preuve de son code d'enrôlement s'il y en a un. Le responsable la
 * signe ensuite sur son poste ; dès que l'entrée est publiée, la box la voit et cesse d'envoyer.
 *
 * <p>Une box déjà présente dans l'annuaire, même expirée ou révoquée, n'envoie rien : le renouvellement et la
 * réintégration sont décidés par le responsable.
 *
 * <p>Une box sans adresse de contact (aucun relais configuré) n'envoie rien non plus : une fois signée, son entrée la
 * laisserait injoignable par les autres box, et l'ajout du relais demanderait une nouvelle signature du responsable.
 */
final class AutomaticEnrollment {

    private static final Logger LOG = LoggerFactory.getLogger(AutomaticEnrollment.class);

    private final LocalDirectory directory;
    private final DirectoryClient client;
    private final BoxIdentity identity;
    private final TransportPort transport;
    private final String displayName;
    private final String code;
    private final Clock clock;
    private final EnrollmentProgress progress;
    private boolean announced;
    private boolean warned;

    /**
     * @param code     code d'enrôlement ({@code null} ou vide : aucun)
     * @param progress état de la demande, montré par la console
     * @throws IllegalArgumentException si le code est mal formé (la box refuse de démarrer)
     */
    AutomaticEnrollment(LocalDirectory directory, DirectoryClient client, BoxIdentity identity, TransportPort transport,
                        String displayName, String code, Clock clock, EnrollmentProgress progress) {
        this.directory = directory;
        this.client = client;
        this.identity = identity;
        this.transport = transport;
        this.displayName = displayName;
        this.code = code == null || code.isBlank() ? null : code;
        if (this.code != null) {
            EnrollmentCode.normalize(this.code);
        }
        this.clock = clock;
        this.progress = progress;
    }

    /** Envoie la demande si la box n'est pas encore dans l'annuaire ; vrai si une demande a été envoyée. */
    synchronized boolean submitIfNeeded() {
        if (directory.entry(identity.boxId()).isPresent()) {
            return false;
        }
        Map<String, String> addresses;
        try {
            addresses = transport.contactAddresses();
        } catch (TransportException e) {
            return failed("demande non envoyée, la box n'a pas d'adresse de contact : " + e.getMessage());
        }
        try {
            if (!client.submitEnrollment(EnrollmentSubmission.of(
                    identity.enrollmentRequest(displayName, addresses, clock.instant()), code))) {
                return failed("demande écartée par l'annuaire : box déjà enrôlée, ou demande refusée par le "
                        + "responsable");
            }
        } catch (DirectoryException e) {
            return failed(e.getMessage());
        }
        progress.submitted(clock.instant());
        if (!announced) {
            LOG.info("Demande d'enrôlement transmise à l'annuaire ({}) : en attente de la signature du responsable",
                    code == null ? "sans code d'enrôlement : le responsable vérifiera l'empreinte "
                            + identity.keys().publicKey().shortCode() : "avec la preuve du code d'enrôlement");
            announced = true;
        }
        return true;
    }

    /** Raison montrée par la console à chaque échec, et journalisée une seule fois. */
    private boolean failed(String reason) {
        progress.failed(clock.instant(), reason);
        if (!warned) {
            LOG.warn("Enrôlement de la box en attente, nouvel essai à la lecture suivante : {}", reason);
            warned = true;
        }
        return false;
    }
}
