package com.imagunity.config;

import com.imagunity.api.box.BoxProperties;
import com.imagunity.api.directory.EnrollmentProgress;
import com.imagunity.configuration.CentralRules;
import com.imagunity.configuration.ReloadablePriority;
import com.imagunity.dicom.input.DicomStoreScp;
import com.imagunity.dicom.restore.DicomRestorer;
import com.imagunity.directory.BoxEntry;
import com.imagunity.directory.DirectoryClient;
import com.imagunity.directory.EntryVerifier;
import com.imagunity.directory.KeyFiles;
import com.imagunity.directory.LocalDirectory;
import com.imagunity.directory.Recognition;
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
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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

    /**
     * Nœuds et routes DICOM de la configuration centralisée : entrée DICOM, choix des PACS de restitution, appairage
     * automatique des box désignées. Sans bloc DICOM dans la configuration appliquée, ni entrée ni restitution.
     */
    @Bean
    CentralDicom centralDicom(CentralRules rules,
                              PeerRepository peers, LocalDirectory directory,
                              BoxIdentity identity, PairingService pairing,
                              TransportPort transport, Clock clock,
                              ObjectProvider<DicomStoreScp> scp,
                              ObjectProvider<StudyRestorer>
                                      restorer) {
        CentralDicom dicom = new CentralDicom(rules::dicom, peers, directory, identity.boxId(), pairing,
                transport.addressKind(), clock);
        scp.ifAvailable(s -> s.central(dicom::input));
        rules.nodeChecks(dicom::checks);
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
                                      CentralDicom dicom,
                                      KeyFiles.OrganizationPublicKey key, Clock clock) {
        return new SmartLifecycle() {
            private ScheduledExecutorService scheduler;
            private Thread wakeUp;

            @Override
            public void start() {
                handshake.start();
                ScheduledThreadPoolExecutor s = new ScheduledThreadPoolExecutor(1,
                        Thread.ofPlatform().name("annuaire").daemon().factory());
                s.setExecuteExistingDelayedTasksAfterShutdownPolicy(false); // à l'arrêt, un réveil en attente est perdu
                scheduler = s;
                TestRequests tests = new TestRequests(identity.boxId(), key.organization(), key.key(), clock);
                Runnable sync = () -> synchronizeAll(directory, client, handshake, orchestrationExecutor, rules,
                        identity, enrollment, dicom, tests);
                s.scheduleWithFixedDelay(sync, 0, properties.syncInterval().toMillis(), TimeUnit.MILLISECONDS);
                // Réveil par l'annuaire : une lecture tout de suite, une seule en attente à la fois.
                AtomicBoolean pending = new AtomicBoolean();
                Runnable wake = () -> {
                    if (pending.compareAndSet(false, true)) {
                        try {
                            s.execute(() -> {
                                pending.set(false);
                                sync.run();
                            });
                        } catch (RejectedExecutionException e) {
                            pending.set(false); // box en cours d'arrêt
                        }
                    }
                };
                wakeUp = Thread.ofPlatform().name("annuaire-reveil").daemon()
                        .start(new DirectoryWakeUp(client, identity.boxId(), wake));
            }

            @Override
            public void stop() {
                wakeUp.interrupt();
                wakeUp = null;
                finish(scheduler);
                scheduler = null;
            }

            @Override
            public boolean isRunning() {
                return scheduler != null;
            }

            @Override
            public int getPhase() {
                return PHASE;
            }
        };
    }

    /** Délai laissé à l'arrêt pour finir la lecture en cours. */
    private static final Duration FINISH = Duration.ofSeconds(10);

    /**
     * Arrête les lectures. Celle en cours finit sans être interrompue : H2 fermerait la base à toute la box si une
     * écriture l'était.
     */
    private static void finish(ScheduledExecutorService scheduler) {
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(FINISH.toSeconds(), TimeUnit.SECONDS)) {
                LOG.warn("Lecture de l'annuaire encore en cours après {} s : l'arrêt continue", FINISH.toSeconds());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Une lecture périodique de l'annuaire, puis de la configuration centrale. Une erreur imprévue est journalisée
     * sans sortir de la tâche : une exception non rattrapée arrêterait définitivement la planification (plus de
     * révocations ni de configurations reçues jusqu'au redémarrage de la box).
     */
    static void synchronizeAll(LocalDirectory directory, DirectoryClient client, PeerHandshake handshake,
                               Executor executor, CentralRules rules, BoxIdentity identity,
                               AutomaticEnrollment enrollment) {
        synchronizeAll(directory, client, handshake, executor, rules, identity, enrollment, null);
    }

    static void synchronizeAll(LocalDirectory directory, DirectoryClient client, PeerHandshake handshake,
                               Executor executor, CentralRules rules, BoxIdentity identity,
                               AutomaticEnrollment enrollment, CentralDicom dicom) {
        synchronizeAll(directory, client, handshake, executor, rules, identity, enrollment, dicom, null);
    }

    /**
     * Avec {@code tests}, une demande d'essai du responsable fait essayer tout de suite chaque destination, et le compte
     * rendu part aussitôt en la nommant.
     */
    static void synchronizeAll(LocalDirectory directory, DirectoryClient client, PeerHandshake handshake,
                               Executor executor, CentralRules rules, BoxIdentity identity,
                               AutomaticEnrollment enrollment, CentralDicom dicom, TestRequests tests) {
        try {
            synchronize(directory, client, handshake, executor);
        } catch (RuntimeException e) {
            LOG.error("Lecture de l'annuaire en échec, nouvel essai au prochain intervalle", e);
        }
        if (enrollment != null) {
            try {
                enrollment.submitIfNeeded();
            } catch (RuntimeException e) {
                LOG.error("Envoi de la demande d'enrôlement en échec, nouvel essai au prochain intervalle", e);
            }
        }
        if (rules != null) {
            try {
                rules.synchronizeWith(client, identity.keys(), dicom == null ? () -> { } : () -> {
                    Optional<String> asked = tests == null ? Optional.empty() : tests.next(client);
                    dicom.checkDestinations(asked.isPresent());
                    asked.ifPresent(rules::answered);
                });
            } catch (RuntimeException e) {
                LOG.error("Lecture de la configuration centrale en échec, nouvel essai au prochain intervalle", e);
            }
        }
        if (dicom != null) {
            try {
                dicom.pairMissing();
            } catch (RuntimeException e) {
                LOG.error("Appairage automatique en échec, nouvel essai au prochain intervalle", e);
            }
        }
    }

    static void synchronize(LocalDirectory directory, DirectoryClient client, PeerHandshake handshake,
                            Executor executor) {
        client.reading(() -> read(directory, client));
        executor.execute(handshake::greetUnbound);
    }

    private static void read(LocalDirectory directory, DirectoryClient client) {
        // Preuve de fraîcheur d'abord : plus ancienne que les entrées lues ensuite, elle n'en signale aucune à tort.
        if (directory.freshnessChecked()) {
            directory.synchronizeFreshness(client::fetchFreshness);
        }
        LocalDirectory.SyncStatus status = directory.synchronize(client::fetch);
        if (status.error() == null) {
            LOG.debug("Annuaire lu : {} entrée(s) retenue(s), {} écartée(s)", status.accepted(), status.rejected());
        }
        if (directory.federated()) {
            directory.synchronizeRecognitions(client::fetchRecognitions);
            for (Recognition r : directory.activeRecognitions()) {
                String partner = r.partner().fingerprint();
                directory.synchronizePartnerFreshness(partner, () -> client.fetchPartnerFreshness(partner));
                directory.synchronizePartner(partner, () -> client.fetchPartnerEntries(partner));
            }
        }
        if (directory.incomplete()) {
            // Lecture par différence en défaut d'après la preuve de fraîcheur : la prochaine lecture est complète.
            client.resetCursors();
        }
    }
}
