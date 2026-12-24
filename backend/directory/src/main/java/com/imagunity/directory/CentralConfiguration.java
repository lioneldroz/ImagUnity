package com.imagunity.directory;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.imagunity.crypto.HybridKeyPair;
import com.imagunity.crypto.HybridPublicKey;
import com.imagunity.crypto.Json;
import com.imagunity.crypto.SignedDocument;
import com.imagunity.crypto.Suite;
import com.imagunity.crypto.TrustException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Document de configuration centralisée (docs/reference/configuration-centralisee.md) : règles de priorité et de routage des
 * box, signées par le responsable de l'organisation, publiées par le service d'annuaire et appliquées par chaque box
 * visée, sans redémarrage.
 *
 * <ul>
 *   <li>Signé comme les entrées de l'annuaire (suite {@code IU1}, octets exacts) par la clé du responsable, qui reste
 *       hors ligne.</li>
 *   <li>{@code sequence} croît pour toute l'organisation : une box applique le document de numéro le plus haut qui la
 *       vise, et refuse tout document plus ancien que celui qu'elle applique (pas de retour en arrière imposé).</li>
 *   <li>{@code type} distingue ce document d'une entrée de box : l'un ne peut pas passer pour l'autre.</li>
 * </ul>
 *
 * @param type         {@link #TYPE}
 * @param suite        {@code IU1}
 * @param organization organisation
 * @param target       box visées
 * @param sequence     numéro de version, croissant pour l'organisation
 * @param issuedAt     date d'émission
 * @param author       auteur du changement (pour l'audit), facultatif
 * @param comment      motif du changement, facultatif
 * @param priority     règles de priorité des séries, ou {@code null} : priorité par défaut pour toutes
 * @param routing      ancien routage par champ DICOM, que les box à jour ignorent, ou {@code null}
 * @param dicom        nœuds DICOM du site et routes source → destination, ou {@code null} : aucun envoi admis
 * @param history      conservation de l'historique des transferts, ou {@code null} : durée et heure par défaut
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CentralConfiguration(String type, String suite, String organization, Target target, long sequence,
                                   Instant issuedAt,
                                   @JsonInclude(JsonInclude.Include.NON_NULL) String author,
                                   @JsonInclude(JsonInclude.Include.NON_NULL) String comment,
                                   @JsonInclude(JsonInclude.Include.NON_NULL) Priority priority,
                                   @JsonInclude(JsonInclude.Include.NON_NULL) Routing routing,
                                   @JsonInclude(JsonInclude.Include.NON_NULL) Dicom dicom,
                                   @JsonInclude(JsonInclude.Include.NON_NULL) History history) {

    /** Document sans bloc DICOM (antérieur aux nœuds et routes centralisés). */
    public CentralConfiguration(String type, String suite, String organization, Target target, long sequence,
                                Instant issuedAt, String author, String comment, Priority priority, Routing routing) {
        this(type, suite, organization, target, sequence, issuedAt, author, comment, priority, routing, null, null);
    }

    /**
     * Nœud DICOM du site de la box : PACS, modalité, station.
     *
     * @param name        nom du nœud dans la configuration (minuscules, chiffres, tirets)
     * @param aet         son AET
     * @param host        son adresse : obligatoire pour une destination ; pour une source, l'association doit en venir
     * @param port        son port DICOM (destination)
     * @param source      il peut envoyer à la box
     * @param destination la box peut lui restituer des examens reçus
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Node(String name, String aet, @JsonInclude(JsonInclude.Include.NON_NULL) String host,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Integer port, Boolean source, Boolean destination) {

        /** Rôle absent : non. */
        public Node {
            source = Boolean.TRUE.equals(source);
            destination = Boolean.TRUE.equals(destination);
        }
    }

    /**
     * Route d'une source vers des destinations, avec un filtre DICOM facultatif ({@code and}, {@code or}).
     * <ul>
     *   <li>sortante : {@code from} = noms de nœuds sources (vide : toutes), {@code calledAet} = AET appelé par la
     *       source (facultatif), {@code to} = identifiants des box destinataires ;</li>
     *   <li>entrante : {@code from} = identifiants des box émettrices (vide : toutes), {@code to} = noms de nœuds
     *       destinations.</li>
     * </ul>
     * La première route qui correspond s'applique.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Route(String name,
                        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> from,
                        @JsonInclude(JsonInclude.Include.NON_NULL) String calledAet,
                        @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> and,
                        @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> or,
                        List<String> to) {

        public Route {
            from = from == null ? List.of() : List.copyOf(from);
            and = and == null ? Map.of() : Map.copyOf(and);
            or = or == null ? Map.of() : Map.copyOf(or);
            to = to == null ? List.of() : List.copyOf(to);
            calledAet = calledAet == null || calledAet.isBlank() ? null : calledAet.strip();
        }
    }

    /**
     * Configuration DICOM d'une box : ses nœuds et ses routes. Elle fixe seule les émetteurs autorisés, les
     * destinations et les PACS de restitution.
     *
     * @param aet      AET de la box (appelé par les sources, et sous lequel elle restitue), ou {@code null}
     * @param nodes    nœuds du site
     * @param outgoing routes sortantes : d'un nœud source vers des box
     * @param incoming routes entrantes : d'une box émettrice vers des nœuds destinations
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Dicom(@JsonInclude(JsonInclude.Include.NON_NULL) String aet, List<Node> nodes, List<Route> outgoing,
                        List<Route> incoming) {

        public Dicom {
            nodes = nodes == null ? List.of() : List.copyOf(nodes);
            outgoing = outgoing == null ? List.of() : List.copyOf(outgoing);
            incoming = incoming == null ? List.of() : List.copyOf(incoming);
            aet = aet == null || aet.isBlank() ? null : aet.strip();
        }

        /** Nœud de ce nom, s'il existe. */
        public Optional<Node> node(String name) {
            return nodes.stream().filter(n -> n.name().equals(name)).findFirst();
        }
    }

    /**
     * Conservation de l'historique des transferts terminés par la box.
     *
     * @param keepDays jours de conservation, de {@link #MIN_DAYS} à {@link #MAX_DAYS} ; obligatoire
     * @param purgeAt  heure de la purge quotidienne, heure locale de la box ({@code HH:mm}), ou
     *                 {@code null} : heure par défaut
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record History(Integer keepDays, @JsonInclude(JsonInclude.Include.NON_NULL) String purgeAt) {

        public static final int MIN_DAYS = 30;
        /** Vingt ans. */
        public static final int MAX_DAYS = 7300;
    }

    public static final String TYPE = "imagunity.configuration";
    /** Tolérance d'horloge pour un document émis « dans le futur ». */
    static final Duration CLOCK_SKEW = Duration.ofMinutes(10);
    /**
     * Plus haut numéro de version admis : un numéro démesuré, signé par erreur ou glissé dans un brouillon par une
     * interface compromise, bloquerait toutes les versions suivantes (aucune box n'accepte un numéro inférieur).
     */
    public static final long MAX_SEQUENCE = 1_000_000_000L;

    /**
     * Box visées : toute l'organisation, ou des box et des groupes de box. L'appartenance d'une box à un groupe est
     * fixée par le responsable dans son entrée d'annuaire signée ; une box ajoutée plus tard à un groupe reçoit la
     * configuration de ce groupe.
     *
     * @param all    toutes les box de l'organisation
     * @param boxes  box visées (si {@code all} est faux)
     * @param groups groupes visés (si {@code all} est faux)
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Target(boolean all, @JsonInclude(JsonInclude.Include.NON_EMPTY) List<UUID> boxes,
                         @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> groups) {

        public Target {
            boxes = boxes == null ? List.of() : List.copyOf(boxes);
            try {
                groups = groups == null ? List.of() : BoxEntry.groups(groups);
            } catch (IllegalArgumentException e) {
                throw new TrustException("Configuration : " + e.getMessage());
            }
            if (!all && boxes.isEmpty() && groups.isEmpty()) {
                throw new TrustException("Configuration : aucune box visée (« all », des box ou des groupes)");
            }
            if (all && (!boxes.isEmpty() || !groups.isEmpty())) {
                throw new TrustException("Configuration : « all » et une liste de box ou de groupes à la fois");
            }
            if (Set.copyOf(boxes).size() != boxes.size()) {
                throw new TrustException("Configuration : box en double dans la liste");
            }
        }

        public Target(boolean all, List<UUID> boxes) {
            this(all, boxes, List.of());
        }

        public static Target everyone() {
            return new Target(true, List.of(), List.of());
        }

        public static Target of(List<UUID> boxes) {
            return new Target(false, boxes, List.of());
        }

        public static Target groups(List<String> groups) {
            return new Target(false, List.of(), groups);
        }

        /** Vrai si la box, membre de ces groupes (d'après son entrée d'annuaire), est visée. */
        public boolean includes(UUID boxId, Collection<String> boxGroups) {
            return all || boxes.contains(boxId) || groups.stream().anyMatch(boxGroups::contains);
        }

        public boolean includes(UUID boxId) {
            return includes(boxId, List.of());
        }

        /** Résumé lisible : « toute l'organisation », « 2 box, groupes imagerie-nord ». */
        public String describe() {
            if (all) {
                return "toute l'organisation";
            }
            List<String> parts = new ArrayList<>();
            if (!boxes.isEmpty()) {
                parts.add(boxes.size() + " box (" + boxes + ")");
            }
            if (!groups.isEmpty()) {
                parts.add("groupes " + String.join(", ", groups));
            }
            return String.join(", ", parts);
        }
    }

    /**
     * Règle de priorité ({@code priority}) ou de routage ({@code to}) : mêmes conditions DICOM que la configuration
     * locale ({@code and} : tous les champs, {@code or} : un seul suffit). Les mots-clés et les motifs sont vérifiés
     * par la box, qui refuse le document entier si une règle est invalide.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Rule(String name,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Integer priority,
                       @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> and,
                       @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> or,
                       @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> to) {

        public Rule {
            and = and == null ? Map.of() : Map.copyOf(and);
            or = or == null ? Map.of() : Map.copyOf(or);
            to = to == null ? List.of() : List.copyOf(to);
        }
    }

    /** Règles de priorité : priorité par défaut (1 à 9) et règles, lues dans l'ordre. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Priority(@JsonProperty("default") Integer defaultPriority, List<Rule> rules) {

        public Priority {
            rules = rules == null ? List.of() : List.copyOf(rules);
        }
    }

    /** Règles de routage, lues dans l'ordre : la première qui correspond désigne les partenaires. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Routing(List<Rule> rules) {

        public Routing {
            rules = rules == null ? List.of() : List.copyOf(rules);
        }
    }

    public CentralConfiguration {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(issuedAt, "issuedAt");
    }

    /** Nouveau document à signer. */
    public static CentralConfiguration draft(String organization, Target target, long sequence, Instant issuedAt,
                                             String author, String comment, Priority priority, Routing routing) {
        return draft(organization, target, sequence, issuedAt, author, comment, priority, routing, null);
    }

    /** Nouveau document à signer, avec un bloc DICOM. */
    public static CentralConfiguration draft(String organization, Target target, long sequence, Instant issuedAt,
                                             String author, String comment, Priority priority, Routing routing,
                                             Dicom dicom) {
        return draft(organization, target, sequence, issuedAt, author, comment, priority, routing, dicom, null);
    }

    /** Nouveau document à signer, avec la conservation de l'historique. */
    public static CentralConfiguration draft(String organization, Target target, long sequence, Instant issuedAt,
                                             String author, String comment, Priority priority, Routing routing,
                                             Dicom dicom, History history) {
        CentralConfiguration draft = new CentralConfiguration(TYPE, Suite.ID, organization, target, sequence,
                issuedAt, author, comment, priority, routing, dicom, history);
        draft.checkShape();
        return draft;
    }

    /** Vérifications de forme (sans les conditions DICOM, vérifiées par la box). */
    void checkShape() {
        ConfigurationChecks.shape(this);
    }

    public String toJson() {
        return Json.write(this);
    }

    /** Lit un document non signé (brouillon), avec les vérifications de forme. */
    public static CentralConfiguration fromJson(String json) {
        CentralConfiguration configuration = Json.read(json, CentralConfiguration.class, "Configuration");
        configuration.checkShape();
        return configuration;
    }

    /**
     * Garde-fous de publication, vérifiés par l'interface du responsable et le service d'annuaire, en plus de la forme
     * (que la box revérifie) : la configuration se fait uniquement depuis le site central, et un document ne doit pas
     * laisser une box sans sa configuration DICOM.
     * <ul>
     *   <li>pas d'ancien bloc {@code routing} : les box à jour ne l'appliquent plus (routes du bloc {@code dicom}) ;</li>
     *   <li>un bloc {@code dicom} donne l'AET de la box : sans lui, elle ne restitue rien ;</li>
     *   <li>un document sans bloc {@code dicom} ne vise aucune box active dont le document en vigueur en a un : il le
     *       remplacerait, et la box refuserait tout envoi et ne restituerait plus rien ;</li>
     *   <li>de même pour un document sans bloc {@code history} : la box reviendrait à la durée par défaut, et pourrait
     *       effacer un historique que le responsable voulait garder plus longtemps.</li>
     * </ul>
     *
     * @param published documents déjà publiés (vérifiés)
     * @param boxes     box de l'annuaire, avec leurs groupes
     * @param now       instant de la vérification (statut des box)
     * @throws TrustException si le document est refusé, avec la raison
     */
    public void checkPublication(Collection<CentralConfiguration> published,
                                 Collection<BoxEntry> boxes, Instant now) {
        ConfigurationChecks.publication(this, published, boxes, now);
    }

    /** Signe ce document avec la clé du responsable. */
    public SignedDocument sign(HybridKeyPair organizationKeys) {
        checkShape();
        return SignedDocument.sign(toJson(), organizationKeys);
    }

    /**
     * Vérifie un document publié : signature du responsable épinglé, organisation, forme, date d'émission.
     *
     * @throws TrustException si le document est refusé, avec la raison
     */
    public static CentralConfiguration verify(SignedDocument document, String organization,
                                              HybridPublicKey organizationKey, Clock clock) {
        if (!document.isSignedBy(organizationKey)) {
            throw new TrustException("Configuration non signée par le responsable de l'organisation");
        }
        CentralConfiguration configuration = fromJson(document.payload());
        if (!organization.equals(configuration.organization())) {
            throw new TrustException("Configuration d'une autre organisation : " + configuration.organization());
        }
        if (configuration.issuedAt().isAfter(clock.instant().plus(CLOCK_SKEW))) {
            throw new TrustException("Configuration émise dans le futur (" + configuration.issuedAt() + ")");
        }
        return configuration;
    }

    /** Résumé lisible, pour les journaux et la console (noms de règles seulement). */
    public String describe() {
        StringBuilder text = new StringBuilder("n° " + sequence + " du " + issuedAt);
        if (priority != null) {
            text.append(", priorité : ").append(priority.rules().size()).append(" règle(s)");
        }
        if (routing != null) {
            text.append(", routage : ").append(routing.rules().size()).append(" règle(s)");
        }
        if (dicom != null) {
            text.append(", DICOM : ").append(dicom.nodes().size()).append(" nœud(s), ")
                    .append(dicom.outgoing().size()).append(" route(s) sortante(s), ").append(dicom.incoming().size())
                    .append(" route(s) entrante(s)");
        }
        if (history != null) {
            text.append(", historique : ").append(history.keepDays()).append(" jours");
        }
        return text.toString();
    }
}
