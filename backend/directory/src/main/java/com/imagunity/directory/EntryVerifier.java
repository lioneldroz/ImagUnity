package com.imagunity.directory;

import com.imagunity.crypto.HybridPublicKey;
import com.imagunity.crypto.Json;
import com.imagunity.crypto.SignedDocument;
import com.imagunity.crypto.Suite;
import com.imagunity.crypto.TrustException;
import java.time.Clock;
import java.util.Objects;

/**
 * Vérifie les entrées de l'annuaire côté box, avec la clé du responsable épinglée à l'installation.
 *
 * <p>Erreurs de sécurité ({@link TrustException}) : signature invalide, autre suite ou autre organisation,
 * retour en arrière. Sinon, l'entrée est retenue avec son {@link BoxEntry.Status état} : seule une entrée
 * {@code ACTIVE} permet d'échanger avec la box.
 */
public final class EntryVerifier {

    private final String organization;
    private final HybridPublicKey organizationKey;
    private final SerialMemory serials;
    private final Clock clock;

    public EntryVerifier(String organization, HybridPublicKey organizationKey, SerialMemory serials, Clock clock) {
        this.organization = Objects.requireNonNull(organization, "organization");
        this.organizationKey = Objects.requireNonNull(organizationKey, "organizationKey");
        this.serials = Objects.requireNonNull(serials, "serials");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Vérifie une entrée et retient son numéro.
     *
     * @throws TrustException en cas d'erreur de sécurité ou d'entrée illisible
     */
    public Verified verify(SignedDocument document) {
        if (!document.isSignedBy(organizationKey)) {
            throw new TrustException("Entrée non signée par le responsable de l'organisation");
        }
        BoxEntry entry = Json.read(document.payload(), BoxEntry.class, "Entrée de box");
        Suite.require(entry.suite());
        if (!organization.equals(entry.organization())) {
            throw new TrustException("Entrée d'une autre organisation : " + entry.organization());
        }
        serials.accept(entry.boxId(), entry.serial(), document.payload(), "la box " + entry.boxId() + " : entrée",
                "Entrée n° " + entry.serial() + " de la box " + entry.boxId()
                        + " différente de celle déjà vue sous ce numéro : refusée");
        return new Verified(entry, entry.statusAt(clock.instant()));
    }

    /**
     * Entrée vérifiée.
     *
     * @param entry  entrée
     * @param status état à la date de vérification
     */
    public record Verified(BoxEntry entry, BoxEntry.Status status) {

        public boolean usable() {
            return status == BoxEntry.Status.ACTIVE;
        }
    }
}
