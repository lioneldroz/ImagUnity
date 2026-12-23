package com.imagunity.configuration;

import com.imagunity.directory.CentralConfiguration;
import com.imagunity.directory.ConfigurationReport;
import com.imagunity.directory.DirectoryClient;
import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.HybridPublicKey;
import com.imagunity.directory.NodeCheck;
import com.imagunity.directory.SignedDocument;
import com.imagunity.domain.storage.DurableFiles;
import com.imagunity.rules.DicomCondition;
import com.imagunity.rules.DicomRouting;
import com.imagunity.rules.PriorityRules;
import com.imagunity.rules.PrioritySource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

/**
 * Configuration centralisée appliquée par cette box (docs/reference/configuration-centralisee.md).
 *
 * <ul>
 *   <li>À chaque lecture de l'annuaire, les documents publiés sont vérifiés avec la clé épinglée du responsable ; la
 *       box retient le document de numéro le plus haut qui la vise, s'il est plus récent que celui qu'elle applique.</li>
 *   <li>Ses règles sont compilées comme la configuration locale ; un document dont une règle est invalide est refusé,
 *       les règles précédentes restent en vigueur, et le refus est visible dans la console et remonté à l'annuaire.</li>
 *   <li>Un document plus ancien que celui appliqué n'est jamais appliqué (pas de retour en arrière imposé par un
 *       serveur compromis), sauf si la box n'est plus visée par ce dernier : elle prend alors le plus récent de ceux
 *       qui la visent, et reprend le premier si elle est de nouveau visée. Le document appliqué est gardé sur disque
 *       et revérifié au démarrage.</li>
 *   <li>Les règles centrales l'emportent sur les règles locales ; un bloc absent du document (priorité ou routage)
 *       laisse les règles locales en vigueur.</li>
 * </ul>
 */
public final class CentralRules implements CentralConfigurationStatus {

    private static final Logger LOG = LoggerFactory.getLogger(CentralRules.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Compte rendu renvoyé au moins à cet intervalle, même sans changement. */
    static final Duration REPORT_EVERY = Duration.ofHours(1);

    /**
     * État gardé sur disque.
     *
     * @param document  document appliqué, ou {@code null} (configuration locale)
     * @param appliedAt date d'application
     * @param floor     plus haute version déjà appliquée : une box sans configuration n'applique un document de numéro
     *                  inférieur ou égal que si elle l'a déjà vu ({@code seen})
     * @param seen      documents vérifiés déjà vus (les {@value #REMEMBERED} plus récents), pour le repli
     */
    record Stored(String document, Instant appliedAt, Long floor, List<String> seen) {

        Stored(String document, Instant appliedAt, Long floor) {
            this(document, appliedAt, floor, null);
        }
    }

    /**
     * Documents vérifiés gardés en mémoire : quand la box n'est plus visée par le document appliqué, elle se replie
     * sur le plus récent de ceux qu'elle a déjà vus et qui la visent encore, et un service d'annuaire compromis ne
     * peut pas lui en faire appliquer un plus ancien en cachant les autres.
     */
    static final int REMEMBERED = 32;

    /** Version appliquée. */
    record Applied(CentralConfiguration configuration, PriorityRules priority, DicomRouting dicom, Instant appliedAt) {
    }

    /**
     * État pour la console et le compte rendu.
     *
     * @param sequence  version appliquée, ou 0 (configuration locale)
     * @param issuedAt  date d'émission de la version appliquée
     * @param author    auteur déclaré
     * @param comment   motif déclaré
     * @param appliedAt date d'application
     * @param priority  vrai si la version fixe les règles de priorité
     * @param routing   vrai si elle contient l'ancien bloc de routage, ignoré
     * @param refused   version refusée plus récente que celle appliquée, ou 0
     * @param refusal   raison du refus
     * @param checkedAt dernière lecture des documents publiés
     * @param error     dernière erreur de lecture (annuaire injoignable…)
     */
    public record Snapshot(long sequence, Instant issuedAt, String author, String comment, Instant appliedAt,
                           boolean priority, boolean routing, long refused, String refusal, Instant checkedAt,
                           String error) {
    }

    private final UUID boxId;
    private final String organization;
    private final HybridPublicKey organizationKey;
    private final Path file;
    private final Clock clock;
    private final DurableFiles.Flusher flusher;
    private volatile Applied applied;
    /** Document appliqué (JSON signé), ou {@code null}. */
    private String appliedDocument;
    /**
     * Document enregistré qui ne s'est pas revérifié au démarrage (horloge en retard, règle devenue invalide après une
     * mise à jour du logiciel…) : gardé sur le disque, et son numéro peut de nouveau s'appliquer à la lecture suivante
     * de l'annuaire. Sans cela, le plancher anti-retour (son numéro) l'écarterait à jamais, au profit des règles
     * locales, jusqu'au document suivant du responsable.
     */
    private String unverifiedDocument;
    private Instant storedAt;
    /** Documents vérifiés déjà vus, par numéro. */
    private final java.util.TreeMap<Long, Candidate> seen = new java.util.TreeMap<>();
    /** Documents écartés déjà signalés au journal, parmi ceux de la dernière lecture. */
    private final Set<SignedDocument> discarded = new HashSet<>();
    private volatile long refused;
    private volatile String refusal;
    private volatile Instant checkedAt;
    private volatile String error;
    private Instant reportedAt;
    private String reportedState;
    /** État décrit par le dernier compte rendu préparé : c'est lui que l'annuaire accuse, pas l'état du moment. */
    private String preparedState;
    private volatile Supplier<List<NodeCheck>> nodeChecks = List::of;
    /** Dernière demande d'essai traitée, reprise dans le compte rendu. */
    private volatile String answered;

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
        this.flusher = flusher;
        this.groups = groups;
        this.boxId = boxId;
        this.organization = organization;
        this.organizationKey = organizationKey;
        this.file = file;
        this.clock = clock;
    }

    /** Relit le document appliqué avant l'arrêt, revérifié ; ignoré (avec avertissement) s'il ne l'est plus. */
    public synchronized void load() {
        if (!Files.exists(file)) {
            return;
        }
        try {
            Stored stored = JSON.readValue(Files.readString(file, StandardCharsets.UTF_8), Stored.class);
            floor = stored.floor() == null ? 0 : stored.floor();
            storedAt = stored.appliedAt();
            for (String json : stored.seen() == null ? List.<String>of() : stored.seen()) {
                try {
                    verified(SignedDocument.fromJson(json)).ifPresent(this::remember);
                } catch (RuntimeException e) {
                    LOG.warn("Document de configuration gardé illisible : écarté ({})", e.getMessage());
                }
            }
            if (stored.document() == null) {
                return;
            }
            CentralConfiguration configuration;
            ConfigurationCompiler.Compiled rules;
            try {
                configuration = CentralConfiguration.verify(SignedDocument.fromJson(stored.document()), organization,
                        organizationKey, clock);
                rules = ConfigurationCompiler.compile(configuration);
            } catch (RuntimeException e) {
                unverifiedDocument = stored.document();
                LOG.warn("Configuration centrale enregistrée invalide ({}) : configuration locale en vigueur jusqu'à "
                        + "la prochaine lecture de l'annuaire", e.getMessage());
                return;
            }
            applied = new Applied(configuration, rules.priority(), rules.dicom(), stored.appliedAt());
            appliedDocument = stored.document();
            floor = Math.max(floor, configuration.sequence());
            LOG.info("Configuration centrale {} en vigueur (appliquée le {})", configuration.describe(),
                    stored.appliedAt());
        } catch (IOException | RuntimeException e) {
            LOG.warn("Configuration centrale enregistrée illisible ou invalide ({}) : configuration locale en vigueur "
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
        Optional<List<String>> known = groups.get();
        List<String> boxGroups = known.orElse(List.of());
        Applied current0 = applied;
        boolean dropped = false;
        // Groupes inconnus (entrée indisponible un instant) : la configuration appliquée reste. L'abandonner fermerait
        // l'entrée DICOM jusqu'au retour de l'entrée.
        if (known.isPresent() && current0 != null && !current0.configuration().target().includes(boxId, boxGroups)) {
            // Box retirée du groupe visé (entrée réémise et signée par le responsable) : le document le plus récent
            // qui la vise encore s'applique, sinon la configuration locale.
            LOG.info("Configuration centrale n° {} : cette box n'est plus visée (groupes {})",
                    current0.configuration().sequence(), boxGroups);
            applied = null;
            appliedDocument = null;
            dropped = true;
        }
        // Box sans configuration : un document publié qu'elle n'a jamais vu ne compte que s'il est plus récent que tout
        // ce qu'elle a déjà appliqué. L'annuaire ne peut pas ressortir un ancien document pour l'imposer.
        boolean onlyNewer = applied == null && !dropped && unverifiedDocument == null;
        List<Candidate> published = documents.stream().map(this::verified).flatMap(Optional::stream)
                .filter(c -> !onlyNewer || c.configuration().sequence() > floor
                        || seen.containsKey(c.configuration().sequence())).toList();
        discarded.retainAll(new HashSet<>(documents));
        boolean learned = false;
        for (Candidate candidate : published) {
            learned |= remember(candidate);
        }
        // Les documents déjà vus comptent aussi : l'annuaire ne choisit pas en les cachant, et une box remise dans un
        // groupe reprend le plus récent qui la vise, même déjà appliqué.
        java.util.Map<Long, Candidate> pool = new java.util.HashMap<>(seen);
        published.forEach(c -> pool.putIfAbsent(c.configuration().sequence(), c));
        // Jamais plus ancien que le document en vigueur, ni que celui enregistré mais non revérifié au démarrage (son
        // propre numéro reste admis).
        long current = applied != null ? applied.configuration().sequence()
                : unverifiedDocument != null ? floor - 1 : 0;
        List<Candidate> candidates = pool.values().stream()
                .filter(c -> c.configuration().target().includes(boxId, boxGroups))
                .filter(c -> c.configuration().sequence() > current)
                .sorted(Comparator.comparingLong((Candidate c) -> c.configuration().sequence()).reversed()).toList();
        for (Candidate found : candidates) {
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
            LOG.info("Aucune autre configuration centrale ne vise cette box : configuration locale en vigueur");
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

    private record Candidate(SignedDocument document, CentralConfiguration configuration) {
    }

    private Optional<Candidate> verified(SignedDocument document) {
        try {
            return Optional.of(new Candidate(document, CentralConfiguration.verify(document, organization,
                    organizationKey, clock)));
        } catch (DirectoryException e) {
            if (discarded.add(document)) {
                LOG.warn("Document de configuration écarté : {}", e.getMessage());
            }
            return Optional.empty();
        }
    }

    /** Retient un document vérifié ; @return vrai s'il est nouveau et gardé */
    private boolean remember(Candidate candidate) {
        long sequence = candidate.configuration().sequence();
        if (seen.containsKey(sequence) || seen.size() >= REMEMBERED && sequence < seen.firstKey()) {
            return false;
        }
        seen.put(sequence, candidate);
        while (seen.size() > REMEMBERED) {
            seen.pollFirstEntry();
        }
        return true;
    }

    private void save(Instant at) {
        storedAt = at;
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(temp, JSON.writeValueAsString(new Stored(
                    appliedDocument != null ? appliedDocument : unverifiedDocument, at, floor,
                    seen.values().stream().map(c -> c.document().toJson()).toList())), StandardCharsets.UTF_8);
            // Contenu puis nom forcés sur le disque : après une coupure de courant, un fichier vide ferait oublier la
            // configuration appliquée et la plus haute version déjà appliquée.
            flusher.force(temp);
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            flusher.force(file.toAbsolutePath().getParent());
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

    /** Lignes lisibles de la configuration DICOM centrale (console). */
    static List<String> describe(DicomRouting d) {
        return describe(d, java.util.Map.of());
    }

    private static final java.time.format.DateTimeFormatter SEEN = java.time.format.DateTimeFormatter
            .ofPattern("dd/MM HH:mm").withZone(java.time.ZoneId.systemDefault());

    /** Ce que la box a constaté d'un nœud : essai de connexion, envoi reçu, connexion refusée. */
    static String seen(NodeCheck c) {
        if (c == null) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        if (c.echoAt() != null) {
            text.append(c.echoError() == null ? " — C-ECHO réussi le " + SEEN.format(c.echoAt())
                    : " — C-ECHO en échec le " + SEEN.format(c.echoAt()) + " : " + c.echoError());
        }
        if (c.receivedAt() != null) {
            text.append(" — envoi reçu le ").append(SEEN.format(c.receivedAt()));
        }
        if (c.refusedAt() != null) {
            text.append(" — connexion refusée depuis ").append(c.refusedFrom()).append(" le ")
                    .append(SEEN.format(c.refusedAt()));
        }
        return text.toString();
    }

    static List<String> describe(DicomRouting d, java.util.Map<String, NodeCheck> checks) {
        List<String> lines = new java.util.ArrayList<>();
        if (d.aet() != null) {
            lines.add("AET de la box : " + d.aet());
        }
        d.nodes().values().stream().sorted(Comparator.comparing(DicomRouting.Node::name)).forEach(n -> lines.add(
                "Nœud " + n.name() + " (" + n.aet() + (n.host() == null ? "" : ", " + n.host()
                        + (n.port() == null ? "" : ":" + n.port())) + ") : " + (n.source() && n.destination()
                        ? "source et destination" : n.source() ? "source" : "destination") + seen(checks.get(n.name()))));
        d.outgoing().forEach(r -> lines.add("Route sortante " + r.name() + " : " + (r.fromAets().isEmpty()
                ? "toute source" : String.join(", ", r.fromAets())) + (r.calledAet() == null ? ""
                : " vers " + r.calledAet()) + filter(r.condition()) + " → " + r.to().size() + " box"));
        d.incoming().forEach(r -> lines.add("Route entrante " + r.name() + " : " + (r.from().isEmpty()
                ? "toute box" : r.from().size() + " box") + filter(r.condition()) + " → "
                + String.join(", ", r.to())));
        return lines;
    }

    private static String filter(DicomCondition condition) {
        return condition.isAlways() ? "" : " [" + condition.describe() + "]";
    }

    public Snapshot snapshot() {
        Applied a = applied;
        CentralConfiguration c = a == null ? null : a.configuration();
        return new Snapshot(c == null ? 0 : c.sequence(), c == null ? null : c.issuedAt(),
                c == null ? null : c.author(), c == null ? null : c.comment(), a == null ? null : a.appliedAt(),
                a != null && a.priority() != null, c != null && c.routing() != null, refused, refusal,
                checkedAt, error);
    }

    @Override
    public View status() {
        Snapshot s = snapshot();
        Applied a = applied;
        CentralConfiguration.Routing former = a == null ? null : a.configuration().routing();
        List<String> routingRules = former == null ? List.of() : former.rules().stream().map(r -> r.name() + " → "
                + String.join(", ", r.to())).toList();
        return new View(true, s.sequence(), s.issuedAt(), s.author(), s.comment(), s.appliedAt(), s.priority(),
                s.routing(), routingRules, s.refused(), s.refusal(), s.checkedAt(), s.error(),
                groups.get().orElse(List.of()), dicom().map(d -> describe(d, checksByNode())).orElse(List.of()),
                dicom().map(d -> devices(d, checksByNode())).orElse(null));
    }

    private java.util.Map<String, NodeCheck> checksByNode() {
        return nodeChecks.get().stream().collect(java.util.stream.Collectors.toMap(NodeCheck::node, c -> c,
                (a, b) -> a));
    }

    /** Configuration DICOM centrale structurée pour la console : appareils (avec leur état), envois, réceptions. */
    static CentralConfigurationStatus.Dicom devices(DicomRouting d, java.util.Map<String, NodeCheck> checks) {
        java.util.Map<String, String> nameByAet = new java.util.HashMap<>();
        d.nodes().values().forEach(n -> nameByAet.putIfAbsent(n.aet(), n.name()));
        java.util.function.Function<DicomCondition, String> filter = c ->
                c.isAlways() ? null : c.describe();
        return new CentralConfigurationStatus.Dicom(d.aet(),
                d.nodes().values().stream().map(n -> new CentralConfigurationStatus.Node(n.name(), n.aet(), n.host(),
                        n.port(), n.source(), n.destination(), checks.get(n.name()))).toList(),
                d.outgoing().stream().map(r -> new CentralConfigurationStatus.Route(r.name(), r.fromAets().stream()
                        .map(aet -> nameByAet.getOrDefault(aet, aet)).sorted().toList(), r.calledAet(),
                        filter.apply(r.condition()), r.to().stream().map(UUID::toString).toList())).toList(),
                d.incoming().stream().map(r -> new CentralConfigurationStatus.Route(r.name(), r.from().stream()
                        .map(UUID::toString).sorted().toList(), null, filter.apply(r.condition()), r.to())).toList(),
                NodeCheck.ECHO_EVERY.toMinutes());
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
        reportIfDue(boxKeys).ifPresent(report -> {
            try {
                client.report(report);
                reported();
            } catch (DirectoryException e) {
                LOG.debug("Compte rendu de configuration non remis : {}", e.getMessage());
            }
        });
    }

    /**
     * Compte rendu à envoyer à l'annuaire : à chaque changement d'état, et au moins une fois par heure ; vide sinon.
     */
    public synchronized Optional<SignedDocument> reportIfDue(HybridKeyPair boxKeys) {
        Snapshot s = snapshot();
        List<NodeCheck> checks = nodeChecks.get();
        String answer = answered;
        String state = state(s, checks, answer);
        Instant now = clock.instant();
        if (state.equals(reportedState) && reportedAt != null && now.isBefore(reportedAt.plus(REPORT_EVERY))) {
            return Optional.empty();
        }
        preparedState = state;
        return Optional.of(ConfigurationReport.of(boxId, s.sequence(), s.appliedAt(), s.refused(), s.refusal(), now)
                .withNodes(checks).withAnswered(answer).sign(boxKeys));
    }

    /** Une demande d'essai vient d'être traitée : le compte rendu suivant part tout de suite, et la nomme. */
    public void answered(String requestId) {
        this.answered = requestId;
    }

    /** État des appareils DICOM du site, joint au compte rendu (essais de connexion, envois reçus). */
    public void nodeChecks(Supplier<List<NodeCheck>> checks) {
        this.nodeChecks = checks;
    }

    private static String state(Snapshot s, List<NodeCheck> checks, String answer) {
        StringBuilder state = new StringBuilder(s.sequence() + "/" + s.refused() + "/" + answer);
        checks.forEach(c -> state.append('|').append(c.state()));
        return state.toString();
    }

    /** Le dernier compte rendu préparé par {@link #reportIfDue} a été reçu par l'annuaire. */
    public synchronized void reported() {
        reportedAt = clock.instant();
        reportedState = preparedState;
    }
}
