package com.imagunity.dicom.input;

import java.util.function.LongSupplier;

/** Espace disque simulé, pour les essais des autres paquets. */
public final class TestDisk {

    private TestDisk() {
    }

    /** L'entrée DICOM voit cet espace disque libre, contrôlé tous les {@code checkInterval} octets reçus. */
    public static void usable(DicomStoreScp scp, LongSupplier usable, long checkInterval) {
        scp.space(usable::getAsLong, checkInterval);
    }
}
