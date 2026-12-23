package com.imagunity.dicom.input;

import java.util.List;

/**
 * Instance acceptée.
 *
 * @param sopClassUid    classe SOP
 * @param sopInstanceUid instance
 * @param studyUid       étude
 * @param destinations   partenaires destinataires
 */
public record AcceptedInstance(String sopClassUid, String sopInstanceUid, String studyUid,
                               List<String> destinations) {
}
