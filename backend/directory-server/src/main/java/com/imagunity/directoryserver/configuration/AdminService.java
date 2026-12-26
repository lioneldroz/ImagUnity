package com.imagunity.directoryserver.configuration;

import com.imagunity.crypto.TrustException;
import com.imagunity.directory.CentralConfiguration;
import com.imagunity.directory.SoftwareState;
import com.imagunity.directoryserver.common.InvalidDocumentException;
import com.imagunity.directoryserver.entries.PublishedBoxes;
import com.imagunity.rules.PriorityRule;
import com.imagunity.rules.PriorityRules;
import com.imagunity.rules.SampleHeader;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.dcm4che3.data.Attributes;

/**
 * Page d'administration : état du parc, préparation et essai des configurations. Le service ne signe rien : la clé du
 * responsable reste hors ligne, et la page lui donne à signer le brouillon préparé ici.
 */
public class AdminService {

    private final ConfigurationService configurations;
    private final ConfigurationStore store;
    private final PublishedBoxes boxes;
    private final String organization;
    private final Clock clock;

    public AdminService(ConfigurationService configurations, ConfigurationStore store, PublishedBoxes boxes,
                        String organization, Clock clock) {
        this.configurations = configurations;
        this.store = store;
        this.boxes = boxes;
        this.organization = organization;
        this.clock = clock;
    }

    /** Box de l'annuaire, pour l'interface. */
    public record BoxView(UUID boxId, String displayName, String status, List<String> groups, Long applied,
                          Instant appliedAt, Long refused, String refusal, Instant reportedAt,
                          SoftwareState software) {
    }

    /** Version publiée, décodée pour l'interface. */
    public record DocumentView(long sequence, Instant issuedAt, String author, String comment,
                               CentralConfiguration.Target target, CentralConfiguration.Priority priority,
                               CentralConfiguration.Routing routing, CentralConfiguration.Dicom dicom,
                               CentralConfiguration.History history) {
    }

    /**
     * État pour l'interface : box, groupes connus (ceux des box actives), documents publiés (du plus récent au plus
     * ancien), prochain numéro.
     */
    public record State(String organization, List<BoxView> boxes, List<String> groups, List<DocumentView> documents,
                        long nextSequence) {
    }

    public State state() {
        Map<UUID, ConfigurationStore.Report> reports = new HashMap<>();
        store.reports().forEach(r -> reports.put(r.boxId(), r));
        List<BoxView> views = boxes.all().stream().map(e -> {
            ConfigurationStore.Report r = reports.get(e.boxId());
            return new BoxView(e.boxId(), e.displayName(), e.statusAt(clock.instant()).name(), e.groups(),
                    r == null ? null : r.applied(), r == null ? null : r.appliedAt(), r == null ? null : r.refused(),
                    r == null ? null : r.refusal(), r == null ? null : r.reportedAt(),
                    r == null ? null : r.software());
        }).sorted(Comparator.comparing(BoxView::displayName)).toList();
        List<DocumentView> documents = configurations.published().reversed().stream().map(c -> new DocumentView(
                c.sequence(), c.issuedAt(), c.author(), c.comment(), c.target(), c.priority(), c.routing(), c.dicom(),
                c.history()))
                .toList();
        List<String> groups = views.stream().filter(b -> "ACTIVE".equals(b.status()))
                .flatMap(b -> b.groups().stream()).distinct().sorted().toList();
        return new State(organization, views, groups, documents, configurations.nextSequence());
    }

    /** Brouillon demandé par l'interface. */
    public record DraftRequest(CentralConfiguration.Target target, String author, String comment,
                               CentralConfiguration.Priority priority, CentralConfiguration.Routing routing,
                               CentralConfiguration.Dicom dicom, CentralConfiguration.History history) {
    }

    /** Brouillon vérifié, et ses règles compilées. */
    private record Prepared(CentralConfiguration draft, PriorityRules priority) {
    }

    private Prepared prepare(DraftRequest request) {
        CentralConfiguration draft;
        try {
            draft = CentralConfiguration.draft(organization, request.target(), configurations.nextSequence(),
                    clock.instant(), blankToNull(request.author()), blankToNull(request.comment()), request.priority(),
                    request.routing(), request.dicom(), request.history());
        } catch (TrustException | NullPointerException e) {
            throw new InvalidDocumentException(e.getMessage() == null ? "Brouillon incomplet" : e.getMessage());
        }
        return new Prepared(draft, configurations.checkBeforePublication(draft).priority());
    }

    /** Prépare le document à signer : prochain numéro, date d'émission, règles vérifiées comme par la box. */
    public CentralConfiguration draft(DraftRequest request) {
        return prepare(request).draft();
    }

    /**
     * Résultat d'un essai sur un en-tête.
     *
     * @param priority     priorité de la série, ou 0 sans règles de priorité
     * @param priorityRule règle de priorité appliquée, ou {@code null} (priorité par défaut)
     */
    public record Trial(int priority, String priorityRule) {
    }

    /** Essaie des règles (brouillon) sur un en-tête d'essai. */
    public Trial trial(DraftRequest request, Map<String, String> header) {
        PriorityRules rules = prepare(request).priority();
        try {
            Attributes dataset = SampleHeader.of(header);
            return rules == null ? new Trial(0, null) : new Trial(rules.priorityOf(dataset),
                    rules.ruleFor(dataset).map(PriorityRule::name).orElse(null));
        } catch (IllegalArgumentException e) {
            throw new InvalidDocumentException(e.getMessage());
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
