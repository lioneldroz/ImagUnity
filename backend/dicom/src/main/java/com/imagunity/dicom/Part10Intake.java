package com.imagunity.dicom;

import com.imagunity.domain.exam.DicomUids;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.LongSupplier;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.io.DicomInputStream;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.service.DicomServiceException;

/**
 * Réception d'instances au format DICOM Part 10, déposées par STOW-RS ({@link StowService}) : écriture sur le disque et
 * contrôle des méta-informations, puis même traitement qu'une instance reçue par C-STORE ({@link InstanceIntake}).
 *
 * <p>Les dépôts arrivent par le serveur web, qui démarre avant l'entrée DICOM et s'arrête après elle. Hors de la
 * fenêtre entre {@link #open()} et {@link #close(Duration)}, ils sont refusés (à réessayer), sans quoi ils écriraient
 * dans un dossier de réception pas encore prêt ou déjà fermé.
 */
final class Part10Intake {

    private static final System.Logger LOG = System.getLogger(Part10Intake.class.getName());

    private final IncomingStore store;
    private final DiskGuard disk;
    private final InstanceIntake intake;
    private final CentralAccess central;
    /** Plus grande instance acceptée, relue à chaque dépôt. */
    private final LongSupplier maxInstanceSize;
    private volatile boolean accepting;
    /** Dépôts en cours (verrou partagé), attendus par {@link #close(Duration)} (verrou exclusif). */
    private final ReentrantReadWriteLock gate = new ReentrantReadWriteLock();

    Part10Intake(IncomingStore store, DiskGuard disk, InstanceIntake intake, CentralAccess central,
                 LongSupplier maxInstanceSize) {
        this.store = store;
        this.disk = disk;
        this.intake = intake;
        this.central = central;
        this.maxInstanceSize = maxInstanceSize;
    }

    /** Admet les dépôts : le dossier de réception est prêt. */
    void open() {
        accepting = true;
    }

    /** Refuse les nouveaux dépôts, puis attend la fin de ceux en cours, au plus {@code timeout}. */
    void close(Duration timeout) {
        accepting = false;
        awaitDeposits(timeout);
    }

    /** Vrai si les dépôts sont admis. */
    boolean accepting() {
        return accepting;
    }

    /** Attend la fin des dépôts STOW-RS en cours, au plus {@code timeout}. */
    private void awaitDeposits(Duration timeout) {
        try {
            if (gate.writeLock().tryLock(timeout.toNanos(), TimeUnit.NANOSECONDS)) {
                gate.writeLock().unlock();
            } else {
                LOG.log(Level.WARNING, "Entrée DICOM : des dépôts STOW-RS ne sont pas terminés après {0} ms",
                        timeout.toMillis());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.log(Level.WARNING, "Entrée DICOM : attente des dépôts STOW-RS interrompue");
        }
    }

    /**
     * Instance reçue par STOW-RS (DICOMweb) : même traitement qu'une instance reçue par C-STORE (contrôles, routage,
     * rattachement à l'étude), à partir d'un fichier DICOM Part 10.
     *
     * @param source    émetteur, pour les journaux et le suivi (par exemple {@code dicomweb:pacs})
     * @param calledAet destination DICOM désignée par l'URL
     * @param studyUid  étude imposée par l'URL, ou {@code null}
     * @return l'instance acceptée
     * @throws RefusedInstanceException si l'instance est refusée ; son statut DICOM donne la cause
     */
    AcceptedInstance store(String source, String calledAet, InputStream part10, String studyUid)
            throws RefusedInstanceException {
        // Verrou partagé : l'arrêt attend la fin de ce dépôt. Pris pendant l'arrêt, ou entrée non démarrée : refus.
        if (!gate.readLock().tryLock()) {
            throw notAccepting();
        }
        try {
            if (!accepting) {
                throw notAccepting();
            }
            return storeStarted(source, calledAet, part10, studyUid);
        } finally {
            gate.readLock().unlock();
        }
    }

    private static RefusedInstanceException notAccepting() {
        return refused(Status.OutOfResources, "Entrée DICOM non démarrée (démarrage ou arrêt de la box) : "
                + "réessayer dans quelques instants");
    }

    /** Refus avant que les UID de l'instance aient pu être lus. */
    private static RefusedInstanceException refused(int status, String message) {
        return new RefusedInstanceException(status, message, null, null);
    }

    private AcceptedInstance storeStarted(String source, String calledAet, InputStream part10, String studyUid)
            throws RefusedInstanceException {
        Optional<CentralInput> c = central.current();
        if (c.isEmpty()) {
            throw refused(Status.OutOfResources, "Entrée DICOM pas encore décrite par la configuration "
                    + "centrale : réessayer plus tard");
        }
        if (calledAet == null || !CentralAccess.accepts(c, calledAet)) {
            throw refused(Status.ProcessingFailure, "Destination inconnue : " + calledAet);
        }
        try {
            disk.requireFreeSpace();
        } catch (IOException e) {
            throw refused(Status.OutOfResources, e.getMessage());
        }
        Path temp = store.newTempFile();
        Attributes fmi;
        try {
            try (OutputStream out = Files.newOutputStream(temp)) {
                part10.transferTo(disk.limit(out, maxInstanceSize.getAsLong()));
            }
            try (DicomInputStream in = new DicomInputStream(temp.toFile())) {
                fmi = in.readFileMetaInformation();
            }
        } catch (IOException | RuntimeException e) {
            InstanceIntake.deleteQuietly(temp);
            if (e instanceof DicomServiceException cause) {
                throw refused(cause.getStatus(), cause.getMessage()); // espace disque insuffisant
            }
            throw refused(Status.CannotUnderstand, "Fichier DICOM illisible : " + e.getMessage());
        }
        if (fmi == null) {
            InstanceIntake.deleteQuietly(temp);
            throw refused(Status.CannotUnderstand, "Pas un fichier DICOM Part 10 (méta-informations)");
        }
        String cuid = fmi.getString(Tag.MediaStorageSOPClassUID);
        String iuid = fmi.getString(Tag.MediaStorageSOPInstanceUID);
        String tsuid = fmi.getString(Tag.TransferSyntaxUID);
        if (!DicomUids.isValid(cuid) || !DicomUids.isValid(iuid) || !DicomUids.isValid(tsuid)) {
            InstanceIntake.deleteQuietly(temp);
            throw refused(Status.CannotUnderstand, "UID des méta-informations invalide");
        }
        try {
            return intake.accept(c.get(), source, calledAet.trim(), temp, cuid, iuid, tsuid, studyUid);
        } catch (DicomServiceException e) {
            throw new RefusedInstanceException(e.getStatus(), e.getMessage(), cuid, iuid);
        }
    }
}
