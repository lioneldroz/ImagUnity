package com.imagunity.configuration;

import com.imagunity.configuration.KnownDocuments.Verified;
import com.imagunity.crypto.HybridKeyPair;
import com.imagunity.crypto.HybridPublicKey;
import com.imagunity.crypto.SignedDocument;
import com.imagunity.crypto.TrustException;
import com.imagunity.directory.CentralConfiguration;
import com.imagunity.directory.DirectoryClient;
import com.imagunity.directory.NodeCheck;
import com.imagunity.directory.SoftwareState;
import com.imagunity.domain.storage.DurableFiles;
import com.imagunity.domain.transfer.HistoryPolicy;
import com.imagunity.rules.DicomRouting;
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
 *       box retient le document de numéro le plus haut qui la vise, s'il est plus récent que celui qu'elle
 *       applique.</li>
 *   <li>Ses règles sont compilées ; un document dont une règle est invalide est refusé, les règles précédentes restent
 *       en vigueur, et le refus est visible dans la console et remonté à l'annuaire.</li>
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

    /** Version appliquée : document vérifié, et ses règles compilées. */
    private record Applied(Verified source, ConfigurationCompiler.Compiled rules, Instant appliedAt) {

        CentralConfiguration configuration() {
            return source.configuration();
        }
    }

    private final UUID boxId;
    private final Clock clock;
    /** Groupes de cette box, d'après son entrée d'annuaire vérifiée ; vide si cette entrée est indisponible. */
    private final Supplier<Optional<List<String>>> groups;
    private final ConfigurationFile file;
    private final KnownDocuments known;
    private final ConfigurationReports reports;

    private volatile Applied applied;
    /**
     * État gardé sur le disque dont le document ne s'est pas revérifié au démarrage (horloge en retard, règle devenue
     * invalide après une mise à jour du logiciel…), ou {@code null}. Son document reste sur le disque, et son numéro
     * peut de nouveau s'appliquer à la lecture suivante de l'annuaire. Sans cela, le plancher anti-retour (son numéro)
     * l'écarterait jusqu'au document suivant du responsable, et la box resterait sans configuration.
     */
    private ConfigurationFile.State unverified;
    /** Plus haute version déjà appliquée. */
    private long floor;
    private volatile long refused;
    private volatile String refusal;
    private volatile Instant checkedAt;
    private volatile String error;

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
        this.boxId = boxId;
        this.clock = clock;
        this.groups = groups;
        this.file = new ConfigurationFile(file, flusher);
        this.known = new KnownDocuments(organization, organizationKey, clock);
        this.reports = new ConfigurationReports(boxId, clock);
    }

    /** Relit le document appliqué avant l'arrêt, revérifié ; ignoré (avec avertissement) s'il ne l'est plus. */
    public synchronized void load() {
        try {
            file.read().ifPresent(this::restore);
        } catch (IOException | RuntimeException e) {
            LOG.warn("Configuration centrale enregistrée illisible ({}) : aucune configuration jusqu'à la prochaine "
                    + "lecture de l'annuaire", e.getMessage());
        }
    }

    private void restore(ConfigurationFile.State stored) {
        floor = stored.floor();
        known.restore(stored.seen());
        if (stored.document() == null) {
            return;
        }
        try {
            Verified source = known.verify(SignedDocument.fromJson(stored.document()));
            applied = new Applied(source, ConfigurationCompiler.compile(source.configuration()), stored.appliedAt());
            floor = Math.max(floor, source.sequence());
            LOG.info("Configuration centrale {} en vigueur (appliquée le {})", source.configuration().describe(),
                    stored.appliedAt());
        } catch (RuntimeException e) {
            unverified = stored;
            LOG.warn("Configuration centrale enregistrée invalide ({}) : aucune configuration jusqu'à la prochaine "
                    + "lecture de l'annuaire", e.getMessage());
        }
    }

    /**
     * Examine les documents publiés et applique le plus récent qui vise cette box.
     *
     * @return vrai si la configuration en vigueur a changé
     */
    synchronized boolean synchronize(List<SignedDocument> documents) {
        checkedAt = clock.instant();
        error = null;
        Optional<List<String>> boxGroups = groups.get();
        Applied current = applied;
        // Groupes inconnus (entrée indisponible un instant) : la configuration appliquée reste. L'abandonner fermerait
        // l'entrée DICOM jusqu'au retour de l'entrée.
        boolean untargeted = current != null && boxGroups.isPresent() && !targets(current.source(), boxGroups.get());
        if (untargeted) {
            // Box retirée du groupe visé (entrée réémise et signée par le responsable).
            LOG.info("Configuration centrale n° {} : cette box n'est plus visée (groupes {})",
                    current.source().sequence(), boxGroups.get());
        }
        List<Verified> published = known.verified(documents);
        if (current == null && unverified == null) {
            // Box sans configuration : un document publié qu'elle n'a jamais vu ne compte que s'il est plus récent que
            // tout ce qu'elle a déjà appliqué. L'annuaire ne peut pas ressortir un ancien document pour l'imposer.
            published = published.stream().filter(d -> d.sequence() > floor || known.contains(d)).toList();
        }
        boolean learned = false;
        for (Verified document : published) {
            learned |= known.add(document);
        }
        // Jamais plus ancien que le document en vigueur, ni que celui qui ne s'est pas revérifié au démarrage (son
        // propre numéro reste admis).
        long above = untargeted ? 0 : current != null ? current.source().sequence()
                : unverified != null ? floor - 1 : 0;
        for (Verified candidate : candidates(published, boxGroups.orElse(List.of()), above)) {
            if (apply(candidate)) {
                return true;
            }
        }
        if (untargeted) {
            LOG.info("Aucune autre configuration centrale ne vise cette box : entrée DICOM fermée, priorité par "
                    + "défaut");
            applied = null;
        }
        if (untargeted || learned) {
            save();
        }
        return untargeted;
    }

    private boolean targets(Verified document, List<String> boxGroups) {
        return document.configuration().target().includes(boxId, boxGroups);
    }

    /**
     * Documents qui visent la box, de numéro supérieur à {@code above}, du plus récent au plus ancien. Ceux déjà vus
     * comptent aussi : l'annuaire ne choisit pas en les cachant, et une box remise dans un groupe reprend le plus
     * récent qui la vise, même déjà appliqué.
     */
    private List<Verified> candidates(List<Verified> published, List<String> boxGroups, long above) {
        return Stream.concat(known.all().stream(), published.stream()).filter(d -> d.sequence() > above)
                .filter(d -> targets(d, boxGroups)).sorted(Comparator.comparingLong(Verified::sequence).reversed())
                .toList();
    }

    /** Applique un document, ou le refuse si une de ses règles est invalide ; @return vrai s'il est appliqué */
    private boolean apply(Verified document) {
        long sequence = document.sequence();
        ConfigurationCompiler.Compiled rules;
        try {
            rules = ConfigurationCompiler.compile(document.configuration());
        } catch (IllegalArgumentException e) {
            if (sequence > refused) {
                refused = sequence;
                refusal = e.getMessage();
                LOG.warn("Configuration centrale n° {} refusée, la configuration en vigueur reste appliquée : {}",
                        sequence, e.getMessage());
            }
            return false;
        }
        applied = new Applied(document, rules, clock.instant());
        unverified = null;
        floor = Math.max(floor, sequence);
        if (sequence > refused) {
            // Refus dépassé : le responsable a publié depuis une version valide.
            refused = 0;
            refusal = null;
        }
        save();
        CentralConfiguration c = document.configuration();
        LOG.info("Configuration centrale {} appliquée{}", c.describe(), c.author() == null ? "" : " (par " + c.author()
                + (c.comment() == null ? "" : " : " + c.comment()) + ")");
        return true;
    }

    /** Erreur de lecture des documents (annuaire injoignable…) : la configuration en vigueur reste appliquée. */
    synchronized void failed(String reason) {
        checkedAt = clock.instant();
        error = reason;
    }

    private void save() {
        Applied a = applied;
        String document = a != null ? a.source().document().toJson()
                : unverified != null ? unverified.document() : null;
        Instant appliedAt = a != null ? a.appliedAt() : unverified != null ? unverified.appliedAt() : null;
        try {
            file.write(new ConfigurationFile.State(document, appliedAt, floor, known.toJson()));
        } catch (IOException e) {
            LOG.warn("Configuration centrale non enregistrée ({}) : elle sera relue à la prochaine lecture de "
                    + "l'annuaire après un redémarrage", e.getMessage());
        }
    }

    /** Règles de priorité centrales, si la version appliquée en fixe. */
    public Optional<PrioritySource.Snapshot> priority() {
        Applied a = applied;
        if (a == null || a.rules().priority() == null) {
            return Optional.empty();
        }
        return Optional.of(new PrioritySource.Snapshot(a.rules().priority(), "configuration centrale n° "
                + a.configuration().sequence(), a.appliedAt(), refusal));
    }

    /** Configuration DICOM centrale, si la version appliquée en fixe une. */
    public Optional<DicomRouting> dicom() {
        Applied a = applied;
        return a == null ? Optional.empty() : Optional.ofNullable(a.rules().dicom());
    }

    /**
     * Conservation de l'historique fixée par la version appliquée, ou par défaut si elle n'en dit rien. Vide tant que
     * la box n'est pas sûre de connaître la dernière décision du responsable : aucune configuration appliquée, ou
     * annuaire pas encore relu depuis le démarrage, ou plus lisible. Une purge ne se rattrape pas.
     */
    public synchronized Optional<HistoryPolicy> history() {
        Applied a = applied;
        return a == null || checkedAt == null || error != null ? Optional.empty() : Optional.of(a.rules().history());
    }

    @Override
    public View status() {
        Applied a = applied;
        List<String> boxGroups = groups.get().orElse(List.of());
        if (a == null) {
            return new View(0, null, null, null, null, false, false, List.of(), refused, refusal, checkedAt, error,
                    boxGroups, null, null);
        }
        CentralConfiguration c = a.configuration();
        List<String> formerRouting = c.routing() == null ? List.of() : c.routing().rules().stream()
                .map(r -> r.name() + " → " + String.join(", ", r.to())).toList();
        return new View(c.sequence(), c.issuedAt(), c.author(), c.comment(), a.appliedAt(),
                a.rules().priority() != null, c.routing() != null, formerRouting, refused, refusal, checkedAt, error,
                boxGroups,
                a.rules().dicom() == null ? null : Dicom.of(a.rules().dicom(), reports.nodeChecks()),
                new History(a.rules().history().keepDays(), a.rules().history().purgeAt().toString(),
                        c.history() != null));
    }

    /**
     * Lit les documents de configuration publiés, applique le plus récent qui vise la box, puis rend compte à
     * l'annuaire si c'est dû. Une erreur de lecture est gardée pour la console ; les règles en vigueur restent.
     *
     * @param beforeReport étape entre l'application et le compte rendu (essais de connexion des appareils d'une
     *                     configuration tout juste appliquée)
     */
    public void synchronizeWith(DirectoryClient client, HybridKeyPair boxKeys, Runnable beforeReport) {
        try {
            synchronize(client.fetchConfigurations());
        } catch (TrustException e) {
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
            } catch (TrustException e) {
                LOG.debug("Compte rendu de configuration non remis : {}", e.getMessage());
            }
        });
    }

    /** Une demande d'essai vient d'être traitée : le compte rendu suivant part tout de suite, et la nomme. */
    public void answered(String requestId) {
        reports.answered(requestId);
    }

    /** Logiciel de la box, lu à chaque compte rendu et joint à lui. */
    public void software(Supplier<SoftwareState> state) {
        reports.software(state);
    }

    /** État des appareils DICOM du site, joint au compte rendu (essais de connexion, envois reçus). */
    public void nodeChecks(Supplier<List<NodeCheck>> checks) {
        reports.nodeChecks(checks);
    }
}
