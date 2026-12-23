package com.imagunity.dicom.input;

import com.imagunity.dicom.LogText;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.net.InetAddress;
import java.util.Optional;
import org.dcm4che3.net.Association;
import org.dcm4che3.net.AssociationHandler;
import org.dcm4che3.net.pdu.AAssociateAC;
import org.dcm4che3.net.pdu.AAssociateRJ;
import org.dcm4che3.net.pdu.AAssociateRQ;
import org.dcm4che3.net.pdu.UserIdentityAC;

/**
 * Refuse dès l'association les sources hors des limites, et tout émetteur ou AET appelé que la configuration
 * centralisée n'accepte pas (tout, sans elle).
 */
final class AccessControl extends AssociationHandler {

    private static final System.Logger LOG = System.getLogger(AccessControl.class.getName());

    private final SourceFilter sources;
    private final CentralAccess central;

    /** @param sources adresses admises à se connecter */
    AccessControl(SourceFilter sources, CentralAccess central) {
        this.sources = sources;
        this.central = central;
    }

    @Override
    protected AAssociateAC makeAAssociateAC(Association as, AAssociateRQ rq, UserIdentityAC userIdentity)
            throws IOException {
        InetAddress from = as.getSocket().getInetAddress();
        if (!sources.allows(from)) {
            LOG.log(Level.WARNING, "Association refusée : adresse {0} hors des sources admises",
                    from.getHostAddress());
            throw new AAssociateRJ(AAssociateRJ.RESULT_REJECTED_PERMANENT, AAssociateRJ.SOURCE_SERVICE_USER,
                    AAssociateRJ.REASON_NO_REASON_GIVEN);
        }
        Optional<CentralInput> c = central.current();
        if (c.isEmpty()) {
            LOG.log(Level.WARNING, "Association refusée : entrée DICOM pas encore décrite par la configuration "
                    + "centrale (émetteur {0}, depuis {1})", LogText.printable(rq.getCallingAET()),
                    from.getHostAddress());
            throw new AAssociateRJ(AAssociateRJ.RESULT_REJECTED_TRANSIENT, AAssociateRJ.SOURCE_SERVICE_USER,
                    AAssociateRJ.REASON_NO_REASON_GIVEN);
        }
        if (!CentralAccess.admits(c, rq.getCallingAET(), from)) {
            LOG.log(Level.WARNING, "Association refusée : émetteur {0} non autorisé (depuis {1})",
                    LogText.printable(rq.getCallingAET()), from.getHostAddress());
            throw new AAssociateRJ(AAssociateRJ.RESULT_REJECTED_PERMANENT, AAssociateRJ.SOURCE_SERVICE_USER,
                    AAssociateRJ.REASON_CALLING_AET_NOT_RECOGNIZED);
        }
        if (!CentralAccess.accepts(c, rq.getCalledAET())) {
            LOG.log(Level.WARNING, "Association refusée : destination {0} inconnue (émetteur {1})",
                    LogText.printable(rq.getCalledAET()), LogText.printable(rq.getCallingAET()));
            throw new AAssociateRJ(AAssociateRJ.RESULT_REJECTED_PERMANENT, AAssociateRJ.SOURCE_SERVICE_USER,
                    AAssociateRJ.REASON_CALLED_AET_NOT_RECOGNIZED);
        }
        return super.makeAAssociateAC(as, rq, userIdentity);
    }
}
