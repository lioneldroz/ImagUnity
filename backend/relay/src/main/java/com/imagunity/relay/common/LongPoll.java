package com.imagunity.relay.common;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/** Attente longue : relit la base jusqu'à trouver, ou jusqu'à la fin de l'attente demandée. */
public final class LongPoll {

    private static final Duration PAUSE = Duration.ofMillis(200);

    private final Clock clock;
    private final Duration max;

    /** @param max plus longue attente accordée */
    public LongPoll(Clock clock, Duration max) {
        this.clock = clock;
        this.max = max;
    }

    /** Lecture relancée à chaque tour. */
    public interface Lookup<T> {
        Optional<T> find() throws IOException;
    }

    /** @return le premier résultat trouvé ; vide si rien n'est venu pendant {@code wait} (au moins une lecture) */
    public <T> Optional<T> await(Duration wait, Lookup<T> lookup) throws InterruptedException, IOException {
        Instant deadline = clock.instant().plus(wait.compareTo(max) > 0 ? max : wait);
        while (true) {
            Optional<T> found = lookup.find();
            if (found.isPresent() || !clock.instant().isBefore(deadline)) {
                return found;
            }
            Thread.sleep(PAUSE);
        }
    }
}
