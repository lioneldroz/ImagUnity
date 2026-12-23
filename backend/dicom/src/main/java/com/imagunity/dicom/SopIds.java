package com.imagunity.dicom;

import com.imagunity.domain.exam.DicomUids;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;

/**
 * Ce qui identifie une instance dans une commande C-STORE ou dans les méta-informations d'un fichier Part 10.
 *
 * @param sopClassUid       classe SOP
 * @param sopInstanceUid    instance
 * @param transferSyntaxUid syntaxe de transfert
 */
public record SopIds(String sopClassUid, String sopInstanceUid, String transferSyntaxUid) {

    /** Identifiants portés par les méta-informations d'un fichier. */
    public static SopIds of(Attributes fileMetaInformation) {
        return new SopIds(fileMetaInformation.getString(Tag.MediaStorageSOPClassUID),
                fileMetaInformation.getString(Tag.MediaStorageSOPInstanceUID),
                fileMetaInformation.getString(Tag.TransferSyntaxUID));
    }

    /** Vrai si les trois UID sont présents et bien formés. */
    public boolean valid() {
        return DicomUids.isValid(sopClassUid) && DicomUids.isValid(sopInstanceUid)
                && DicomUids.isValid(transferSyntaxUid);
    }
}
