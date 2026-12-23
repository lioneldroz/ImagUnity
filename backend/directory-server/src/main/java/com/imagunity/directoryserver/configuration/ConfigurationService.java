package com.imagunity.directoryserver.configuration;

import com.imagunity.configuration.ConfigurationCompiler;
import com.imagunity.directory.BoxEntry;
import com.imagunity.directory.CentralConfiguration;
import com.imagunity.directory.ConfigurationReport;
import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.HybridPublicKey;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directoryserver.common.ConflictException;
import com.imagunity.directoryserver.common.InvalidDocumentException;
import com.imagunity.directoryserver.common.Outcome;
import com.imagunity.directoryserver.entries.PublishedBoxes;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.annotation.Transactional;

/**
 * Configuration centralisée côté service d'annuaire : dépôt des documents signés par le responsable (revérifiés,
 * numéros croissants), comptes rendus des box (signés par elles). Le service ne signe rien : la clé du
 * responsable reste hors ligne.
 */
public class ConfigurationService {

    private static final Logger LOG = LoggerFactory.getLogger(ConfigurationService.class);

    private final ConfigurationStore store;
    private final PublishedBoxes boxes;
    private final String organization;
    private final HybridPublicKey organizationKey;
    private final Clock clock;
    /** Documents écartés, déjà signalés dans le journal. */
    private final Set<SignedDocument> discarded = ConcurrentHashMap.newKeySet();

    public ConfigurationService(ConfigurationStore store, PublishedBoxes boxes, String organization,
                                HybridPublicKey organizationKey, Clock clock) {
        this.store = store;
        this.boxes = boxes;
        this.organization = organization;
        this.organizationKey = organizationKey;
        this.clock = clock;
    }

    /** Dépose un document signé ; 409 si son numéro n'est pas le plus haut, ou s'il est pris par un autre document. */
    @Transactional
    public Outcome publish(SignedDocument document) {
        CentralConfiguration configuration = verified(document);
        if (store.find(configuration.sequence()).map(document::equals).orElse(false)) {
            return Outcome.UNCHANGED; // déjà publié : rien à revérifier
        }
        checkPublication(configuration);
        OptionalLong highest = store.highestSequence();
        if (highest.isPresent() && configuration.sequence() <= highest.getAsLong()) {
            throw new ConflictException("Configuration n° " + configuration.sequence()
                    + " refusée : la dernière publiée est la n° " + highest.getAsLong()
                    + " (numéro de version croissant)");
        }
        try {
            store.save(configuration.sequence(), document, configuration.issuedAt(), clock.instant());
        } catch (DuplicateKeyException e) {
            // Même numéro publié au même moment par une autre requête : conflit, comme pour les entrées.
            throw new ConflictException("Une autre configuration n° " + configuration.sequence()
                    + " vient d'être publiée");
        }
        LOG.info("Configuration publiée : {} ({}){}", configuration.describe(),
                configuration.target().all() ? "toute l'organisation" : configuration.target().boxes().size() + " box",
                configuration.author() == null ? "" : ", par " + configuration.author());
        return Outcome.PUBLISHED;
    }

    private CentralConfiguration verified(SignedDocument document) {
        CentralConfiguration configuration;
        try {
            configuration = CentralConfiguration.verify(document, organization, organizationKey, clock);
        } catch (DirectoryException e) {
            throw new InvalidDocumentException(e.getMessage());
        }
        check(configuration);
        return configuration;
    }

    /** Vérifie les règles et la configuration DICOM en les compilant, comme la box le fera. */
    private static ConfigurationCompiler.Compiled check(CentralConfiguration configuration) {
        try {
            return ConfigurationCompiler.compile(configuration);
        } catch (IllegalArgumentException e) {
            throw new InvalidDocumentException("Règle invalide : " + e.getMessage());
        }
    }

    public List<SignedDocument> documents() {
        return store.all();
    }

    /** Enregistre le compte rendu d'une box, signé par elle ; faux s'il est plus ancien que le dernier reçu. */
    @Transactional
    public boolean report(SignedDocument document) {
        ConfigurationReport report;
        try {
            report = ConfigurationReport.verify(document, this::signingKey);
        } catch (DirectoryException e) {
            throw new InvalidDocumentException(e.getMessage());
        }
        if (report.reportedAt().isAfter(clock.instant().plus(Duration.ofMinutes(10)))) {
            throw new InvalidDocumentException("Compte rendu daté du futur");
        }
        boolean saved = store.saveReport(report, document, clock.instant());
        if (saved && report.refusal() != null) {
            LOG.warn("Box {} : configuration n° {} refusée : {}", report.boxId(), report.refused(), report.refusal());
        }
        return saved;
    }

    /** Dernier compte rendu signé d'une box (lu par l'outil du responsable au renouvellement). */
    public Optional<SignedDocument> reportDocument(UUID boxId) {
        return store.reportDocument(boxId);
    }

    private Optional<HybridPublicKey> signingKey(UUID boxId) {
        // Seule une box active rend compte : ni une box révoquée, ni une box dont l'entrée a expiré.
        return boxes.active(boxId).map(BoxEntry::signingKey);
    }

    /** Vérifie un document avant sa publication : règles et configuration DICOM, puis garde-fous. */
    public ConfigurationCompiler.Compiled checkBeforePublication(CentralConfiguration configuration) {
        ConfigurationCompiler.Compiled compiled = check(configuration);
        checkPublication(configuration);
        return compiled;
    }

    /**
     * Garde-fous de publication : filtres qui n'auraient pas l'effet attendu, puis place du document face à ceux déjà
     * publiés ({@link CentralConfiguration#checkPublication}).
     */
    private void checkPublication(CentralConfiguration configuration) {
        try {
            ConfigurationCompiler.requireEffectiveFilters(configuration);
        } catch (IllegalArgumentException e) {
            throw new InvalidDocumentException("Règle invalide : " + e.getMessage());
        }
        try {
            configuration.checkPublication(published(), boxes.all(), clock.instant());
        } catch (DirectoryException e) {
            throw new InvalidDocumentException(e.getMessage());
        }
    }

    /**
     * Documents publiés, décodés, du plus ancien au plus récent. Ceux qui ne se vérifient plus (clé du responsable
     * remplacée) sont écartés, comme le font les box.
     */
    public List<CentralConfiguration> published() {
        // Déjà vérifiés à leur dépôt : une date d'émission dans le futur n'est plus un motif de refus.
        Clock later = Clock.offset(clock, Duration.ofDays(3650));
        return store.all().stream().flatMap(document -> {
            try {
                return Stream.of(CentralConfiguration.verify(document, organization, organizationKey, later));
            } catch (DirectoryException e) {
                if (discarded.add(document)) {
                    LOG.warn("Document de configuration publié écarté : {}", e.getMessage());
                }
                return Stream.empty();
            }
        }).toList();
    }

    /** Numéro de la prochaine configuration. */
    public long nextSequence() {
        return store.highestSequence().orElse(0) + 1;
    }
}
