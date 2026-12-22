package com.imagunity.transport.iu.relay;

import java.time.Duration;

/**
 * Attente croissante entre deux essais : 1, 2, 4… s, au plus {@code max}. Pour un seul fil.
 */
public final class Backoff {

    /** Attente maximale des tâches de fond : relève, boîte d'envoi, création de la file. */
    public static final Duration MAX = Duration.ofSeconds(30);
    private static final Duration FIRST = Duration.ofSeconds(1);

    private final Duration max;
    private Duration next = FIRST;

    public Backoff(Duration max) {
        this.max = max;
    }

    /** Attente avant le prochain essai ; la suivante sera deux fois plus longue. */
    public Duration next() {
        Duration current = next;
        Duration doubled = current.multipliedBy(2);
        next = doubled.compareTo(max) > 0 ? max : doubled;
        return current;
    }

    /** Après une réussite : repart de l'attente la plus courte. */
    public void reset() {
        next = FIRST;
    }
}
