package com.imagunity.scenarios;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Attentes des scénarios : un résultat qui doit venir, ou qui ne doit pas venir. */
final class Waits {

    /** Attente maximale d'une condition (transfert, synchronisation de l'annuaire…). */
    static final Duration TIMEOUT = Duration.ofSeconds(60);

    private Waits() {
    }

    /** Attend que la condition soit vraie ({@link #TIMEOUT} au plus). */
    static void await(BooleanSupplier condition, String what) {
        await(condition, () -> what, TIMEOUT);
    }

    /** @param what ce qui est attendu ; demandé au dépassement du délai seulement, pour décrire l'état du moment */
    static void await(BooleanSupplier condition, Supplier<String> what, Duration timeout) {
        Instant deadline = Instant.now().plus(timeout);
        RuntimeException last = null;
        while (Instant.now().isBefore(deadline)) {
            try {
                if (condition.getAsBoolean()) {
                    return;
                }
                last = null;
            } catch (RuntimeException e) {
                last = e; // service pas encore prêt : nouvel essai
            }
            sleep(Duration.ofMillis(200));
        }
        throw new AssertionError("Délai dépassé (" + timeout.toSeconds() + " s) : " + describe(what), last);
    }

    private static String describe(Supplier<String> what) {
        try {
            return what.get();
        } catch (RuntimeException e) {
            return "état illisible (" + e + ")";
        }
    }

    /** Attend une valeur non nulle. */
    static <T> T awaitValue(Supplier<T> value, String what) {
        List<T> found = new ArrayList<>(1);
        await(() -> {
            T v = value.get();
            if (v != null) {
                found.add(v);
            }
            return v != null;
        }, what);
        return found.getFirst();
    }

    /** Vérifie qu'une condition reste fausse pendant {@code during} (ce qui ne doit pas arriver n'arrive pas). */
    static void never(BooleanSupplier condition, String what, Duration during) {
        Instant deadline = Instant.now().plus(during);
        while (Instant.now().isBefore(deadline)) {
            if (condition.getAsBoolean()) {
                throw new AssertionError("Inattendu : " + what);
            }
            sleep(Duration.ofMillis(200));
        }
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
