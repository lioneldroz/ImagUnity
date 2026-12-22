package com.imagunity.directoryserver.federation;

import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.Freshness;
import com.imagunity.directory.FreshnessDelegation;
import com.imagunity.directory.FreshnessProof;
import com.imagunity.directory.HybridKeyPair;
import com.imagunity.directory.HybridPublicKey;
import com.imagunity.directory.SignedDocument;
import com.imagunity.directoryserver.entries.EntryStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Preuve de fraîcheur de l'annuaire : état daté (plus haut numéro de chaque entrée et reconnaissance), signé par la
 * clé de fraîcheur que le responsable a déléguée au service. Re-signée quand l'état change, et au moins toutes les
 * {@code interval} ; sans clé configurée, l'annuaire n'en publie pas.
 */
public class FreshnessService {

    private static final Logger LOG = LoggerFactory.getLogger(FreshnessService.class);

    /** Préavis avant la fin de la délégation. */
    private static final Duration NOTICE = Duration.ofDays(7);

    private record Signed(Map<UUID, Long> entries, Map<String, Long> recognitions, Freshness freshness, Instant at) {
    }

    private final EntryStore entries;
    private final RecognitionStore recognitions;
    private final String organization;
    private final HybridKeyPair key;
    private final SignedDocument delegation;
    private final Duration interval;
    private final Clock clock;
    /** Fin de la délégation ; {@code null} sans clé. */
    private final Instant validUntil;
    private volatile Signed last;
    /** Dernier avertissement sur la fin de la délégation. */
    private Instant announced;

    /**
     * @param key        clé de fraîcheur ; {@code null} : pas de preuve publiée
     * @param delegation délégation de cette clé, signée par le responsable
     * @throws IllegalStateException si la délégation n'est pas celle de cette clé et de cette organisation ; une
     *                               délégation expirée est seulement signalée
     */
    public FreshnessService(EntryStore entries, RecognitionStore recognitions, String organization,
                            HybridPublicKey organizationKey, HybridKeyPair key, SignedDocument delegation,
                            Duration interval, Clock clock) {
        this.entries = entries;
        this.recognitions = recognitions;
        this.organization = organization;
        this.key = key;
        this.delegation = delegation;
        this.interval = interval;
        this.clock = clock;
        if (key != null) {
            FreshnessDelegation d = new Freshness(delegation, delegation).delegationContent();
            this.validUntil = d.validUntil();
            // Une délégation expirée n'empêche pas de démarrer : le reste de l'annuaire (entrées, révocations) sert
            // toujours. Le reste se vérifie alors sur une preuve d'essai datée du début de la délégation.
            Instant now = clock.instant();
            Instant tried = now.isBefore(validUntil) ? now : d.validFrom();
            try {
                new Freshness(delegation, FreshnessProof.sign(key, organization, tried, Map.of(), Map.of()))
                        .verify(organization, organizationKey, now);
            } catch (DirectoryException e) {
                throw new IllegalStateException("Clé de fraîcheur inutilisable : " + e.getMessage(), e);
            }
            LOG.info("Preuves de fraîcheur signées par la clé déléguée n° {}, valable jusqu'au {}", d.serial(),
                    validUntil);
            announceEnd(now);
        } else {
            this.validUntil = null;
            LOG.warn("Aucune clé de fraîcheur configurée : l'annuaire ne publie pas de preuve de fraîcheur");
        }
    }

    /** Prévient dans le journal, une fois par jour, que la délégation finit dans les 7 jours ou est expirée. */
    private void announceEnd(Instant now) {
        if (now.isBefore(validUntil.minus(NOTICE))
                || announced != null && now.isBefore(announced.plus(Duration.ofDays(1)))) {
            return;
        }
        announced = now;
        if (now.isBefore(validUntil)) {
            LOG.warn("Délégation de la clé de fraîcheur proche de sa fin ({}) : la faire renouveler par le "
                    + "responsable (fraicheur-deleguer)", validUntil);
        } else {
            LOG.error("Délégation de la clé de fraîcheur expirée depuis le {} : les box refusent les preuves de cet "
                    + "annuaire, et cessent leurs échanges au bout de 48 h. La faire renouveler par le responsable "
                    + "(fraicheur-deleguer)", validUntil);
        }
    }

    /** Preuve courante ; vide sans clé de fraîcheur. */
    public synchronized Optional<Freshness> current() {
        if (key == null) {
            return Optional.empty();
        }
        Map<UUID, Long> e = entries.highestSerials();
        Map<String, Long> r = recognitions.highestSerials();
        Instant now = clock.instant();
        announceEnd(now);
        Signed s = last;
        if (s == null || !s.entries().equals(e) || !s.recognitions().equals(r) || !now.isBefore(s.at().plus(interval))) {
            s = new Signed(e, r, new Freshness(delegation, FreshnessProof.sign(key, organization, now, e, r)), now);
            last = s;
        }
        return Optional.of(s.freshness());
    }
}
