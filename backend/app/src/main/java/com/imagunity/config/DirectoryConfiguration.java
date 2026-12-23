package com.imagunity.config;

import com.imagunity.api.box.BoxProperties;
import com.imagunity.api.directory.EnrollmentProgress;
import com.imagunity.configuration.CentralRules;
import com.imagunity.configuration.ReloadablePriority;
import com.imagunity.dicom.DicomEcho;
import com.imagunity.dicom.input.DicomStoreScp;
import com.imagunity.dicom.restore.DicomRestorer;
import com.imagunity.directory.BoxEntry;
import com.imagunity.directory.DirectoryClient;
import com.imagunity.directory.EntryVerifier;
import com.imagunity.directory.KeyFiles;
import com.imagunity.directory.LocalDirectory;
import com.imagunity.directory.RecognitionVerifier;
import com.imagunity.directory.SignedRead;
import com.imagunity.directory.TpmSeal;
import com.imagunity.domain.exam.StudyRestorer;
import com.imagunity.domain.peer.PeerRepository;
import com.imagunity.orchestration.BoxIdentity;
import com.imagunity.orchestration.DirectoryPacketEncryption;
import com.imagunity.orchestration.DirectoryPeerAuthorization;
import com.imagunity.orchestration.MessageSigner;
import com.imagunity.orchestration.PacketEncryption;
import com.imagunity.orchestration.PairingService;
import com.imagunity.orchestration.PeerAuthorization;
import com.imagunity.orchestration.PeerHandshake;
import com.imagunity.persistence.JdbcDirectoryStore;
import com.imagunity.transport.TransportPort;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Annuaire signé, obligatoire : clé épinglée du responsable, identité de la box, vue locale de l'annuaire et sa
 * synchronisation, poignée de main avec les partenaires, autorisation, chiffrement applicatif des paquets,
 * configuration centrale.
 */
@Configuration(proxyBeanMethods = false)
class DirectoryConfiguration {

    /** Démarre après l'orchestration : la poignée de main s'abonne au transport après l'appairage. */
    static final int PHASE = OrchestrationConfiguration.PHASE + 1;

    /** Vue locale de l'annuaire : chargée avant l'orchestration et le rattrapage des messages. */
    static final int CACHE_PHASE = OrchestrationConfiguration.PHASE - 1;

    private static final Logger LOG = LoggerFactory.getLogger(DirectoryConfiguration.class);

    /** Clé du responsable, épinglée : son empreinte doit être celle confirmée hors bande par l'installateur. */
    @Bean
    KeyFiles.OrganizationPublicKey organizationKey(DirectoryProperties properties) throws IOException {
        if (properties.organizationKey() == null || properties.url() == null) {
            throw new IllegalStateException("Annuaire obligatoire : indiquer son service et la clé du responsable "
                    + "(IMAGUNITY_DIRECTORY_URL, IMAGUNITY_DIRECTORY_ORGANIZATION_KEY)");
        }
        KeyFiles.OrganizationPublicKey key = KeyFiles.readPinnedOrganization(properties.organizationKey(),
                properties.organizationCode(), "IMAGUNITY_DIRECTORY_ORGANIZATION_CODE");
        LOG.info("Annuaire de l'organisation « {} » : clé du responsable épinglée ({})", key.organization(),
                key.key().shortCode());
        return key;
    }

    /** Identité de la box : créée au premier démarrage, puis relue. */
    @Bean
    BoxIdentity boxIdentity(DirectoryProperties properties) throws IOException {
        BoxIdentityFiles files = new BoxIdentityFiles(properties.identityFile());
        return properties.identityTpm()
                ? files.loadOrCreate(properties.passphrase(),
                        new TpmSeal(properties.identityFile(), properties.identityTpmPcrs()))
                : files.loadOrCreate(properties.passphrase());
    }

    @Bean
    JdbcDirectoryStore directoryStore(DataSource dataSource) {
        return new JdbcDirectoryStore(dataSource);
    }

    @Bean
    LocalDirectory localDirectory(KeyFiles.OrganizationPublicKey key, JdbcDirectoryStore store, Clock clock,
            @Value("${imagunity.directory.freshness-max-age:48h}")
            Duration freshnessMaxAge) {
        // Le cache est relu au démarrage du cycle de vie, une fois les migrations de la base faites.
        // Fédération : reconnaissances signées par le responsable et entrées des partenaires, gardées dans le même
        // cache (un identifiant de box n'appartient qu'à une organisation).
        return new LocalDirectory(new EntryVerifier(key.organization(), key.key(), store, clock), store, clock)
                .federate(new RecognitionVerifier(key.organization(), key.key(), store), store)
                .checkFreshness(key.organization(), key.key(), freshnessMaxAge);
    }

    /** Annonces et accusés signés par cette box, vérifiés avec l'annuaire à la réception. */
    @Bean
    MessageSigner messageSigner(BoxIdentity identity, LocalDirectory directory) {
        return new MessageSigner(identity, directory);
    }

    /**
     * Paquets chiffrés pour la box destinataire, avec les clés de chiffrement de son entrée d'annuaire. Le chiffrement
     * est obligatoire : une box encore réglée pour accepter les paquets en clair refuse de démarrer, plutôt que
     * d'ignorer ce réglage en silence.
     */
    @Bean
    PacketEncryption packetEncryption(LocalDirectory directory, BoxIdentity identity, Environment environment) {
        FormerSettings.refuseClearPackets(environment);
        return new DirectoryPacketEncryption(directory, identity);
    }

    @Bean
    PeerAuthorization peerAuthorization(LocalDirectory directory, BoxIdentity identity) {
        return new DirectoryPeerAuthorization(directory, identity.boxId());
    }

    @Bean
    PeerHandshake peerHandshake(PeerRepository peers, TransportPort transport, BoxIdentity identity,
                                LocalDirectory directory, ExecutorService orchestrationExecutor, Clock clock,
                                OrchestrationProperties orchestration) {
        return new PeerHandshake(peers, transport, identity, directory, orchestrationExecutor, clock,
                orchestration.pairingTimeout());
    }

    @Bean
    DirectoryClient directoryClient(DirectoryProperties properties, BoxIdentity identity) {
        // Lectures signées par la box : elles passent la lecture réservée de l'annuaire une fois la box enrôlée.
        return new DirectoryClient(properties.url(), Duration.ofSeconds(10)).readAs(new SignedRead(identity.boxId().toString(), identity.keys()));
    }

    /**
     * Charge la vue locale de l'annuaire (entrées vérifiées gardées en base) avant le démarrage de l'orchestration :
     * les messages rejoués par le rattrapage du transport, ou arrivés dès l'abonnement, sont vérifiés avec elle. Sans
     * cela, un accusé arrivé pendant l'arrêt de la box serait refusé, faute d'entrée pour son émetteur.
     */
    @Bean
    SmartLifecycle directoryCacheLifecycle(LocalDirectory directory) {
        return new SmartLifecycle() {
            private volatile boolean running;

            @Override
            public void start() {
                directory.load();
                running = true;
            }

            @Override
            public void stop() {
                running = false;
            }

            @Override
            public boolean isRunning() {
                return running;
            }

            @Override
            public int getPhase() {
                return CACHE_PHASE;
            }
        };
    }

    /**
     * Configuration centralisée : documents signés par le responsable, lus avec l'annuaire, appliqués sans
     * redémarrage. Ses règles de priorité et son bloc DICOM sont les seuls : la box n'a pas de règles locales. L'ancien
     * bloc de routage par champ ({@code routing}) n'est plus appliqué.
     */
    @Bean
    CentralRules centralRules(BoxIdentity identity, KeyFiles.OrganizationPublicKey key, LocalDirectory directory,
                              CentralConfigurationProperties properties, Clock clock, ReloadablePriority priority,
                              Environment environment) {
        FormerSettings.refuseRemovedSwitches(environment);
        CentralRules rules = new CentralRules(identity.boxId(), key.organization(), key.key(), properties.file(),
                clock, () -> directory.entry(identity.boxId()).map(BoxEntry::groups));
        rules.load();
        priority.central(rules::priority);
        return rules;
    }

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

    /** Mise en service de la box, montrée par la console : organisation, annuaire, demande d'enrôlement. */
    @Bean
    EnrollmentProgress enrollmentProgress(KeyFiles.OrganizationPublicKey key,
                                                            DirectoryProperties properties) {
        return new EnrollmentProgress(key.organization(), key.key().shortCode(),
                String.valueOf(properties.url()), properties.enrollmentCode() != null
                && !properties.enrollmentCode().isBlank());
    }

    /** Envoi automatique de la demande d'enrôlement, tant que la box n'est pas dans l'annuaire. */
    @Bean
    AutomaticEnrollment automaticEnrollment(LocalDirectory directory, DirectoryClient client, BoxIdentity identity,
                                            TransportPort transport, BoxProperties box,
                                            DirectoryProperties properties, Clock clock,
                                            EnrollmentProgress progress) {
        try {
            return new AutomaticEnrollment(directory, client, identity, transport, box.name(),
                    properties.enrollmentCode(), clock, progress);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("IMAGUNITY_DIRECTORY_ENROLLMENT_CODE : " + e.getMessage(), e);
        }
    }

    /** Synchronisation périodique (la première au démarrage), puis nouvelle poignée de main avec les non-liés. */
    @Bean
    SmartLifecycle directoryLifecycle(LocalDirectory directory, DirectoryClient client, PeerHandshake handshake,
                                      DirectoryProperties properties, ExecutorService orchestrationExecutor,
                                      CentralRules rules, BoxIdentity identity, AutomaticEnrollment enrollment,
                                      DeviceChecks devices, AutomaticPairing pairing,
                                      KeyFiles.OrganizationPublicKey key, Clock clock) {
        TestRequests tests = new TestRequests(identity.boxId(), key.organization(), key.key(), clock);
        DirectorySync sync = new DirectorySync(directory, client, handshake, orchestrationExecutor, rules,
                identity.keys(), enrollment, devices, pairing, tests);
        return new DirectoryPolling(sync, handshake, client, identity.boxId(), properties.syncInterval());
    }
}
