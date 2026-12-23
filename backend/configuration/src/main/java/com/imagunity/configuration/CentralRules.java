package com.imagunity.configuration;

import com.imagunity.configuration.KnownDocuments.Verified;
import com.imagunity.directory.CentralConfiguration;
import com.imagunity.directory.DirectoryClient;
import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.HybridPublicKey;
import com.imagunity.directory.NodeCheck;
import com.imagunity.directory.SignedDocument;
import com.imagunity.domain.storage.DurableFiles;
import com.imagunity.rules.DicomRouting;
import com.imagunity.rules.PriorityRules;
import com.imagunity.rules.PrioritySource;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Configuration centralisée appliquée par cette box (docs/reference/configuration-centralisee.md).
 *
 * <ul>
 *   <li>À chaque lecture de l'annuaire, les documents publiés sont vérifiés avec la clé épinglée du responsable ; la
 *       box retient le document de numéro le plus haut qui la vise, s'il est plus récent que celui qu'elle applique.</li>
 *   <li>Ses règles sont compilées ; un document dont une règle est invalide est refusé,
 *       les règles précédentes restent en vigueur, et le refus est visible dans la console et remonté à l'annuaire.</li>
 *   <li>Un document plus ancien que celui appliqué n'est jamais appliqué (pas de retour en arrière imposé par un
 *       serveur compromis), sauf si la box n'est plus visée par ce dernier : elle prend alors le plus récent de ceux
 *       qui la visent, et reprend le premier si elle est de nouveau visée. Le document appliqué est gardé sur disque
 *       et revérifié au démarrage.</li>
 *   <li>La box n'a pas d'autre configuration : sans bloc de priorité, toutes les séries ont la priorité par défaut ;
 *       sans bloc DICOM, elle n'accepte ni ne restitue rien.</li>
 * </ul>
 */
public final class CentralRules implements CentralConfigurationStatus {

    private static final Logger LOG = LoggerFactory.getLogger(CentralRules.class);
    /** Version appliquée. */
    record Applied(CentralConfiguration configuration, PriorityRules priority, DicomRouting dicom, Instant appliedAt) {
    }

    private final UUID boxId;
    private final ConfigurationFile file;
    private final Clock clock;
    private volatile Applied applied;
    /** Document appliqué (JSON signé), ou {@code null}. */
    private String appliedDocument;
    /**
     * Document enregistré qui ne s'est pas revérifié au démarrage (horloge en retard, règle devenue invalide après une
     * mise à jour du logiciel…) : gardé sur le disque, et son numéro peut de nouveau s'appliquer à la lecture suivante
     * de l'annuaire. Sans cela, le plancher anti-retour (son numéro) l'écarterait jusqu'au document suivant du
     * responsable, et la box resterait sans configuration.
     */
    private String unverifiedDocument;
    private Instant storedAt;
    private final KnownDocuments known;
    private volatile long refused;
    private volatile String refusal;
    private volatile Instant checkedAt;
    private volatile String error;
    private final ConfigurationReports reports;

    /** Groupes de cette box, d'après son entrée d'annuaire vérifiée ; vide si cette entrée est indisponible. */
    private final Supplier<Optional<List<String>>> groups;
    /** Plus haute version déjà appliquée. */
    private volatile long floor;

    public CentralRules(UUID boxId, String organization, HybridPublicKey organizationKey, Path file, Clock clock) {
        this(boxId, organization, organizationKey, file, clock, () -> Optional.of(List.of()));
    }

    /**
     * @param groups groupes de cette box, lus dans son entrée d'annuaire à chaque examen des documents ; vide si
     *               l'entrée est indisponible (pas encore reçue, ou plus ancienne que celle annoncée par la preuve de
     *               fraîcheur) : la box ne se croit pas pour autant retirée de ses groupes
     */
    public CentralRules(UUID boxId, String organization, HybridPublicKey organizationKey, Path file, Clock clock,
                        Supplier<Optional<List<String>>> groups) {
        this(boxId, organization, organizationKey, file, clock, groups, DurableFiles::force);
    }

    CentralRules(UUID boxId, String organization, HybridPublicKey organizationKey, Path file, Clock clock,
                 Supplier<Optional<List<String>>> groups, DurableFiles.Flusher flusher) {
        this.groups = groups;
        this.boxId = boxId;
        this.file = new ConfigurationFile(file, flusher);
        this.clock = clock;
        this.known = new KnownDocuments(organization, organizationKey, clock);
        this.reports = new ConfigurationReports(boxId, clock);
    }

    /** Relit le document appliqué avant l'arrêt, revérifié ; ignoré (avec avertissement) s'il ne l'est plus. */
    public synchronized void load() {
        try {
            ConfigurationFile.State stored = file.read().orElse(null);
            if (stored == null) {
                return;
            }
            floor = stored.floor();
            storedAt = stored.appliedAt();
            known.restore(stored.seen());
            if (stored.document() == null) {
                return;
            }
            CentralConfiguration configuration;
            ConfigurationCompiler.Compiled rules;
            try {
                configuration = known.verify(SignedDocument.fromJson(stored.document())).configuration();
                rules = ConfigurationCompiler.compile(configuration);
            } catch (RuntimeException e) {
                unverifiedDocument = stored.document();
                LOG.warn("Configuration centrale enregistrée invalide ({}) : aucune configuration jusqu'à la "
                        + "prochaine lecture de l'annuaire", e.getMessage());
                return;
            }
            applied = new Applied(configuration, rules.priority(), rules.dicom(), stored.appliedAt());
            appliedDocument = stored.document();
            floor = Math.max(floor, configuration.sequence());
            LOG.info("Configuration centrale {} en vigueur (appliquée le {})", configuration.describe(),
                    stored.appliedAt());
        } catch (IOException | RuntimeException e) {
            LOG.warn("Configuration centrale enregistrée illisible ou invalide ({}) : aucune configuration "
                    + "jusqu'à la prochaine lecture de l'annuaire", e.getMessage());
        }
    }

    /**
     * Examine les documents publiés et applique le plus récent qui vise cette box.
     *
     * @return vrai si une nouvelle version a été appliquée
     */
    public synchronized boolean synchronize(List<SignedDocument> documents) {
        checkedAt = clock.instant();
        error = null;
        Optional<List<String>> knownGroups = groups.get();
        List<String> boxGroups = knownGroups.orElse(List.of());
        Applied current0 = applied;
        boolean dropped = false;
        // Groupes inconnus (entrée indisponible un instant) : la configuration appliquée reste. L'abandonner fermerait
        // l'entrée DICOM jusqu'au retour de l'entrée.
        if (knownGroups.isPresent() && current0 != null && !current0.configuration().target().includes(boxId, boxGroups)) {
            // Box retirée du groupe visé (entrée réémise et signée par le responsable) : le document le plus récent
            // qui la vise encore s'applique, sinon aucun : entrée DICOM fermée.
            LOG.info("Configuration centrale n° {} : cette box n'est plus visée (groupes {})",
                    current0.configuration().sequence(), boxGroups);
            applied = null;
            appliedDocument = null;
            dropped = true;
        }
        // Box sans configuration : un document publié qu'elle n'a jamais vu ne compte que s'il est plus récent que tout
        // ce qu'elle a déjà appliqué. L'annuaire ne peut pas ressortir un ancien document pour l'imposer.
        boolean onlyNewer = applied == null && !dropped && unverifiedDocument == null;
        List<Verified> published = known.verified(documents).stream()
                .filter(d -> !onlyNewer || d.sequence() > floor || known.contains(d)).toList();
        boolean learned = false;
        for (Verified document : published) {
            learned |= known.add(document);
        }
        // Les documents déjà vus comptent aussi : l'annuaire ne choisit pas en les cachant, et une box remise dans un
        // groupe reprend le plus récent qui la vise, même déjà appliqué.
        // Jamais plus ancien que le document en vigueur, ni que celui enregistré mais non revérifié au démarrage (son
        // propre numéro reste admis).
        long current = applied != null ? applied.configuration().sequence()
                : unverifiedDocument != null ? floor - 1 : 0;
        List<Verified> candidates = Stream.concat(known.all().stream(), published.stream())
                .filter(d -> d.configuration().target().includes(boxId, boxGroups))
                .filter(d -> d.sequence() > current)
                .sorted(Comparator.comparingLong(Verified::sequence).reversed()).toList();
        for (Verified found : candidates) {
            CentralConfiguration candidate = found.configuration();
            ConfigurationCompiler.Compiled rules;
            try {
                rules = ConfigurationCompiler.compile(candidate);
            } catch (IllegalArgumentException e) {
                if (candidate.sequence() > refused) {
                    refused = candidate.sequence();
                    refusal = e.getMessage();
                    LOG.warn("Configuration centrale n° {} refusée, la configuration en vigueur reste appliquée : {}",
                            candidate.sequence(), e.getMessage());
                }
                continue;
            }
            Instant now = clock.instant();
            applied = new Applied(candidate, rules.priority(), rules.dicom(), now);
            appliedDocument = found.document().toJson();
            unverifiedDocument = null;
            floor = Math.max(floor, candidate.sequence());
            if (candidate.sequence() > refused) {
                // Refus dépassé : le responsable a publié depuis une version valide.
                refused = 0;
                refusal = null;
            }
            save(now);
            LOG.info("Configuration centrale {} appliquée{}", candidate.describe(), candidate.author() == null ? ""
                    : " (par " + candidate.author() + (candidate.comment() == null ? "" : " : " + candidate.comment())
                    + ")");
            return true;
        }
        if (dropped) {
            LOG.info("Aucune autre configuration centrale ne vise cette box : entrée DICOM fermée, priorité par "
                    + "défaut");
            save(clock.instant());
            return true;
        }
        if (learned) {
            save(storedAt);
        }
        return false;
    }

    /** Erreur de lecture des documents (annuaire injoignable…) : la configuration en vigueur reste appliquée. */
    public synchronized void failed(String reason) {
        checkedAt = clock.instant();
        error = reason;
    }

    private void save(Instant at) {
        storedAt = at;
        try {
            file.write(new ConfigurationFile.State(appliedDocument != null ? appliedDocument : unverifiedDocument, at,
                    floor, known.toJson()));
        } catch (IOException e) {
            LOG.warn("Configuration centrale non enregistrée ({}) : elle sera relue à la prochaine lecture de "
                    + "l'annuaire après un redémarrage", e.getMessage());
        }
    }

    /** Règles de priorité centrales, si la version appliquée en fixe. */
    public Optional<PrioritySource.Snapshot> priority() {
        Applied a = applied;
        if (a == null || a.priority() == null) {
            return Optional.empty();
        }
        return Optional.of(new PrioritySource.Snapshot(a.priority(), "configuration centrale n° "
                + a.configuration().sequence(), a.appliedAt(), refusal));
    }

    /** Configuration DICOM centrale, si la version appliquée en fixe une. */
    public Optional<DicomRouting> dicom() {
        Applied a = applied;
        return a == null ? Optional.empty() : Optional.ofNullable(a.dicom());
    }

    @Override
    public View status() {
        Applied a = applied;
        List<String> boxGroups = groups.get().orElse(List.of());
        if (a == null) {
            return new View(0, null, null, null, null, false, false, List.of(), refused, refusal, checkedAt, error,
                    boxGroups, null);
        }
        CentralConfiguration c = a.configuration();
        List<String> formerRouting = c.routing() == null ? List.of() : c.routing().rules().stream()
                .map(r -> r.name() + " → " + String.join(", ", r.to())).toList();
        return new View(c.sequence(), c.issuedAt(), c.author(), c.comment(), a.appliedAt(), a.priority() != null,
                c.routing() != null, formerRouting, refused, refusal, checkedAt, error, boxGroups,
                a.dicom() == null ? null : Dicom.of(a.dicom(), reports.nodeChecks()));
    }

    /**
     * Lit les documents de configuration publiés, applique le plus récent qui vise la box, puis rend compte à
     * l'annuaire si c'est dû. Une erreur de lecture est gardée pour la console ; les règles en vigueur restent.
     */
    public void synchronizeWith(DirectoryClient client, HybridKeyPair boxKeys) {
        synchronizeWith(client, boxKeys, () -> { });
    }

    /**
     * Comme {@link #synchronizeWith(DirectoryClient, HybridKeyPair)}, avec une étape entre l'application et le compte
     * rendu (essais de connexion des appareils d'une configuration tout juste appliquée).
     */
    public void synchronizeWith(DirectoryClient client, HybridKeyPair boxKeys, Runnable beforeReport) {
        try {
            synchronize(client.fetchConfigurations());
        } catch (DirectoryException e) {
            failed(e.getMessage());
            LOG.debug("Configuration centrale non lue : {}", e.getMessage());
            return;
        }
        try {
            beforeReport.run();
        } catch (RuntimeException e) {
            LOG.warn("Essais des appareils DICOM en échec : {}", e.getMessage());
        }
        reports.due(status(), boxKeys).ifPresent(report -> {
            try {
                client.report(report);
                reports.received();
            } catch (DirectoryException e) {
                LOG.debug("Compte rendu de configuration non remis : {}", e.getMessage());
            }
        });
    }

    /** Une demande d'essai vient d'être traitée : le compte rendu suivant part tout de suite, et la nomme. */
    public void answered(String requestId) {
        reports.answered(requestId);
    }

    /** État des appareils DICOM du site, joint au compte rendu (essais de connexion, envois reçus). */
    public void nodeChecks(Supplier<List<NodeCheck>> checks) {
        reports.nodeChecks(checks);
    }
}
