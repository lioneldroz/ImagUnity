package com.imagunity.directoryserver;

import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.Freshness;
import com.imagunity.directory.FreshnessDelegation;
import com.imagunity.directory.HybridPublicKey;
import com.imagunity.directory.Recognition;
import com.imagunity.directory.SignedDocument;
import java.time.Clock;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;

/**
 * Ce que l'annuaire relaie des organisations partenaires dont l'accord est actif : entrées de leurs box et preuve de
 * fraîcheur, telles que {@link PartnerReader} les a lues. Box et relais revérifient tout.
 */
public class PartnerRelay {

    /** Entrées relayées d'un partenaire. */
    public record Entries(String organization, List<SignedDocument> entries, long cursor) {
    }

    private final RecognitionStore store;
    private final RecognitionService recognitions;
    private final Clock clock;

    public PartnerRelay(RecognitionStore store, RecognitionService recognitions, Clock clock) {
        this.store = store;
        this.recognitions = recognitions;
        this.clock = clock;
    }

    /**
     * Entrées relayées d'un partenaire dont l'accord est actif, reçues après le curseur {@code since}.
     *
     * @throws NoSuchElementException si aucun accord actif ne le reconnaît
     */
    public Entries entries(String partner, long since) {
        Recognition r = recognitions.active(partner).orElseThrow(() -> new NoSuchElementException(
                "Aucun accord actif avec cette organisation"));
        long cursor = store.partnerCursor(partner);
        return new Entries(r.partner().organization(), store.partnerEntriesSince(partner, since), cursor);
    }

    /**
     * Clé de fraîcheur déléguée d'un partenaire dont l'accord est actif, d'après sa dernière preuve relayée : elle
     * signe les lectures de son service d'annuaire (lecture réservée).
     */
    public Optional<HybridPublicKey> readKey(String partner) {
        Optional<Recognition> r = recognitions.active(partner);
        if (r.isEmpty()) {
            return Optional.empty();
        }
        Recognition.Partner p = r.get().partner();
        return store.partnerFreshness(partner).flatMap(f -> {
            try {
                f.verify(p.organization(), p.publicKey(), clock.instant());
                FreshnessDelegation d = f.delegationContent();
                return d.coversAt(clock.instant()) ? Optional.of(d.publicKey()) : Optional.empty();
            } catch (DirectoryException e) {
                return Optional.empty();
            }
        });
    }

    /**
     * Preuve de fraîcheur relayée d'un partenaire dont l'accord est actif.
     *
     * @throws NoSuchElementException si aucun accord actif ne le reconnaît, ou si aucune preuve n'a été relayée
     */
    public Freshness freshness(String partner) {
        recognitions.active(partner).orElseThrow(() -> new NoSuchElementException("Aucun accord actif avec cette organisation"));
        return store.partnerFreshness(partner).orElseThrow(() -> new NoSuchElementException(
                "Aucune preuve de fraîcheur relayée pour cette organisation"));
    }
}
