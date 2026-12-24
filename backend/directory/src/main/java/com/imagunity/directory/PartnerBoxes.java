package com.imagunity.directory;

import com.imagunity.crypto.SignedDocument;
import com.imagunity.crypto.TrustException;
import com.imagunity.directory.LocalDirectory.Collision;
import java.lang.System.Logger.Level;
import java.time.Clock;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

/**
 * Fédération, côté {@link LocalDirectory} : partenaires reconnus par le responsable, désignés par l'empreinte de leur
 * clé, et entrées de leurs box, vérifiées avec cette clé. Un identifiant de box n'appartient qu'à une organisation :
 * l'entrée locale l'emporte toujours, sinon la première organisation vue.
 */
final class PartnerBoxes {

    private static final System.Logger LOG = System.getLogger(PartnerBoxes.class.getName());

    /** Entrée vérifiée d'une box, et empreinte du partenaire auquel elle appartient. */
    record Box(BoxEntry entry, String partner) {
    }

    private final EntryCache cache;
    private final Clock clock;
    private final Predicate<UUID> local;
    private final Map<String, Recognition> recognitions = new ConcurrentHashMap<>();
    private final Map<String, EntryVerifier> verifiers = new ConcurrentHashMap<>();
    private final Map<UUID, Box> boxes = new ConcurrentHashMap<>();
    private final List<Collision> collisions = new CopyOnWriteArrayList<>();
    private volatile RecognitionVerifier recognitionVerifier;
    private volatile SerialMemory serials;

    /** @param local vrai pour l'identifiant d'une box de l'organisation */
    PartnerBoxes(EntryCache cache, Clock clock, Predicate<UUID> local) {
        this.cache = cache;
        this.clock = clock;
        this.local = local;
    }

    /** Active la fédération : voir {@link LocalDirectory#federate}. */
    void enable(RecognitionVerifier recognitionVerifier, SerialMemory serials) {
        this.recognitionVerifier = recognitionVerifier;
        this.serials = serials;
    }

    boolean enabled() {
        return recognitionVerifier != null;
    }

    /**
     * Retient une reconnaissance publiée par le responsable.
     *
     * @param save vrai pour la garder en cache
     * @throws TrustException si elle ne se vérifie pas
     */
    void recognize(SignedDocument document, boolean save) {
        Recognition recognition = recognitionVerifier.verify(document);
        String partner = recognition.partner().fingerprint();
        if (save) {
            cache.save(RecognitionVerifier.key(partner), recognition.serial(), document, clock.instant());
        }
        Recognition before = recognitions.put(partner, recognition);
        if (before != null && before.serial() != recognition.serial()) {
            verifiers.remove(partner);
        }
    }

    /**
     * Retient l'entrée d'une box de ce partenaire.
     *
     * @param save vrai pour la garder en cache
     * @throws TrustException si elle ne se vérifie pas, ou si une autre organisation tient cet identifiant
     */
    void accept(Recognition recognition, SignedDocument document, boolean save) {
        String partner = recognition.partner().fingerprint();
        BoxEntry entry = verifier(recognition).verify(document).entry();
        UUID boxId = entry.boxId();
        if (local.test(boxId)) {
            collision(boxId, partner, LocalDirectory.LOCAL);
            throw new TrustException("Identifiant de box " + boxId + " déjà tenu par une box de l'organisation");
        }
        Box held = boxes.get(boxId);
        if (held != null && !held.partner().equals(partner)) {
            collision(boxId, partner, held.partner());
            throw new TrustException("Identifiant de box " + boxId + " déjà tenu par une autre organisation");
        }
        if (save) {
            cache.save(boxId, entry.serial(), document, clock.instant());
        }
        boxes.put(boxId, new Box(entry, partner));
    }

    private EntryVerifier verifier(Recognition recognition) {
        Recognition.Partner p = recognition.partner();
        return verifiers.computeIfAbsent(p.fingerprint(), fp -> new EntryVerifier(p.organization(), p.publicKey(),
                serials.scoped(fp), clock));
    }

    /** Une box de l'organisation porte cet identifiant : celle d'un partenaire qui le tenait est retirée. */
    void yieldToLocal(UUID boxId) {
        Box displaced = boxes.remove(boxId);
        if (displaced != null) {
            collision(boxId, displaced.partner(), LocalDirectory.LOCAL);
        }
    }

    private void collision(UUID boxId, String claimant, String holder) {
        LOG.log(Level.WARNING, "Identifiant de box {0} revendiqué par deux organisations : {1} écartée, tenu par {2}",
                boxId, claimant, holder);
        collisions.add(new Collision(boxId, claimant, holder, clock.instant()));
        while (collisions.size() > LocalDirectory.MAX_COLLISIONS) {
            collisions.removeFirst();
        }
    }

    /** Partenaire reconnu dont la clé a signé ce document. */
    Optional<Recognition> signerOf(SignedDocument document) {
        return recognitions.values().stream().filter(r -> document.isSignedBy(r.partner().publicKey())).findFirst();
    }

    /** Reconnaissance de ce partenaire ; {@code null} s'il n'est pas reconnu. */
    Recognition recognition(String partner) {
        return recognitions.get(partner);
    }

    Collection<Recognition> recognitions() {
        return recognitions.values();
    }

    /** Box de partenaire portant cet identifiant ; {@code null} si aucune. */
    Box box(UUID boxId) {
        return boxes.get(boxId);
    }

    Collection<Box> boxes() {
        return boxes.values();
    }

    /** Dernières revendications d'identifiant écartées, de la plus ancienne à la plus récente. */
    List<Collision> collisions() {
        return List.copyOf(collisions);
    }
}
