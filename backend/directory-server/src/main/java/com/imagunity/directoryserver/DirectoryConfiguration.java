package com.imagunity.directoryserver;

import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.KeyFiles;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directory.SignedRead;
import com.imagunity.directoryserver.configuration.AdminService;
import com.imagunity.directoryserver.configuration.ConfigurationService;
import com.imagunity.directoryserver.configuration.ConfigurationStore;
import com.imagunity.directoryserver.enrollment.EnrollmentService;
import com.imagunity.directoryserver.enrollment.EnrollmentStore;
import com.imagunity.directoryserver.entries.EntryStore;
import com.imagunity.directoryserver.entries.PublicationService;
import com.imagunity.directoryserver.entries.PublishedBoxes;
import com.imagunity.directoryserver.federation.FreshnessService;
import com.imagunity.directoryserver.federation.PartnerDirectories;
import com.imagunity.directoryserver.federation.PartnerReader;
import com.imagunity.directoryserver.federation.PartnerRelay;
import com.imagunity.directoryserver.federation.PartnerStore;
import com.imagunity.directoryserver.federation.RecognitionService;
import com.imagunity.directoryserver.federation.RecognitionStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Clé de l'organisation, services et tâche périodique. */
@Configuration(proxyBeanMethods = false)
class DirectoryConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(DirectoryConfiguration.class);

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    KeyFiles.OrganizationPublicKey organizationKey(DirectoryServerProperties properties) throws IOException {
        if (properties.organizationKey() == null) {
            throw new IllegalStateException("Clé publique de l'organisation non configurée "
                    + "(IMAGUNITY_DIRECTORY_ORGANIZATION_KEY)");
        }
        KeyFiles.OrganizationPublicKey key = KeyFiles.readOrganizationPublic(properties.organizationKey());
        // Clé épinglée, comme au relais et dans les box : un fichier remplacé en chemin, ou celui d'une autre
        // organisation, se voit dès le démarrage au lieu de faire refuser chaque dépôt.
        String actual = key.key().shortCode();
        if (!key.key().hasShortCode(properties.organizationCode())) {
            throw new IllegalStateException("Empreinte du responsable non confirmée : la clé installée ("
                    + properties.organizationKey() + ", organisation « " + key.organization() + " ») a l'empreinte "
                    + actual + " ; après l'avoir vérifiée hors bande avec le responsable, la recopier dans "
                    + "IMAGUNITY_DIRECTORY_ORGANIZATION_CODE (site central : EMPREINTE_RESPONSABLE)");
        }
        LOG.info("Annuaire de l'organisation « {} » : clé du responsable épinglée ({})", key.organization(), actual);
        return key;
    }

    @Bean
    PublicationService publicationService(EntryStore store, EnrollmentStore enrollments,
                                          KeyFiles.OrganizationPublicKey key, Clock clock) {
        return new PublicationService(store, key.organization(), key.key(), clock, enrollments::delete);
    }

    @Bean
    PublishedBoxes publishedBoxes(EntryStore entries, KeyFiles.OrganizationPublicKey key, Clock clock) {
        return new PublishedBoxes(entries, key.organization(), key.key(), clock);
    }

    @Bean
    EnrollmentService enrollmentService(EnrollmentStore store, PublishedBoxes boxes, Clock clock) {
        return new EnrollmentService(store, boxes, clock);
    }

    @Bean
    ConfigurationService configurationService(ConfigurationStore store, PublishedBoxes boxes,
                                              KeyFiles.OrganizationPublicKey key, Clock clock) {
        return new ConfigurationService(store, boxes, key.organization(), key.key(), clock);
    }

    @Bean
    AdminService adminService(ConfigurationService configurations, ConfigurationStore store, PublishedBoxes boxes,
                              KeyFiles.OrganizationPublicKey key, Clock clock) {
        return new AdminService(configurations, store, boxes, key.organization(), clock);
    }

    @Bean
    RecognitionService recognitionService(RecognitionStore store, KeyFiles.OrganizationPublicKey key, Clock clock) {
        return new RecognitionService(store, key.organization(), key.key(), clock);
    }

    @Bean
    PartnerRelay partnerRelay(PartnerStore store, RecognitionService recognitions, Clock clock) {
        return new PartnerRelay(store, recognitions, clock);
    }

    @Bean
    PartnerReader partnerReader(PartnerStore store, RecognitionService recognitions, Clock clock,
                                KeyFiles.OrganizationPublicKey key, DirectoryServerProperties properties)
            throws IOException {
        // Lectures des annuaires partenaires signées par la clé de fraîcheur : elles y passent la lecture réservée.
        SignedRead reader = properties.freshnessKey().isBlank() ? null : new SignedRead(
                SignedRead.ORGANIZATION + key.key().fingerprint(), freshnessKey(properties));
        return new PartnerReader(store, recognitions, PartnerDirectories.http(reader), clock);
    }

    /** Preuve de fraîcheur, si une clé de fraîcheur est configurée. */
    @Bean
    FreshnessService freshnessService(EntryStore entries, RecognitionStore recognitions,
                                      KeyFiles.OrganizationPublicKey key, Clock clock,
                                      DirectoryServerProperties properties) throws IOException {
        HybridKeyPair freshnessKey = null;
        SignedDocument delegation = null;
        if (!properties.freshnessKey().isBlank()) {
            if (properties.freshnessDelegation().isBlank()) {
                throw new IllegalStateException("Clé de fraîcheur sans sa délégation "
                        + "(IMAGUNITY_DIRECTORY_FRESHNESS_DELEGATION)");
            }
            freshnessKey = freshnessKey(properties);
            delegation = SignedDocument.fromJson(Files.readString(Path.of(properties.freshnessDelegation())));
        }
        return new FreshnessService(entries, recognitions, key.organization(), key.key(), freshnessKey, delegation,
                properties.freshnessInterval(), clock);
    }

    private static HybridKeyPair freshnessKey(DirectoryServerProperties properties) throws IOException {
        return KeyFiles.readPrivate(Path.of(properties.freshnessKey()));
    }

    /** Lecture des annuaires des partenaires, au démarrage puis à intervalle régulier. */
    @Bean(destroyMethod = "shutdownNow")
    ScheduledExecutorService partnerSync(PartnerReader partners, DirectoryServerProperties properties) {
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform()
                .name("partenaires").daemon().factory());
        executor.scheduleWithFixedDelay(() -> {
            try {
                partners.refresh();
            } catch (RuntimeException e) {
                LOG.warn("Relais des entrées des partenaires : {}", e.getMessage());
            }
        }, 10, properties.partnerSyncInterval().toSeconds(), TimeUnit.SECONDS);
        return executor;
    }
}
