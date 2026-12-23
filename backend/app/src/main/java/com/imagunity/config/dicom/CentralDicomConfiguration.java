package com.imagunity.config.dicom;

import com.imagunity.configuration.CentralRules;
import com.imagunity.dicom.DicomEcho;
import com.imagunity.dicom.input.DicomStoreScp;
import com.imagunity.dicom.restore.DicomRestorer;
import com.imagunity.directory.LocalDirectory;
import com.imagunity.domain.exam.StudyRestorer;
import com.imagunity.domain.peer.PeerRepository;
import com.imagunity.orchestration.BoxIdentity;
import com.imagunity.orchestration.PairingService;
import com.imagunity.transport.TransportPort;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Application du bloc DICOM de la configuration centralisée : entrée, restitution, essais des appareils, appairage. */
@Configuration(proxyBeanMethods = false)
class CentralDicomConfiguration {

    /** État des appareils DICOM du site, joint au compte rendu à l'annuaire. */
    @Bean
    DeviceChecks deviceChecks(CentralRules rules, Clock clock) {
        DeviceChecks devices = new DeviceChecks(rules::dicom, clock, DicomEcho::echo);
        rules.nodeChecks(devices::checks);
        return devices;
    }

    /** Appairage automatique des box désignées par les routes de la configuration centralisée. */
    @Bean
    AutomaticPairing automaticPairing(CentralRules rules, PeerRepository peers, LocalDirectory directory,
                                      BoxIdentity identity, PairingService pairing, TransportPort transport,
                                      Clock clock) {
        return new AutomaticPairing(rules::dicom, peers, directory, identity.boxId(), pairing,
                transport.addressKind(), clock);
    }

    /**
     * Nœuds et routes DICOM de la configuration centralisée : entrée DICOM et choix des PACS de restitution. Sans bloc
     * DICOM dans la configuration appliquée, ni entrée ni restitution.
     */
    @Bean
    CentralDicom centralDicom(CentralRules rules, PeerRepository peers, LocalDirectory directory,
                              DeviceChecks devices, ObjectProvider<DicomStoreScp> scp,
                              ObjectProvider<StudyRestorer> restorer) {
        CentralDicom dicom = new CentralDicom(rules::dicom, peers, directory, devices);
        scp.ifAvailable(s -> s.central(dicom::input));
        if (restorer.getIfAvailable() instanceof DicomRestorer r) {
            r.router(dicom::router);
        }
        return dicom;
    }
}
