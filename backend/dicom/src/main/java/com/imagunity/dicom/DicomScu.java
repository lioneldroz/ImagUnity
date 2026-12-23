package com.imagunity.dicom;

import java.io.IOException;
import java.lang.System.Logger.Level;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.dcm4che3.net.ApplicationEntity;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.Connection;
import org.dcm4che3.net.Device;
import org.dcm4che3.net.IncompatibleConnectionException;
import org.dcm4che3.net.pdu.AAssociateRQ;

/**
 * Client DICOM (SCU) à usage unique : une association vers un appareil, puis fermeture. La fermeture termine
 * proprement l'association (demande de fin et attente de la fermeture du socket), puis arrête les fils d'exécution.
 */
public final class DicomScu implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(DicomScu.class.getName());

    /**
     * Délais d'attente de l'appareil distant. Sans eux (0 par défaut dans dcm4che : attente sans fin), un appareil
     * qui accepte la connexion mais ne répond plus bloquerait l'appelant.
     *
     * @param connect  connexion TCP
     * @param accept   réponse à la demande d'association
     * @param response réponse à chaque requête DIMSE
     * @param release  fin de l'association
     */
    public record Timeouts(Duration connect, Duration accept, Duration response, Duration release) {

        /** Le même délai pour chaque étape. */
        public static Timeouts uniform(Duration timeout) {
            return new Timeouts(timeout, timeout, timeout, timeout);
        }
    }

    private final ApplicationEntity ae;
    private final ExecutorService executor;
    private final ScheduledExecutorService scheduler;
    private Association association;

    /**
     * @param purpose    usage du client, pour nommer l'appareil et les fils d'exécution ({@code echo},
     *                   {@code restore}…)
     * @param callingAet AET sous lequel la box se présente
     */
    public DicomScu(String purpose, String callingAet, Timeouts timeouts) {
        Connection local = new Connection();
        local.setConnectTimeout(millis(timeouts.connect()));
        local.setAcceptTimeout(millis(timeouts.accept()));
        local.setResponseTimeout(millis(timeouts.response()));
        local.setReleaseTimeout(millis(timeouts.release()));
        ae = new ApplicationEntity(callingAet);
        Device device = new Device("imagunity-" + purpose);
        device.addConnection(local);
        device.addApplicationEntity(ae);
        ae.addConnection(local);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        scheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("dicom-" + purpose).factory());
        device.setExecutor(executor);
        device.setScheduledExecutor(scheduler);
    }

    /** Ouvre l'association ; elle sera terminée par {@link #close()}. */
    public Association connect(String host, int port, AAssociateRQ rq)
            throws IOException, InterruptedException, IncompatibleConnectionException, GeneralSecurityException {
        if (association != null) {
            throw new IllegalStateException("Association déjà ouverte");
        }
        Connection remote = new Connection();
        remote.setHostname(host);
        remote.setPort(port);
        association = ae.connect(remote, rq);
        return association;
    }

    @Override
    public void close() {
        try {
            if (association != null) {
                association.release();
                association.waitForSocketClose();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            LOG.log(Level.DEBUG, "Fin d'association DICOM", e);
        } finally {
            executor.shutdownNow();
            scheduler.shutdownNow();
        }
    }

    private static int millis(Duration d) {
        return Math.toIntExact(Objects.requireNonNull(d).toMillis());
    }
}
