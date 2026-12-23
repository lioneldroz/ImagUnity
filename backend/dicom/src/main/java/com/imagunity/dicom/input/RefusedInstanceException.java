package com.imagunity.dicom.input;

import org.dcm4che3.net.service.DicomServiceException;

/** Instance refusée par STOW-RS, avec ses UID s'ils ont pu être lus. */
public final class RefusedInstanceException extends DicomServiceException {

    private final String sopClassUid;
    private final String sopInstanceUid;

    RefusedInstanceException(int status, String message, String sopClassUid, String sopInstanceUid) {
        super(status, message);
        this.sopClassUid = sopClassUid;
        this.sopInstanceUid = sopInstanceUid;
    }

    public String sopClassUid() {
        return sopClassUid;
    }

    public String sopInstanceUid() {
        return sopInstanceUid;
    }
}
