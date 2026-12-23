package com.imagunity.api.directory;

import com.imagunity.directory.BoxEntry;
import com.imagunity.directory.FreshnessProof;
import com.imagunity.directory.LocalDirectory;
import com.imagunity.directory.Recognition;
import com.imagunity.domain.peer.Peer;
import com.imagunity.orchestration.BoxIdentity;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/** Vues JSON de l'annuaire pour la console. */
final class DirectoryViews {

    /**
     * Une box de l'annuaire.
     *
     * @param reachable    vrai si la box publie une adresse de contact
     * @param pairedAs     nom local du partenaire lié à cette box ({@code null} : pas appairée)
     * @param encrypted    vrai si l'entrée publie les clés de chiffrement de la box (sinon, entrée à réémettre)
     * @param organization organisation partenaire de la box ({@code null} : box de l'organisation)
     * @param refusal      motif pour lequel cette box ne peut pas échanger avec elle (accord, périmètre, versions du
     *                     protocole), ou {@code null}
     * @param protocols    versions du protocole annoncées par la box ({@code iu1.0} si son entrée n'en annonce pas)
     * @param protocol     plus haute version commune avec cette box, ou {@code null}
     */
    public record BoxView(UUID boxId, String displayName, long serial, BoxEntry.Status status, Instant validUntil,
                          boolean reachable, String pairedAs, boolean encrypted, String organization,
                          String refusal, List<String> protocols, String protocol) {
    }

    /**
     * Une organisation partenaire reconnue par le responsable (fédération).
     *
     * @param boxes box de ce partenaire utilisables (accord actif, périmètre, relais)
     */
    public record PartnerView(String organization, String shortCode, BoxEntry.Status status, Instant validUntil,
                              List<String> localGroups, List<String> partnerGroups, List<String> relays,
                              SyncView lastSync, int boxes, FreshnessView freshness) {
    }

    /**
     * Fraîcheur d'un annuaire.
     *
     * @param issuedAt date de la dernière preuve retenue ({@code null} : aucune)
     * @param stale    vrai si elle est trop ancienne : échanges arrêtés avec cette organisation
     * @param error    motif de la dernière lecture écartée ou impossible, ou {@code null}
     */
    public record FreshnessView(Instant issuedAt, boolean stale, String error) {
    }

    /** Identifiant de box revendiqué par deux organisations : l'entrée de {@code claimant} a été écartée. */
    public record CollisionView(UUID boxId, String claimant, String holder, Instant at) {
    }

    /** Dernière synchronisation. */
    public record SyncView(Instant at, int accepted, int rejected, String error) {
    }

    /**
     * Réponse de {@code GET /api/v1/directory}.
     *
     * @param setup organisation, annuaire et demande d'enrôlement de la box (mise en service), ou {@code null}
     */
    public record DirectoryView(boolean enabled, UUID boxId, String shortCode, SyncView lastSync, List<BoxView> boxes,
                                List<PartnerView> partners, List<CollisionView> collisions, FreshnessView freshness,
                                EnrollmentProgress.View setup) {
    }

    private static final DirectoryView DISABLED = new DirectoryView(false, null, null, null, List.of(), List.of(),
            List.of(), null, null);

    private final BoxIdentity me;
    private final LocalDirectory local;
    private final Instant now;

    private DirectoryViews(BoxIdentity me, LocalDirectory local, Instant now) {
        this.me = me;
        this.local = local;
        this.now = now;
    }

    /** Box sans annuaire. */
    static DirectoryView disabled() {
        return DISABLED;
    }

    /**
     * @param addressKind transport de la box : une box qui n'y publie pas d'adresse n'est pas joignable
     * @param peers       partenaires de la box
     * @param setup       état de sa mise en service, ou {@code null}
     */
    static DirectoryView of(BoxIdentity me, LocalDirectory local, String addressKind, List<Peer> peers,
                            EnrollmentProgress.View setup, Instant now) {
        DirectoryViews views = new DirectoryViews(me, local, now);
        return new DirectoryView(true, me.boxId(), me.keys().publicKey().shortCode(), sync(local.lastSync()),
                views.boxes(addressKind, peers), views.partners(), views.collisions(),
                views.freshness(local.localFingerprint().orElse(null)), setup);
    }

    /** Box de l'annuaire, celles de l'organisation d'abord. */
    private List<BoxView> boxes(String addressKind, List<Peer> peers) {
        Map<UUID, String> paired = peers.stream().filter(p -> p.boxId() != null)
                .collect(Collectors.toMap(Peer::boxId, Peer::name, (a, b) -> a));
        return local.entries().stream()
                .sorted(Comparator.comparing((BoxEntry e) -> !local.isLocal(e.boxId()))
                        .thenComparing(BoxEntry::displayName))
                .map(e -> new BoxView(e.boxId(), e.displayName(), e.serial(), e.statusAt(now), e.validUntil(),
                        e.transport().containsKey(addressKind), paired.get(e.boxId()), e.encryptionKeys() != null,
                        local.partnerOf(e.boxId()).map(r -> r.partner().organization()).orElse(null),
                        local.boxRefusal(me.boxId(), e.boxId()).orElse(null), e.announcedProtocols(),
                        local.protocol(e.boxId()).orElse(null)))
                .toList();
    }

    private List<PartnerView> partners() {
        return local.recognitions().stream()
                .sorted(Comparator.comparing(r -> r.partner().organization()))
                .map(r -> {
                    String fingerprint = r.partner().fingerprint();
                    return new PartnerView(r.partner().organization(), r.partner().shortCode(), r.statusAt(now),
                            r.validUntil(), r.scope().localGroups(), r.scope().partnerGroups(), r.partner().relays(),
                            sync(local.partnerSync(fingerprint)), boxesOf(fingerprint), freshness(fingerprint));
                })
                .toList();
    }

    private int boxesOf(String partner) {
        return (int) local.entries().stream()
                .filter(e -> local.partnerOf(e.boxId()).filter(r -> r.partner().fingerprint().equals(partner))
                        .isPresent())
                .count();
    }

    private List<CollisionView> collisions() {
        return local.collisions().stream()
                .map(c -> new CollisionView(c.boxId(), name(c.claimant()), name(c.holder()), c.at())).toList();
    }

    /** Nom d'une organisation, d'après son empreinte. */
    private String name(String fingerprint) {
        if (LocalDirectory.LOCAL.equals(fingerprint)) {
            return "cette organisation";
        }
        return local.recognitions().stream().map(Recognition::partner)
                .filter(partner -> partner.fingerprint().equals(fingerprint)).findFirst()
                .map(partner -> partner.organization() + " (" + partner.shortCode() + ")").orElse(fingerprint);
    }

    private static SyncView sync(LocalDirectory.SyncStatus status) {
        return status == null ? null : new SyncView(status.at(), status.accepted(), status.rejected(), status.error());
    }

    private FreshnessView freshness(String fingerprint) {
        if (fingerprint == null) {
            return null;
        }
        LocalDirectory.SyncStatus sync = local.freshnessSync(fingerprint);
        return new FreshnessView(local.freshness(fingerprint).map(FreshnessProof::issuedAt).orElse(null),
                local.stale(fingerprint), sync == null ? null : sync.error());
    }
}
