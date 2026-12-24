package com.imagunity.directory;

import com.imagunity.crypto.HybridPublicKey;
import com.imagunity.crypto.Json;
import com.imagunity.crypto.SignedDocument;
import com.imagunity.crypto.TrustException;
import com.imagunity.directory.LocalDirectory.SyncStatus;
import java.lang.System.Logger.Level;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Fraîcheur des annuaires suivis par {@link LocalDirectory} : dernière preuve vérifiée de l'organisation et de chaque
 * partenaire reconnu, désignés par l'empreinte de leur clé. Dit si un annuaire est figé, et si une preuve annonce plus
 * récent que ce qui a été reçu.
 */
final class DirectoryFreshness {

    private static final System.Logger LOG = System.getLogger(DirectoryFreshness.class.getName());

    private final EntryCache cache;
    private final Clock clock;
    private final Supplier<Collection<Recognition>> partners;
    private final Map<String, FreshnessProof> proofs = new ConcurrentHashMap<>();
    /** Dernière preuve retenue de chaque organisation, avec sa délégation. */
    private final Map<String, Freshness> latest = new ConcurrentHashMap<>();
    private final Map<String, SyncStatus> syncs = new ConcurrentHashMap<>();
    private volatile Duration maxAge = LocalDirectory.DEFAULT_FRESHNESS_MAX_AGE;
    private volatile String organization;
    private volatile HybridPublicKey key;

    /** @param partners reconnaissances vérifiées des partenaires */
    DirectoryFreshness(EntryCache cache, Clock clock, Supplier<Collection<Recognition>> partners) {
        this.cache = cache;
        this.clock = clock;
        this.partners = partners;
    }

    /** Active le contrôle de l'annuaire de l'organisation : voir {@link LocalDirectory#checkFreshness}. */
    void enable(String organization, HybridPublicKey organizationKey, Duration maxAge) {
        this.organization = organization;
        this.key = organizationKey;
        this.maxAge = maxAge;
    }

    boolean enabled() {
        return key != null;
    }

    /** Empreinte de la clé de l'organisation ; {@code null} si son annuaire n'est pas contrôlé. */
    String localOwner() {
        return key == null ? null : key.fingerprint();
    }

    Map<String, FreshnessProof> proofs() {
        return Map.copyOf(proofs);
    }

    Optional<FreshnessProof> proof(String owner) {
        return owner == null ? Optional.empty() : Optional.ofNullable(proofs.get(owner));
    }

    /** Dernière lecture de la preuve de cette organisation ; {@code null} si aucune. */
    SyncStatus lastSync(String owner) {
        return syncs.get(owner);
    }

    SyncStatus noted(String owner, SyncStatus status) {
        syncs.put(owner, status);
        return status;
    }

    /** Reprend les preuves en cache, revérifiées ; les reconnaissances des partenaires sont déjà chargées. */
    void load(List<SignedDocument> delegations, List<SignedDocument> stored) {
        for (SignedDocument proof : stored) {
            // Délégation de cette preuve : celle dont la clé déléguée l'a signée. accept vérifie ensuite que la
            // délégation est signée par l'organisation ou un partenaire reconnu, et range la preuve sous son empreinte.
            // Toutes les candidates sont essayées : une délégation falsifiée peut déléguer la même clé qu'une vraie.
            String refusal = "sans sa délégation";
            for (SignedDocument delegation : delegations.stream().filter(d -> signedByDelegatedKey(d, proof))
                    .toList()) {
                try {
                    accept(new Freshness(delegation, proof), false);
                    refusal = null;
                    break;
                } catch (TrustException e) {
                    refusal = e.getMessage();
                }
            }
            if (refusal != null) {
                LOG.log(Level.WARNING, "Preuve de fraîcheur en cache écartée : {0}", refusal);
            }
        }
    }

    /** Vrai si la preuve est signée par la clé que cette délégation délègue. */
    private static boolean signedByDelegatedKey(SignedDocument delegation, SignedDocument proof) {
        try {
            return proof.isSignedBy(Json.read(delegation.payload(), FreshnessDelegation.class,
                    "Délégation de fraîcheur").publicKey());
        } catch (TrustException | IllegalArgumentException e) {
            return false; // délégation illisible : écartée
        }
    }

    /** Organisation dont vient une preuve de fraîcheur : la nôtre, ou un partenaire reconnu. */
    private record Owner(String organization, HybridPublicKey key) {

        String fingerprint() {
            return key.fingerprint();
        }
    }

    /** Organisation qui a signé la délégation de cette preuve. */
    private Optional<Owner> owner(Freshness f) {
        FreshnessDelegation d;
        try {
            d = f.delegationContent();
        } catch (TrustException e) {
            return Optional.empty();
        }
        if (key != null && f.delegation().isSignedBy(key)) {
            return Optional.of(new Owner(organization, key));
        }
        return partners.get().stream().map(Recognition::partner)
                .filter(partner -> f.delegation().isSignedBy(partner.publicKey())).findFirst()
                .filter(partner -> partner.organization().equals(d.organization()))
                .map(partner -> new Owner(partner.organization(), partner.publicKey()));
    }

    private void accept(Freshness f, boolean save) {
        Owner owner = owner(f).orElseThrow(() -> new TrustException(
                "Preuve de fraîcheur d'une organisation inconnue"));
        String fingerprint = owner.fingerprint();
        FreshnessProof proof = f.verify(owner.organization(), owner.key(), clock.instant());
        FreshnessProof previous = proofs.get(fingerprint);
        if (previous != null && proof.issuedAt().isBefore(previous.issuedAt())) {
            throw new TrustException("Preuve de fraîcheur plus ancienne que la précédente : refusée");
        }
        Freshness retained = latest.get(fingerprint);
        if (retained != null && f.replacedBy(retained)) {
            throw new TrustException("Preuve de fraîcheur signée par une clé déléguée depuis remplacée : refusée");
        }
        latest.put(fingerprint, f);
        proofs.put(fingerprint, proof);
        if (save) {
            cache.save(cacheKey("imagunity-delegation-fraicheur:" + fingerprint), f.delegationContent().validFrom()
                    .getEpochSecond(), f.delegation(), clock.instant());
            cache.save(cacheKey("imagunity-fraicheur:" + fingerprint), proof.issuedAt().getEpochSecond(), f.proof(),
                    clock.instant());
        }
    }

    /** Clé de cache d'un document qui n'est pas une entrée de box : UUID de version 3, jamais celui d'une box. */
    private static UUID cacheKey(String name) {
        return UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8));
    }

    /** Lit la preuve de fraîcheur de cette organisation ; une preuve qui n'est pas la sienne est refusée. */
    SyncStatus synchronize(String owner, Supplier<Optional<Freshness>> fetch) {
        Instant now = clock.instant();
        SyncStatus status;
        try {
            Optional<Freshness> f = fetch.get();
            if (f.isEmpty()) {
                status = new SyncStatus(now, 0, 0, "Annuaire sans preuve de fraîcheur");
            } else {
                if (owner(f.get()).filter(signer -> signer.fingerprint().equals(owner)).isEmpty()) {
                    throw new TrustException("Preuve de fraîcheur d'une autre organisation");
                }
                accept(f.get(), true);
                status = new SyncStatus(now, 1, 0, null);
            }
        } catch (TrustException e) {
            LOG.log(Level.WARNING, "Preuve de fraîcheur écartée : {0}", e.getMessage());
            status = new SyncStatus(now, 0, 1, e.getMessage());
        }
        return noted(owner, status);
    }

    /** Motif d'arrêt pour annuaire figé : preuve reçue un jour, mais plus ancienne que l'âge maximal. */
    Optional<String> stale(String owner, String name) {
        FreshnessProof proof = owner == null ? null : proofs.get(owner);
        if (proof == null || maxAge.isZero() || maxAge.isNegative()) {
            return Optional.empty();
        }
        if (proof.issuedAt().plus(maxAge).isBefore(clock.instant())) {
            return Optional.of("Annuaire " + name + " sans preuve de fraîcheur récente (dernière : " + proof.issuedAt()
                    + ") : échanges arrêtés jusqu'à sa prochaine lecture");
        }
        return Optional.empty();
    }

    /** Vrai si la preuve de fraîcheur annonce pour cette box une entrée plus récente que celle reçue. */
    boolean lagging(String owner, BoxEntry entry) {
        FreshnessProof proof = owner == null ? null : proofs.get(owner);
        Long announced = proof == null ? null : proof.entries().get(entry.boxId());
        return announced != null && announced > entry.serial();
    }

    /** Vrai si notre preuve de fraîcheur annonce une version de cet accord plus récente que celle reçue. */
    boolean lagging(Recognition r) {
        FreshnessProof proof = key == null ? null : proofs.get(key.fingerprint());
        Long announced = proof == null ? null : proof.recognitions().get(r.partner().fingerprint());
        return announced != null && announced > r.serial();
    }
}
