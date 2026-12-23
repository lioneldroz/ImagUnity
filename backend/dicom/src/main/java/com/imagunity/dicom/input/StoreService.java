package com.imagunity.dicom.input;

import com.imagunity.dicom.SopIds;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.UID;
import org.dcm4che3.io.DicomOutputStream;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.PDVInputStream;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.pdu.PresentationContext;
import org.dcm4che3.net.service.BasicCStoreSCP;
import org.dcm4che3.net.service.DicomServiceException;

/**
 * Réception d'instances par C-STORE : écriture sur le disque telles que reçues, puis même traitement que les dépôts
 * STOW-RS ({@link InstanceIntake}).
 */
final class StoreService extends BasicCStoreSCP {

    private static final System.Logger LOG = System.getLogger(StoreService.class.getName());

    private final IncomingStore store;
    private final DiskGuard disk;
    private final InstanceIntake intake;
    private final CentralAccess central;
    /** Plus grande instance acceptée, en octets. */
    private final long maxInstanceSize;

    StoreService(IncomingStore store, DiskGuard disk, InstanceIntake intake, CentralAccess central,
                 long maxInstanceSize) {
        super("*");
        this.store = store;
        this.disk = disk;
        this.intake = intake;
        this.central = central;
        this.maxInstanceSize = maxInstanceSize;
    }

    @Override
    protected void store(Association as, PresentationContext pc, Attributes rq, PDVInputStream data,
                         Attributes rsp) throws IOException {
        Optional<CentralInput> c = central.current();
        String calledAet = as.getCalledAET().trim();
        if (!CentralAccess.accepts(c, calledAet)) {
            throw new DicomServiceException(Status.ProcessingFailure, "Destination inconnue");
        }
        SopIds ids = new SopIds(rq.getString(Tag.AffectedSOPClassUID), rq.getString(Tag.AffectedSOPInstanceUID),
                pc.getTransferSyntax());
        if (!ids.valid()) {
            throw new DicomServiceException(Status.CannotUnderstand, "UID de commande invalide");
        }
        disk.requireFreeSpace();
        Path temp = store.newTempFile();
        try {
            try (OutputStream os = new BufferedOutputStream(Files.newOutputStream(temp));
                 DicomOutputStream out = new DicomOutputStream(os, UID.ExplicitVRLittleEndian)) {
                out.writeFileMetaInformation(as.createFileMetaInformation(ids.sopInstanceUid(), ids.sopClassUid(),
                        ids.transferSyntaxUid()));
                data.copyTo(disk.limit(out, maxInstanceSize));
            }
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(temp);
            if (e instanceof DicomServiceException refused) {
                throw refused; // espace disque insuffisant en cours de réception : statut gardé
            }
            LOG.log(Level.ERROR, "Échec de la réception d'une instance", e);
            throw new DicomServiceException(Status.ProcessingFailure, e);
        }
        intake.accept(new Deposit(c.orElseThrow(), as.getCallingAET(), calledAet, null), temp, ids);
    }
}
