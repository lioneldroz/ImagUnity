package com.imagunity.dicom.input;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import org.dcm4che3.net.Status;
import org.dcm4che3.net.service.DicomServiceException;

/**
 * Protection du disque de réception : la base de la box, les envois et les réceptions y sont aussi. Une instance
 * démesurée, ou plusieurs grosses reçues en même temps, ne doivent pas le remplir.
 */
final class DiskGuard {

    private static final System.Logger LOG = System.getLogger(DiskGuard.class.getName());

    /** Espace disque utilisable du dossier de réception. */
    @FunctionalInterface
    interface SpaceProbe {
        long usable() throws IOException;
    }

    private final long minFreeSpace;
    /** Mesure de l'espace disque. */
    private volatile SpaceProbe space;
    /** Octets écrits entre deux contrôles de l'espace disque pendant une réception. */
    private volatile long checkInterval = 64L * 1024 * 1024;

    /**
     * @param root         dossier de réception, dont le système de fichiers est mesuré
     * @param minFreeSpace espace disque minimal à conserver, en octets
     */
    DiskGuard(Path root, long minFreeSpace) {
        this.minFreeSpace = minFreeSpace;
        this.space = () -> Files.getFileStore(root).getUsableSpace();
    }

    /** Remplace la mesure de l'espace disque et l'intervalle de contrôle (tests). */
    void space(SpaceProbe probe, long checkInterval) {
        this.space = Objects.requireNonNull(probe);
        this.checkInterval = checkInterval;
    }

    /** @throws DicomServiceException {@code OutOfResources} si l'espace libre passe sous le minimum */
    void requireFreeSpace() throws IOException {
        if (space.usable() < minFreeSpace) {
            LOG.log(Level.ERROR, "Espace disque insuffisant : instance refusée");
            throw new DicomServiceException(Status.OutOfResources, "Espace disque insuffisant");
        }
    }

    /**
     * Flux qui refuse plus de {@code maxSize} octets, et qui contrôle l'espace disque à intervalles réguliers pendant
     * l'écriture.
     */
    OutputStream limit(OutputStream out, long maxSize) {
        return new LimitedOutput(out, maxSize);
    }

    private final class LimitedOutput extends FilterOutputStream {
        private final long limit;
        private long written;
        private long nextCheck = checkInterval;

        LimitedOutput(OutputStream out, long limit) {
            super(out);
            this.limit = limit;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            written += length;
            if (written > limit) {
                throw new IOException("Instance trop grande (plus de " + limit + " octets)");
            }
            if (written >= nextCheck) {
                requireFreeSpace();
                nextCheck = written + checkInterval;
            }
            out.write(bytes, offset, length);
        }
    }
}
