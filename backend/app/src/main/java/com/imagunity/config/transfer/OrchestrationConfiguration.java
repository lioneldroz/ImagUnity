package com.imagunity.config.transfer;

import com.imagunity.api.transfer.ConsoleEvents;
import com.imagunity.api.transfer.ConsoleProperties;
import com.imagunity.api.transfer.NotifyingInboundRepository;
import com.imagunity.api.transfer.NotifyingTransferRepository;
import com.imagunity.config.FormerSettings;
import com.imagunity.config.Lifecycle;
import com.imagunity.config.Phases;
import com.imagunity.configuration.CentralRules;
import com.imagunity.configuration.ReloadablePriority;
import com.imagunity.dicom.restore.DicomRestorer;
import com.imagunity.domain.exam.StudyRestorer;
import com.imagunity.domain.inbound.InboundRepository;
import com.imagunity.domain.peer.PeerRepository;
import com.imagunity.domain.transfer.TransferRepository;
import com.imagunity.orchestration.MessageSigner;
import com.imagunity.orchestration.PacketEncryption;
import com.imagunity.orchestration.PairingService;
import com.imagunity.orchestration.PeerAuthorization;
import com.imagunity.orchestration.PeerSecurity;
import com.imagunity.orchestration.ReceiveOrchestrator;
import com.imagunity.orchestration.SendOrchestrator;
import com.imagunity.packaging.PackageReader;
import com.imagunity.packaging.StudyPackager;
import com.imagunity.persistence.JdbcInboundRepository;
import com.imagunity.persistence.JdbcPeerRepository;
import com.imagunity.persistence.JdbcTransferRepository;
import com.imagunity.transport.TransportException;
import com.imagunity.transport.TransportPort;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** Persistance (signalée aux consoles), orchestrateurs d'envoi et de réception, appairage. */
@Configuration(proxyBeanMethods = false)
class OrchestrationConfiguration {

    /** Intervalle entre deux reprises des restitutions et accusés en attente. */
    private static final Duration PENDING_EVERY = Duration.ofMinutes(1);
    /** Intervalle entre deux regards sur l'heure de purge de l'historique, et répit entre deux lots. */
    private static final Duration PURGE_CHECK_EVERY = Duration.ofMinutes(1);
    private static final Duration PURGE_PAUSE = Duration.ofMillis(200);
    /** Restitutions simultanées. */
    private static final int RESTORATIONS = 4;
    private static final Logger LOG = LoggerFactory.getLogger(OrchestrationConfiguration.class);

    /** Dépôt SQL ; chaque changement est signalé aux consoles connectées. */
    @Bean
    TransferRepository transferRepository(DataSource dataSource, ConsoleEvents events, ConsoleProperties console,
                                          Clock clock) {
        return new NotifyingTransferRepository(new JdbcTransferRepository(dataSource), events, console, clock);
    }

    @Bean
    PeerRepository peerRepository(DataSource dataSource) {
        return new JdbcPeerRepository(dataSource);
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /** Un seul fil : les étapes des transferts et les événements du transport sont traités dans l'ordre. */
    @Bean(destroyMethod = "shutdown")
    ExecutorService orchestrationExecutor() {
        return Executors.newSingleThreadExecutor(Thread.ofPlatform().name("orchestrateur").daemon().factory());
    }

    /**
     * Restitutions aux PACS : un PACS lent ou figé, qui ne reçoit qu'une étude à la fois, n'en retient qu'une. Chacune
     * occupe sur le disque son paquet déchiffré, puis dépaqueté.
     */
    @Bean(destroyMethod = "shutdown")
    ExecutorService restoringExecutor() {
        return Executors.newFixedThreadPool(RESTORATIONS, Thread.ofPlatform().name("restitution-", 1).daemon()
                .factory());
    }

    /** Essais des PACS injoignables, à part : ils n'attendent pas la fin d'une restitution. */
    @Bean(destroyMethod = "shutdown")
    ExecutorService probeExecutor() {
        return Executors.newSingleThreadExecutor(Thread.ofPlatform().name("essai-pacs").daemon().factory());
    }

    /**
     * Priorité des séries : règles de la configuration centrale, appliquées sans
     * redémarrage ; sans elles, priorité par défaut pour toutes les séries.
     */
    @Bean
    ReloadablePriority seriesPriority(Clock clock, Environment environment) {
        List<String> leftovers = FormerSettings.priority(environment);
        if (!leftovers.isEmpty()) {
            LOG.warn("Réglages locaux de priorité ignorés, à retirer : {}. Les règles de priorité viennent désormais "
                    + "de la configuration centrale (IMAGUNITY_PRIORITY_*)", leftovers);
        }
        return new ReloadablePriority(clock);
    }

    @Bean
    SendOrchestrator sendOrchestrator(TransferRepository transfers, PeerRepository peers, TransportPort transport,
                                      OrchestrationProperties properties, ExecutorService orchestrationExecutor,
                                      Clock clock, ObjectProvider<PeerAuthorization> authorization,
                                      ObjectProvider<MessageSigner> signer,
                                      ObjectProvider<PacketEncryption> encryption, ReloadablePriority priority) {
        return new SendOrchestrator(transfers, peers, new StudyPackager(properties.packagingConfig(), priority),
                transport, properties.outboxDir(), orchestrationExecutor, clock,
                new PeerSecurity(authorization.getObject(), signer.getObject(), encryption.getObject()));
    }

    @Bean
    InboundRepository inboundRepository(DataSource dataSource, ConsoleEvents events) {
        return new NotifyingInboundRepository(new JdbcInboundRepository(dataSource), events);
    }

    /** Restitution aux PACS des routes entrantes de la configuration centrale. */
    @Bean
    StudyRestorer studyRestorer(Environment environment) {
        List<String> leftovers = FormerSettings.restore(environment);
        if (!leftovers.isEmpty()) {
            LOG.warn("Réglages locaux de restitution ignorés, à retirer : {}. Les PACS de restitution et l'AET de la "
                    + "box viennent désormais de la configuration centrale (routes entrantes)", leftovers);
        }
        return new DicomRestorer();
    }

    @Bean
    ReceiveOrchestrator receiveOrchestrator(InboundRepository inbound, PeerRepository peers, TransportPort transport,
                                            StudyRestorer restorer, RestoreProperties properties,
                                            ExecutorService orchestrationExecutor,
                                            ExecutorService restoringExecutor, ExecutorService probeExecutor,
                                            Clock clock,
                                            ObjectProvider<PeerAuthorization> authorization,
                                            ObjectProvider<MessageSigner> signer,
                                            ObjectProvider<PacketEncryption> encryption) {
        return new ReceiveOrchestrator(inbound, peers, transport,
                new PackageReader(properties.maxUnpackedSize().toBytes()), restorer, properties.inboxDir(),
                properties.maxInboundFileSize().toBytes(), orchestrationExecutor, restoringExecutor, probeExecutor,
                clock,
                new PeerSecurity(authorization.getObject(), signer.getObject(), encryption.getObject()));
    }

    @Bean
    PairingService pairingService(PeerRepository peers, TransportPort transport, OrchestrationProperties properties,
                                  Clock clock) {
        return new PairingService(peers, transport, clock, properties.pairingTimeout());
    }

    /**
     * Démarre l'appairage et les orchestrateurs, puis rattrape les arrivées que le client de transport a reçues
     * pendant que la box était arrêtée (sans quoi un fichier proposé à ce moment ne serait jamais accepté).
     */
    @Bean
    SmartLifecycle orchestrationLifecycle(SendOrchestrator orchestrator, ReceiveOrchestrator receiver,
                                          PairingService pairing, TransportPort transport, HistoryPurge purge) {
        PendingReceptions pending = new PendingReceptions(receiver, PENDING_EVERY);
        return new Lifecycle(Phases.ORCHESTRATION, () -> {
            pairing.start();
            orchestrator.start();
            receiver.start();
            try {
                transport.catchUp();
            } catch (TransportException e) {
                LOG.warn("Rattrapage des arrivées impossible : {}", e.getMessage());
            }
            pending.start();
            purge.start();
        }, () -> {
            purge.stop();
            pending.stop();
        });
    }

    /** Durée de conservation et heure de purge de la configuration centrale ; heure locale de la box. */
    @Bean
    HistoryPurge historyPurge(ObjectProvider<CentralRules> rules, SendOrchestrator sender,
                              ReceiveOrchestrator receiver, Clock clock) {
        return new HistoryPurge(rules.getObject()::history, List.of(sender::purge, receiver::purgeTransfers),
                receiver::purgeFiles, clock, ZoneId.systemDefault(), PURGE_CHECK_EVERY, PURGE_PAUSE);
    }
}
