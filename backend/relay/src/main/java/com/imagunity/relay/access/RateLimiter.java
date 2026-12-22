package com.imagunity.relay.access;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Limites de débit par seau de jetons, en mémoire (une instance du relais ; derrière un répartiteur, chaque instance
 * applique la limite pour son compte). Un seau se remplit au rythme de {@code perMinute} jetons par minute, jusqu'à
 * {@code perMinute} jetons : une rafale d'une minute est permise, pas plus.
 */
public final class RateLimiter {

    /** Au-delà, les seaux pleins (inactifs) sont oubliés, une fois par {@link #SWEEP_MILLIS} au plus. */
    static final int MAX_BUCKETS = 100_000;
    private static final long SWEEP_MILLIS = 1000;

    /** Jetons restants à l'instant {@code at}, pour un seau limité à {@code perMinute} jetons par minute. */
    private record Bucket(double tokens, Instant at, int perMinute) {
    }

    private final Clock clock;
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();
    /** Dernier parcours de la table (millisecondes). */
    private final AtomicLong lastSweep = new AtomicLong();

    public RateLimiter(Clock clock) {
        this.clock = clock;
    }

    /**
     * Prend un jeton du seau {@code key}.
     *
     * @return 0 si le jeton est pris ; sinon le nombre de secondes à attendre avant le prochain jeton
     */
    public long acquire(String key, int perMinute) {
        return take(key, perMinute, true);
    }

    /** Comme {@link #acquire}, sans prendre de jeton : secondes à attendre si le seau est vide, 0 sinon. */
    public long peek(String key, int perMinute) {
        return take(key, perMinute, false);
    }

    private long take(String key, int perMinute, boolean consume) {
        if (perMinute <= 0) {
            return 0; // limite désactivée
        }
        Instant now = clock.instant();
        if (buckets.size() > MAX_BUCKETS && sweepDue(now)) {
            forgetFull(now);
        }
        long[] wait = {0};
        buckets.compute(key, (k, b) -> {
            double tokens = b == null ? perMinute
                    : Math.min(perMinute, b.tokens() + (now.toEpochMilli() - b.at().toEpochMilli()) * perMinute / 60_000.0);
            if (tokens >= 1) {
                return new Bucket(consume ? tokens - 1 : tokens, now, perMinute);
            }
            wait[0] = Math.max(1, (long) Math.ceil((1 - tokens) * 60.0 / perMinute));
            return new Bucket(tokens, now, perMinute);
        });
        return wait[0];
    }

    /** Vrai pour une seule requête par seconde : parcourir la table à chacune coûterait plus que ce qu'elle protège. */
    private boolean sweepDue(Instant now) {
        long last = lastSweep.get();
        // Écart absolu : une horloge reculée ne suspend pas l'oubli.
        return Math.abs(now.toEpochMilli() - last) >= SWEEP_MILLIS
                && lastSweep.compareAndSet(last, now.toEpochMilli());
    }

    /**
     * Oublie les seaux pleins. Des seaux de limites différentes partagent la table (échecs, box locales, box des
     * partenaires) : chacun est jugé plein d'après sa propre limite, pas d'après celle de la requête en cours, sans
     * quoi un seau de box à moitié vide serait oublié, donc rempli d'un coup.
     */
    private void forgetFull(Instant now) {
        buckets.entrySet().removeIf(e -> {
            Bucket b = e.getValue();
            return b.tokens() + (now.toEpochMilli() - b.at().toEpochMilli()) * b.perMinute() / 60_000.0
                    >= b.perMinute();
        });
    }

    int size() {
        return buckets.size();
    }
}
