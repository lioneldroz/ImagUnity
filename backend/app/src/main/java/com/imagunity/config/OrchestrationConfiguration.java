package com.imagunity.config;

import com.imagunity.api.transfer.ConsoleEvents;
import com.imagunity.api.transfer.ConsoleProperties;
import com.imagunity.api.transfer.NotifyingInboundRepository;
import com.imagunity.api.transfer.NotifyingTransferRepository;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** Persistance (signalée aux consoles), orchestrateurs d'envoi et de réception, appairage. */
@Configuration(proxyBeanMethods = false)
class OrchestrationConfiguration {

    /** Démarre avant l'entrée DICOM (phase par défaut), qui peut lui signaler des études reprises. */
    static final int PHASE = SmartLifecycle.DEFAULT_PHASE - 100;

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

    /** Ancienne règle de priorité locale, lue seulement pour la signaler. */
    record FormerPriorityRule(String name) {
    }

    /**
     * Anciens réglages locaux de priorité encore présents (règles, fichier, priorité par défaut) : ignorés, signalés au
     * démarrage pour qu'on les retire. Lus comme Spring les lisait, y compris en variables d'environnement indexées
     * ({@code IMAGUNITY_PRIORITY_RULES_0_NAME}).
     */
    static java.util.List<String> leftoverPrioritySettings(Environment environment) {
        Binder binder = Binder.get(environment);
        java.util.List<String> found = new java.util.ArrayList<>();
        // IMAGUNITY_PRIORITY_DEFAULT était repris sous ce nom exact par la configuration par défaut ;
        // IMAGUNITY_PRIORITY_FILE se lit aussi sous le nom imagunity.priority.file.
        for (String key : java.util.List.of("IMAGUNITY_PRIORITY_DEFAULT", "imagunity.priority.default-priority",
                "imagunity.priority.file")) {
            String value = environment.getProperty(key);
            if (value != null && !value.isBlank()) {
                found.add(key);
            }
        }
        if (binder.bind("imagunity.priority.rules", Bindable.listOf(FormerPriorityRule.class))
                .map(rules -> !rules.isEmpty()).orElse(false)) {
            found.add("imagunity.priority.rules");
        }
        return found;
    }

    /**
     * Priorité des séries : règles de la configuration centrale ({@link DirectoryConfiguration}), appliquées sans
     * redémarrage ; sans elles, priorité par défaut pour toutes les séries.
     */
    @Bean
    ReloadablePriority seriesPriority(Clock clock, Environment environment) {
        java.util.List<String> leftovers = leftoverPrioritySettings(environment);
        if (!leftovers.isEmpty()) {
            LOG.warn("Réglages locaux de priorité ignorés, à retirer : {}. Les règles de priorité viennent désormais de "
                    + "la configuration centrale (IMAGUNITY_PRIORITY_*)", leftovers);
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

    /** Anciens réglages locaux de la restitution (PACS et AET de la box), remplacés par la configuration centrale. */
    static final java.util.List<String> REMOVED_RESTORE_SETTINGS = java.util.List.of("IMAGUNITY_PACS_HOST",
            "IMAGUNITY_PACS_PORT", "IMAGUNITY_PACS_AET", "IMAGUNITY_BOX_AET", "imagunity.restore.pacs-host",
            "imagunity.restore.pacs-port", "imagunity.restore.pacs-aet", "imagunity.restore.box-aet");

    /** Anciens réglages de restitution encore présents : ignorés, signalés au démarrage pour qu'on les retire. */
    static java.util.List<String> leftoverRestoreSettings(Environment environment) {
        return REMOVED_RESTORE_SETTINGS.stream().filter(key -> {
            String value = environment.getProperty(key);
            return value != null && !value.isBlank();
        }).toList();
    }

    /** Restitution aux PACS des routes entrantes de la configuration centrale ({@link DirectoryConfiguration}). */
    @Bean
    StudyRestorer studyRestorer(Environment environment) {
        java.util.List<String> leftovers = leftoverRestoreSettings(environment);
        if (!leftovers.isEmpty()) {
            LOG.warn("Réglages locaux de restitution ignorés, à retirer : {}. Les PACS de restitution et l'AET de la "
                    + "box viennent désormais de la configuration centrale (routes entrantes)", leftovers);
        }
        return new DicomRestorer();
    }

    @Bean
    ReceiveOrchestrator receiveOrchestrator(InboundRepository inbound, PeerRepository peers, TransportPort transport,
                                            StudyRestorer restorer, RestoreProperties properties,
                                            ExecutorService orchestrationExecutor, Clock clock,
                                            ObjectProvider<PeerAuthorization> authorization,
                                            ObjectProvider<MessageSigner> signer,
                                            ObjectProvider<PacketEncryption> encryption) {
        return new ReceiveOrchestrator(inbound, peers, transport,
                new PackageReader(properties.maxUnpackedSize().toBytes()), restorer, properties.inboxDir(),
                properties.maxInboundFileSize().toBytes(), orchestrationExecutor, clock,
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
                                          PairingService pairing, TransportPort transport) {
        return new SmartLifecycle() {
            private volatile boolean running;

            @Override
            public void start() {
                pairing.start();
                orchestrator.start();
                receiver.start();
                try {
                    transport.catchUp();
                } catch (TransportException e) {
                    LOG.warn("Rattrapage des arrivées impossible : {}", e.getMessage());
                }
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
                return PHASE;
            }
        };
    }
}
