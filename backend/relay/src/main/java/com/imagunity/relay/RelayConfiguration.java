package com.imagunity.relay;

import com.imagunity.directory.DirectoryClient;
import com.imagunity.directory.EntryVerifier;
import com.imagunity.directory.KeyFiles;
import com.imagunity.directory.LocalDirectory;
import com.imagunity.directory.RecognitionVerifier;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.time.Clock;
import java.time.Duration;
import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Assemblage du relais : clé du responsable épinglée, vue locale de l'annuaire, stockage des morceaux (IU-FILE) et des
 * files de messages (IU-MSG), vérification des requêtes, purge.
 */
@Configuration(proxyBeanMethods = false)
class RelayConfiguration {

    private static final System.Logger LOG = System.getLogger(RelayConfiguration.class.getName());

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /** Clé du responsable, épinglée : son empreinte doit être celle confirmée hors bande. */
    @Bean
    KeyFiles.OrganizationPublicKey organizationKey(RelayProperties properties) throws IOException {
        RelayProperties.Directory directory = properties.directory();
        if (directory.url() == null || directory.organizationKey() == null) {
            throw new IllegalStateException("Relais sans annuaire : IMAGUNITY_RELAY_DIRECTORY_URL et "
                    + "IMAGUNITY_RELAY_ORGANIZATION_KEY sont requis");
        }
        KeyFiles.OrganizationPublicKey key = KeyFiles.readPinnedOrganization(directory.organizationKey(),
                directory.organizationCode(), "IMAGUNITY_RELAY_ORGANIZATION_CODE "
                        + "(site central : EMPREINTE_RESPONSABLE)");
        LOG.log(Level.INFO, "Relais de l''organisation « {0} » : clé du responsable épinglée ({1})",
                key.organization(), key.key().shortCode());
        return key;
    }

    @Bean
    RelayDirectoryStore directoryStore(DataSource dataSource, TransactionTemplate transactions) {
        return new RelayDirectoryStore(dataSource, transactions);
    }

    @Bean
    LocalDirectory localDirectory(KeyFiles.OrganizationPublicKey key, RelayDirectoryStore store, Clock clock,
                                 RelayProperties properties) {
        // Fédération : les box des organisations reconnues par le responsable peuvent déposer des messages dans les
        // files des box locales couvertes par l'accord (et rien d'autre).
        return new LocalDirectory(new EntryVerifier(key.organization(), key.key(), store, clock), store, clock)
                .federate(new RecognitionVerifier(key.organization(), key.key(), store), store)
                .checkFreshness(key.organization(), key.key(), properties.directory().freshnessMaxAge());
    }

    @Bean
    DirectoryClient directoryClient(RelayProperties properties) {
        return new DirectoryClient(properties.directory().url(), Duration.ofSeconds(10))
                .account(properties.directory().account());
    }

    @Bean
    DirectoryReader directoryReader(LocalDirectory directory, DirectoryClient client, RelayProperties properties) {
        return new DirectoryReader(directory, client, properties.directory().syncInterval());
    }

    @Bean
    ReplayStore replayStore(DataSource dataSource, Clock clock) {
        return new ReplayStore(dataSource, clock);
    }

    @Bean
    RelayLease relayLease(DataSource dataSource, Clock clock, RelayProperties properties) {
        LOG.log(Level.INFO, "Instance du relais : {0}", properties.instance());
        return new RelayLease(dataSource, clock, properties.instance());
    }

    @Bean
    RequestAuthenticator requestAuthenticator(LocalDirectory directory, ReplayStore replay, Clock clock,
                                              RateLimitProperties limits) {
        LOG.log(Level.INFO, "Limites de débit : {0} dépôts par minute et par box, {1} pour une box d''une organisation "
                + "partenaire, {2} requêtes mal signées par minute et par adresse", limits.depositsPerMinute(),
                limits.partnerDepositsPerMinute(), limits.failedPerMinute());
        return new RequestAuthenticator(directory, replay, clock, new RequestLimits(new RateLimiter(clock), limits));
    }

    @Bean
    ChunkStore chunkStore(DataSource dataSource) {
        return new ChunkStore(dataSource);
    }

    @Bean
    ChunkFiles chunkFiles(RelayProperties properties) throws IOException {
        return new ChunkFiles(properties.storageDir());
    }

    /** Contenu des morceaux : le disque de {@link ChunkFiles}, ou un stockage S3 partagé par les instances. */
    @Bean
    @Primary
    ChunkContents chunkContents(ChunkFiles files, RelayProperties properties) throws IOException {
        RelayProperties.Storage storage = properties.storage();
        if (!storage.s3()) {
            if (!"disk".equalsIgnoreCase(storage.type())) {
                throw new IllegalStateException("Stockage des morceaux inconnu : " + storage.type() + " (disk ou s3)");
            }
            LOG.log(Level.INFO, "Morceaux sur disque : {0}", files.root());
            return files;
        }
        if (storage.accessKey() == null || storage.secretKey() == null) {
            throw new IllegalStateException("Stockage S3 sans compte : IMAGUNITY_RELAY_S3_ACCESS_KEY et "
                    + "IMAGUNITY_RELAY_S3_SECRET_KEY");
        }
        S3ChunkContents s3 = new S3ChunkContents(S3ChunkContents.client(storage.endpoint(), storage.region(),
                storage.accessKey(), storage.secretKey(), storage.pathStyle()), storage.bucket(), storage.prefix());
        try {
            s3.ensureBucket(storage.startupPatience(), Duration.ofSeconds(2));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Démarrage interrompu", e);
        }
        LOG.log(Level.INFO, "Morceaux sur le stockage {0} ({1})", s3, storage.endpoint());
        return s3;
    }

    @Bean
    ChunkService chunkService(ChunkStore store, ChunkContents contents, RelayProperties properties, Clock clock) {
        return new ChunkService(store, contents, properties, clock);
    }

    @Bean
    QueueStore queueStore(DataSource dataSource) {
        return new QueueStore(dataSource);
    }

    @Bean
    QueueService queueService(QueueStore store, RelayProperties properties, Clock clock, LocalDirectory directory) {
        return new QueueService(store, properties, clock, new ReservedQueues(directory));
    }

    @Bean
    Purge purge(ChunkService chunks, QueueService queues, ReplayStore replay, RelayLease lease) {
        return new Purge(chunks, queues, replay, lease);
    }
}
